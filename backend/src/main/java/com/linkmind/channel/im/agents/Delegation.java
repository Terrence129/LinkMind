package com.linkmind.channel.im.agents;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** An immutable projection per version. Only verified local account actions may express consent. */
final class Delegation {
    enum State {
        SUBMITTED, WORKING, INPUT_REQUIRED, COMPLETED, REJECTED, FAILED, CANCELED, EXPIRED;
        boolean pending() { return this==SUBMITTED || this==WORKING || this==INPUT_REQUIRED; }
    }
    enum Action { ACCEPT, REJECT, PROGRESS, PROPOSE, AVAILABILITY, CONFIRM, CANCEL, FAIL }
    record Create(UUID id, long epoch, UUID peer, String goal, String scope, Instant expiresAt,
                  Instant startAt, Instant endAt, long myGrantVersion, long peerGrantVersion) {}
    record Change(long version, Action action, String text, Instant startAt, Instant endAt,
                  List<Window> windows, Integer minutes, long epoch, long myGrantVersion, long peerGrantVersion) {}
    record Window(Instant startAt, Instant endAt) {
        void validate(Instant now) {
            require(startAt!=null && endAt!=null && startAt.isAfter(now) && endAt.isAfter(startAt)
                    && !endAt.isAfter(now.plus(Duration.ofDays(366))), "请选择一年内的未来时段");
        }
    }
    record Free(int minutes, List<Window> windows) {
        static Free of(Change request, Instant now) {
            require(request.minutes()!=null && request.minutes()>=1 && request.minutes()<=1440
                    && request.windows()!=null && !request.windows().isEmpty() && request.windows().size()<=16,
                    "请填写会议时长和 1 至 16 个空闲时段");
            for (var window:request.windows()) {
                require(window!=null,"无效时段");
                window.validate(now);
                require(!window.startAt().plusSeconds(60L*request.minutes()).isAfter(window.endAt()),"时段短于会议时长");
            }
            return new Free(request.minutes(),List.copyOf(request.windows()));
        }
        Optional<Window> firstMatch(Free other, Instant now) {
            require(minutes==other.minutes,"请与对方商定相同的会议时长");
            Window first=null;
            for (var mine:windows) for (var theirs:other.windows) {
                var start=mine.startAt().isAfter(theirs.startAt()) ? mine.startAt() : theirs.startAt();
                var end=start.plusSeconds(minutes*60L);
                if (start.isAfter(now) && !end.isAfter(mine.endAt()) && !end.isAfter(theirs.endAt())
                        && (first==null || start.isBefore(first.startAt()))) first=new Window(start,end);
            }
            return Optional.ofNullable(first);
        }
    }
    record Task(UUID id, UUID episode, UUID roomId, UUID initiator, UUID peer, String goal, String scope,
                State state, long version, String progress, String result, Instant startAt, Instant endAt,
                List<UUID> confirmedBy, Instant expiresAt, Instant updatedAt, String action,
                boolean canRevise, long myGrantVersion, long peerGrantVersion) {
        boolean participant(UUID owner) { return initiator.equals(owner) || peer.equals(owner); }
        UUID other(UUID owner) { return initiator.equals(owner) ? peer : initiator; }

        Transition transition(UUID owner, Change request, Instant now, Free otherFree) {
            if (!participant(owner)) throw denied();
            Action action=request.action();
            require(action!=null,"请选择操作");
            if (version!=request.version()) throw changed();
            // A later amendment starts its own episode, leaving the finished evidence immutable.
            if (state==State.COMPLETED && action==Action.CANCEL)
                return Transition.closed(State.CANCELED,"已撤销双方确认的方案，未操作外部日历");
            if ((!state.pending() && !(state==State.COMPLETED && action==Action.PROPOSE))
                    || !expiresAt.isAfter(now) || state.pending() && startAt!=null && !startAt.isAfter(now)) throw changed();
            if (action==Action.CANCEL) return Transition.closed(State.CANCELED,"已取消协作");
            if (state==State.SUBMITTED) {
                if (!owner.equals(peer)) throw denied();
                return switch (action) {
                    case REJECT -> Transition.closed(State.REJECTED,"受邀方已拒绝协作");
                    case ACCEPT -> startAt==null ? Transition.working("受邀方已接受协作，等待方案")
                            : Transition.proposal(goal,new Window(startAt,endAt),now);
                    default -> throw changed();
                };
            }
            return switch (action) {
                case PROGRESS -> new Transition(state, text(request.text(),500), result, startAt,endAt,confirmedBy);
                case FAIL -> Transition.closed(State.FAILED,text(request.text(),500));
                case PROPOSE -> Transition.proposal(text(request.text(),2000),slot(request.startAt(),request.endAt()),now);
                case AVAILABILITY -> {
                    Free mine=Free.of(request,now);
                    if (otherFree==null) yield Transition.working("已提交空闲时段，等待另一方提供时段");
                    yield mine.firstMatch(otherFree,now)
                            .map(slot -> Transition.proposal("双方助手已匹配共同时间",slot,now))
                            .orElseGet(() -> Transition.working("暂无共同时间，双方可重新提供时段"));
                }
                case CONFIRM -> {
                    if (state!=State.INPUT_REQUIRED || confirmedBy.contains(owner)
                            || (startAt!=null && !startAt.isAfter(now))) throw changed();
                    var confirmations=new ArrayList<>(confirmedBy);
                    confirmations.add(owner);
                    boolean done=confirmations.size()==2;
                    yield new Transition(done ? State.COMPLETED : state, done
                            ? "双方已确认方案，未写入外部日历" : "一方已确认，等待另一方核对",
                            result,startAt,endAt,List.copyOf(confirmations));
                }
                default -> throw changed();
            };
        }
    }

    record Transition(State state, String progress, String result, Instant startAt, Instant endAt, List<UUID> confirmedBy) {
        static Transition closed(State state,String text) { return new Transition(state,text,null,null,null,List.of()); }
        static Transition working(String text) { return closed(State.WORKING,text); }
        static Transition proposal(String text, Window window,Instant now) {
            if (window!=null) window.validate(now);
            return new Transition(State.INPUT_REQUIRED,"等待双方确认方案",text,window==null ? null : window.startAt(),
                    window==null ? null : window.endAt(),List.of());
        }
    }

    static Window slot(Instant start,Instant end) { return start==null && end==null ? null : new Window(start,end); }
    static String text(String value,int max) {
        require(value!=null && !value.isBlank() && value.length()<=max && value.indexOf(0)<0,
                "请填写 1 至 "+max+" 个字符");
        return value.strip();
    }
    static void require(boolean valid,String reason) {
        if (!valid) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,reason);
    }
    static ResponseStatusException changed() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"授权、成员或方案已变更，或提议已过期，请重新核对");
    }
    static ResponseStatusException denied() {
        return new ResponseStatusException(HttpStatus.FORBIDDEN,"当前身份没有有效的协作权限");
    }
}
