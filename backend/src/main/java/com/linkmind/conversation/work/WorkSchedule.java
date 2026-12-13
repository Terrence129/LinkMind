package com.linkmind.conversation.work;

import tools.jackson.databind.JsonNode;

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
record WorkSchedule(int dayMask, String time, String zone) {
    enum Action { EDIT, MOVE, SKIP, RUN, PAUSE, RESUME, CANCEL }
    record Change(UUID operationId, long version, Action action, List<Integer> days, String time, String zone) {}
    record Last(UUID workId, OffsetDateTime scheduledFor, OffsetDateTime at, String status) {}
    record Saved(long revision, int dayMask, String time, String zone, OffsetDateTime nextAt) {
        WorkSchedule rule() { return new WorkSchedule(dayMask, time, zone); }

        WorkView.Schedule view(WorkAccess.Item work, Last last) {
            var next = work.closed() || "PAUSED".equals(work.state()) ? null : nextAt;
            return new WorkView.Schedule(revision, rule().days(), time, zone, next,
                    last == null ? null : last.scheduledFor(), last == null ? null : last.at(),
                    last == null ? null : last.status());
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
        if (zone == null || !ZoneId.getAvailableZoneIds().contains(zone))
            throw workError("请选择有效时区，例如 Asia/Singapore");
        return new WorkSchedule(mask, time, zone);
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
        if (!args.path("time").isString() || !args.path("zone").isString()) return Optional.empty();
        try {
            return Optional.of(of(days(args), args.path("time").asString(), args.path("zone").asString()));
        } catch (WorkView.WorkRejection invalid) {
            return Optional.empty();
        }
    }

    static void checkTime(String value) {
        try {
            if (value != null && value.length() == 5 && LocalTime.parse(value).toString().equals(value)) return;
        } catch (DateTimeException ignored) { }
        throw workError("请输入 24 小时制的时刻，如 09:00");
    }

    private static int bit(int day) { return 1 << (day - 1); }

    List<Integer> days() {
        var days = new ArrayList<Integer>();
        for (int day = 1; day <= 7; day++) if ((dayMask & bit(day)) != 0) days.add(day);
        return days;
    }

    OffsetDateTime next(OffsetDateTime after) {
        LocalDate today = after.atZoneSameInstant(ZoneId.of(zone)).toLocalDate();
        for (int i = 0; i <= 7; i++) {
            LocalDate date = today.plusDays(i);
            if ((dayMask & bit(date.getDayOfWeek().getValue())) == 0) continue;
            var candidate = at(date, time);
            if (candidate.isAfter(after)) return candidate;
        }
        throw new IllegalStateException("No valid day in a weekly schedule");
    }

    OffsetDateTime afterSlot(OffsetDateTime slot, OffsetDateTime now) {
        // Moving one occurrence earlier still consumes that day's regular slot.
        var zoneId = ZoneId.of(zone);
        var boundary = slot.atZoneSameInstant(zoneId).toLocalDate().plusDays(1)
                .atStartOfDay(zoneId).minusNanos(1).toOffsetDateTime();
        return next(boundary.isAfter(now) ? boundary : now);
    }

    OffsetDateTime move(OffsetDateTime scheduled, String newTime, OffsetDateTime now) {
        checkTime(newTime);
        var date = scheduled.atZoneSameInstant(ZoneId.of(zone)).toLocalDate();
        var candidate = at(date, newTime);
        if (!candidate.isAfter(now)) throw workError("调整后的执行时间必须晚于现在");
        return candidate;
    }

    private OffsetDateTime at(LocalDate date, String value) {
        var rules = ZoneId.of(zone).getRules();
        var local = date.atTime(LocalTime.parse(value));
        var offsets = rules.getValidOffsets(local);
        // Fall back runs only once. Spring forward uses the first valid time after the gap.
        if (!offsets.isEmpty()) return local.atOffset(offsets.getFirst());
        var gap = rules.getTransition(local);
        return gap.getDateTimeAfter().atOffset(gap.getOffsetAfter());
    }
}
