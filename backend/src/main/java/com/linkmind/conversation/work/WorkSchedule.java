package com.linkmind.conversation.work;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.linkmind.conversation.work.WorkView.workError;

/** Calendar rules are independent of the machine's default time zone. ISO day 1 is Monday. */
record WorkSchedule(Integer dayMask, String time, String zone, List<CalendarTrigger> triggers, List<Move> moves) {
    WorkSchedule(int dayMask, String time, String zone) {
        this(dayMask,time,zone,List.of(),List.of());
    }

    enum Action { EDIT, MOVE, SKIP, RUN, PAUSE, RESUME, CANCEL, STOP, PAUSE_TRIGGER, RESUME_TRIGGER }
    record Change(UUID operationId, long version, Action action, List<Integer> days, String time, String zone,
                  JsonNode triggers, String moveTo, String targetAt) {
        Change(UUID operationId, long version, Action action, List<Integer> days, String time, String zone) {
            this(operationId,version,action,days,time,zone,null,null,null);
        }

        WorkSchedule rule() {
            if (triggers!=null && !triggers.isNull() && (time!=null || days!=null))
                throw workError("请选择一种日程格式");
            return triggers==null || triggers.isNull() ? of(days,time,zone) : calendar(zone,triggers);
        }
    }
    record Move(OffsetDateTime from, OffsetDateTime to) {}
    private record Calendar(List<CalendarTrigger> triggers, List<Move> moves) {}
    private static final ObjectMapper JSON = new ObjectMapper();

    public String calendar() {
        return JSON.writeValueAsString(new Calendar(triggers,moves));
    }

    static WorkSchedule stored(Integer mask, String time, String zone, String data) {
        var calendar = JSON.readValue(data,Calendar.class);
        return new WorkSchedule(mask,time,zone,calendar.triggers,calendar.moves);
    }
    record Saved(long revision, WorkSchedule rule, OffsetDateTime nextAt, boolean paused) {
        Saved(long revision, int dayMask, String time, String zone, OffsetDateTime nextAt) {
            this(revision,new WorkSchedule(dayMask,time,zone),nextAt,false);
        }
        String zone() { return rule.zone; }

        OffsetDateTime selected(Change change, OffsetDateTime now) {
            if (nextAt==null || !nextAt.isAfter(now)) throw WorkView.workConflict("下次执行时间已变化，请刷新日程");
            if (change.targetAt==null) return nextAt;
            try {
                var slot=CalendarTrigger.instant(change.targetAt,ZoneId.of(zone()));
                if (slot.isEqual(nextAt) || slot.isAfter(nextAt) && rule.contains(slot)) return slot;
            } catch (DateTimeException invalid) {
                throw workError("请指定有效的原计划时刻");
            }
            throw WorkView.workConflict("原计划中没有这个时刻");
        }

        WorkView.Schedule view(WorkAccess.Item work, WorkView.Run last) {
            var next = paused || work.closed() || "PAUSED".equals(work.state()) ? null : nextAt;
            var upcoming = new ArrayList<OffsetDateTime>();
            for (var candidate=next; candidate!=null && upcoming.size()<5; candidate=rule.afterSlot(candidate,candidate))
                upcoming.add(candidate);
            return new WorkView.Schedule(revision, rule.days(), rule.time, rule.zone, next,
                    last == null ? null : last.scheduledFor(), last == null ? null : last.at(),
                    last == null ? null : last.status(), rule.triggers,rule.moves,paused,upcoming);
        }

        String outcome(WorkAccess.Item work, OffsetDateTime now) {
            // Skip stale triggers after sleep or downtime. A trigger is not authorization to replay a late action.
            if (!nextAt.plusMinutes(2).isAfter(now)) return "MISSED";
            if (work.question() != null) return "QUESTION";
            return "WAITING".equals(work.state()) ? "TRIGGERED" : "BUSY";
        }
    }

    static WorkSchedule of(List<Integer> days, String time, String zone) {
        if (days == null || days.isEmpty() || days.size() > 7) throw workError("请选择每周执行的日期");
        int mask = 0;
        for (Integer day : days) {
            if (day == null || day < 1 || day > 7 || (mask & bit(day)) != 0)
                throw workError("请使用不重复的星期，周一至周日对应 1 到 7");
            mask |= bit(day);
        }
        checkTime(time);
        checkZone(zone);
        return new WorkSchedule(mask, time, zone);
    }

    private static void checkZone(String zone) {
        if (zone == null || !ZoneId.getAvailableZoneIds().contains(zone))
            throw workError("请选择有效时区，例如 Asia/Singapore");
    }

    private static WorkSchedule calendar(String zone, JsonNode triggers) {
        checkZone(zone);
        if (!triggers.isArray() || triggers.size()>CalendarTrigger.MAX_RULES)
            throw workError("每项最多可设 8 个时间规则");
        var rules = new ArrayList<CalendarTrigger>();
        try {
            for (var trigger : triggers) rules.add(CalendarTrigger.parse(trigger));
        } catch (DateTimeException e) {
            throw workError("请核对日期");
        }
        return new WorkSchedule(null,null,zone,List.copyOf(rules),List.of());
    }

    static ObjectNode triggerSchema(ObjectMapper json) { return CalendarTrigger.schema(json); }

    void checkCadence(boolean fixed) {
        triggers.forEach(trigger -> trigger.checkCadence(fixed));
    }

    static List<Integer> days(JsonNode args) {
        var values = args.path("days");
        if (!values.isArray() || values.size() > 7) return null;
        var days = new ArrayList<Integer>();
        for (var day : values) {
            if (!day.isIntegralNumber() || !day.canConvertToInt()) return null;
            days.add(day.asInt());
        }
        return days;
    }

    static Optional<WorkSchedule> from(JsonNode args) {
        if (!args.path("zone").isString()) return Optional.empty();
        try {
            if (args.hasNonNull("triggers")) {
                if (args.hasNonNull("days") || args.hasNonNull("time")) return Optional.empty();
                var rule=calendar(args.path("zone").asString(),args.path("triggers"));
                if (!rule.triggers.isEmpty() && rule.next(OffsetDateTime.now())==null) return Optional.empty();
                return Optional.of(rule);
            }
            if (!args.path("time").isString()) return Optional.empty();
            return Optional.of(of(days(args), args.path("time").asString(), args.path("zone").asString()));
        } catch (WorkView.WorkRejection invalid) {
            return Optional.empty();
        }
    }

    static boolean validChange(JsonNode args) {
        boolean timing=args.hasNonNull("days") || args.hasNonNull("zone") || args.hasNonNull("triggers");
        var action=args.path("action").asString("");
        if (args.hasNonNull("targetAt") && (!args.path("targetAt").isString()
                || !("MOVE".equals(action) || "SKIP".equals(action)))) return false;
        return switch (action) {
            case "EDIT" -> !args.hasNonNull("moveTo") && from(args).isPresent();
            case "MOVE" -> !timing && (args.path("moveTo").isString() && !args.hasNonNull("time")
                    || args.path("time").isString() && !args.hasNonNull("moveTo"));
            case "SKIP","RUN","PAUSE","RESUME","CANCEL","PAUSE_TRIGGER","RESUME_TRIGGER","STOP" ->
                    !timing && !args.hasNonNull("moveTo") && !args.hasNonNull("time");
            default -> false;
        };
    }

    static Change change(UUID operation, JsonNode args) {
        return new Change(operation,args.path("version").asLong(),Action.valueOf(args.path("action").asString()),
                days(args),args.path("time").asString(null),args.path("zone").asString(null),
                args.get("triggers"),args.path("moveTo").asString(null),args.path("targetAt").asString(null));
    }

    static void checkTime(String value) {
        try {
            if (value != null && value.length() == 5 && LocalTime.parse(value).toString().equals(value)) return;
        } catch (DateTimeException ignored) { }
        throw workError("请输入 24 小时制的时刻，如 09:00");
    }

    private static int bit(int day) { return 1 << (day - 1); }

    List<Integer> days() {
        if (dayMask==null) return List.of();
        var days = new ArrayList<Integer>();
        for (int day = 1; day <= 7; day++) if ((dayMask & bit(day)) != 0) days.add(day);
        return days;
    }

    OffsetDateTime next(OffsetDateTime after) {
        var id=ZoneId.of(zone);
        OffsetDateTime next = dayMask==null ? null : weekly(after);
        for (var trigger : triggers) {
            var candidate=trigger.next(id,after,this::included);
            if (candidate!=null && (next==null || candidate.isBefore(next))) next=candidate;
        }
        for (var move : moves)
            if (move.to!=null && move.to.isAfter(after) && (next==null || move.to.isBefore(next))) next=move.to;
        return next;
    }

    private boolean contains(OffsetDateTime slot) {
        var match=next(slot.minusSeconds(1));
        return match!=null && match.isEqual(slot);
    }

    private boolean included(OffsetDateTime slot) {
        return moves.stream().noneMatch(move -> move.from.isEqual(slot));
    }

    private OffsetDateTime weekly(OffsetDateTime after) {
        LocalDate today = after.atZoneSameInstant(ZoneId.of(zone)).toLocalDate();
        for (int i = 0; i <= 7*(moves.size()+1); i++) {
            LocalDate date = today.plusDays(i);
            if ((dayMask & bit(date.getDayOfWeek().getValue())) == 0) continue;
            var candidate = at(date, time);
            if (candidate.isAfter(after) && included(candidate)) return candidate;
        }
        throw new IllegalStateException("No valid day in a weekly schedule");
    }

    OffsetDateTime afterSlot(OffsetDateTime slot, OffsetDateTime now) {
        if (dayMask==null || !moves.isEmpty()) return next(slot.isAfter(now) ? slot : now);
        // Legacy schedules stored only the new time for a one-day move.
        var zoneId = ZoneId.of(zone);
        var boundary = slot.atZoneSameInstant(zoneId).toLocalDate().plusDays(1)
                .atStartOfDay(zoneId).minusNanos(1).toOffsetDateTime();
        return next(boundary.isAfter(now) ? boundary : now);
    }

    WorkSchedule moveSlot(OffsetDateTime slot, Change change, OffsetDateTime now) {
        OffsetDateTime target = null;
        try {
            if (change.action!=Action.SKIP) {
                target=change.moveTo==null ? move(slot,change.time,now)
                        : CalendarTrigger.instant(change.moveTo,ZoneId.of(zone));
                if (!target.isAfter(now)) throw workError("调整后的执行时间必须晚于现在");
                if (contains(target)) throw workError("这个时刻已有安排，请换一个时间");
            }
        } catch (DateTimeException invalid) {
            throw workError("请输入有效的执行日期和时刻");
        }
        var updated=new ArrayList<Move>();
        var original=slot;
        for (var move : moves) {
            if (move.to!=null && move.to.isEqual(slot)) original=move.from;
            else if (move.to!=null && move.to.isAfter(now) || move.from.isAfter(now)) updated.add(move);
        }
        if (target==null || !original.isEqual(target)) updated.add(new Move(original,target));
        if (updated.size()>64) throw workError("请先整理尚未执行的改期安排");
        return new WorkSchedule(dayMask,time,zone,triggers,List.copyOf(updated));
    }

    OffsetDateTime move(OffsetDateTime scheduled, String newTime, OffsetDateTime now) {
        checkTime(newTime);
        var id=ZoneId.of(zone);
        var date = scheduled.atZoneSameInstant(id).toLocalDate();
        var candidate = dayMask==null ? CalendarTrigger.instant(date+"T"+newTime,id) : at(date, newTime);
        if (!candidate.isAfter(now)) throw workError("调整后的执行时间必须晚于现在");
        return candidate;
    }

    OffsetDateTime at(LocalDate date, String value) {
        var rules = ZoneId.of(zone).getRules();
        var local = date.atTime(LocalTime.parse(value));
        var offsets = rules.getValidOffsets(local);
        // Fall back runs only once. Spring forward uses the first valid time after the gap.
        if (!offsets.isEmpty()) return local.atOffset(offsets.getFirst());
        var gap = rules.getTransition(local);
        return gap.getDateTimeAfter().atOffset(gap.getOffsetAfter());
    }
}
