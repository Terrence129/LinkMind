package com.linkmind.conversation.work;

import net.fortuna.ical4j.model.Recur;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.function.Predicate;

import static com.linkmind.conversation.work.WorkView.workError;

/** A bounded RFC 5545 subset. Short intervals measure elapsed time; calendar rules use wall time. */
record CalendarTrigger(String start, String rrule, List<LocalDate> except) {
    static final int MAX_RULES = 8;
    private static final int MAX_EXCEPT = 64;
    private static final Set<String> PARTS = Set.of("FREQ", "INTERVAL", "COUNT", "UNTIL",
            "BYDAY", "BYMONTHDAY", "BYMONTH", "BYSETPOS", "WKST");
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final LocalDateTime END = LocalDate.of(9999, 12, 31).atTime(LocalTime.MAX);

    static ObjectNode schema(ObjectMapper json) {
        var list = json.createObjectNode().put("maxItems", MAX_RULES);
        list.putArray("type").add("array").add("null");
        var item = list.putObject("items").put("type", "object").put("additionalProperties", false);
        item.putArray("required").add("start").add("rrule").add("except");
        var fields = item.putObject("properties");
        fields.putObject("start").put("type", "string").put("description", "ISO date-time with offset in zone");
        var rule = fields.putObject("rrule");
        rule.putArray("type").add("string").add("null");
        rule.put("description","Null once, or FREQ=SECONDLY (>=10s), MINUTELY, HOURLY, DAILY, WEEKLY, MONTHLY, YEARLY. "
                + "Optional INTERVAL, COUNT or UNTIL (YYYYMMDD or YYYYMMDDTHHmmssZ), calendar BYDAY/BYMONTHDAY/BYMONTH/BYSETPOS.");
        fields.putObject("except").put("type", "array").put("maxItems", MAX_EXCEPT)
                .put("description", "Excluded local dates YYYY-MM-DD").putObject("items").put("type", "string");
        return list;
    }

    static CalendarTrigger parse(JsonNode value) {
        if (!value.isObject() || value.size()!=3 || !value.path("start").isString()
                || !(value.path("rrule").isNull() || value.path("rrule").isString())
                || !value.path("except").isArray() || value.path("except").size() > MAX_EXCEPT)
            throw workError("请核对开始时间、重复规则和例外日期");
        var dates = new ArrayList<LocalDate>();
        for (var date : value.path("except")) {
            if (!date.isString()) throw workError("请使用年月日指定例外日期");
            dates.add(LocalDate.parse(date.asString()));
        }
        return new CalendarTrigger(value.path("start").asString(), value.path("rrule").asString(null), List.copyOf(dates));
    }

    static OffsetDateTime instant(String value, ZoneId zone) {
        if (value == null || value.length()>40) throw workError("请输入具体执行时间");
        var parsed = DateTimeFormatter.ISO_DATE_TIME.parse(value);
        var local = LocalDateTime.from(parsed);
        if (local.getNano()!=0 || local.getYear()<1 || local.getYear()>9999)
            throw workError("执行时间应精确到秒");
        var offset = parsed.query(java.time.temporal.TemporalQueries.offset());
        if (ZoneOffset.UTC.equals(offset)) return local.atOffset(offset).atZoneSameInstant(zone).toOffsetDateTime();
        var offsets = zone.getRules().getValidOffsets(local);
        if (offsets.isEmpty() || offset!=null && !offsets.contains(offset))
            throw workError("当地时刻不存在或与所选时区不符");
        return local.atOffset(offset == null ? offsets.getFirst() : offset);
    }

    OffsetDateTime next(ZoneId zone, OffsetDateTime after, Predicate<OffsetDateTime> included) {
        try {
            var first = instant(start,zone);
            if (rrule == null)
                return first.isAfter(after) && !except.contains(first.toLocalDate()) && included.test(first) ? first : null;
            var parts = new LinkedHashMap<String,String>();
            if (rrule.isBlank() || rrule.length()>512) throw workError("请核对重复规则长度");
            for (String term : rrule.split(";", -1)) {
                int i = term.indexOf('=');
                if (i<=0 || i==term.length()-1 || !PARTS.contains(term.substring(0,i))
                        || parts.put(term.substring(0,i),term.substring(i+1)) != null)
                    throw workError("请使用有效且不重复的日历字段");
            }
            var until = parts.remove("UNTIL");
            var count = parts.remove("COUNT");
            if (count!=null && until!=null) throw workError("请选择截止时间或重复次数之一");
            var end = until==null ? null : until.length()==8
                    ? LocalDate.parse(until,DateTimeFormatter.BASIC_ISO_DATE).plusDays(1).atStartOfDay(zone).toInstant().minusSeconds(1)
                    : LocalDateTime.parse(until,UTC).toInstant(ZoneOffset.UTC);
            int unit = switch (parts.getOrDefault("FREQ","")) {
                case "SECONDLY" -> 1;
                case "MINUTELY" -> 60;
                case "HOURLY" -> 3600;
                case "DAILY", "WEEKLY", "MONTHLY", "YEARLY" -> 0;
                default -> throw workError("请选择有效的重复频率");
            };
            int interval = positive(parts.getOrDefault("INTERVAL","1"), unit>0 ? 1_000_000 : 1000);
            int limit = count==null ? Integer.MAX_VALUE : positive(count, unit>0 ? 1_000_000 : 3660);
            if (unit>0) {
                if (unit* (long)interval < 10 || !Set.of("FREQ","INTERVAL").containsAll(parts.keySet()))
                    throw workError("秒、分、小时仅支持固定间隔，至少 10 秒");
                return elapsed(zone, first, after, included, end, unit*(long)interval, limit);
            }
            var frequency=parts.get("FREQ");
            if (frequency.equals("WEEKLY") && parts.containsKey("BYMONTHDAY"))
                throw workError("按周重复时请指定星期");
            var definition = new StringJoiner(";");
            parts.forEach((key,value) -> definition.add(key+'='+value));
            var rule = new Recur<LocalDateTime>(definition.toString());
            if (rule.getDayList().stream().anyMatch(d -> d.getOffset()!=0
                    && (!Set.of("MONTHLY","YEARLY").contains(frequency) || Math.abs((long)d.getOffset())>53))
                    || rule.getMaxCandidatesPerPeriod()>1024 || rule.getDayList().size()>14
                    || rule.getMonthDayList().size()>31 || rule.getMonthList().size()>12
                    || rule.getSetPosList().size()>31 || parts.containsKey("BYSETPOS")
                    && !parts.containsKey("BYDAY") && !parts.containsKey("BYMONTHDAY") && !parts.containsKey("BYMONTH"))
                throw workError("请缩小单个日历周期的日期范围");
            var seed = first.toLocalDateTime();
            var startAt = count==null && !after.isBefore(first) ? after.atZoneSameInstant(zone).toLocalDateTime() : seed;
            // Drop gaps before COUNT, and EXDATE after COUNT. An overlap is one occurrence, at its first offset.
            return rule.getDatesAsStream(seed, startAt, END, -1)
                    .map(date -> {
                        // An explicit DTSTART may choose the second offset in a fold.
                        if (date.equals(seed)) return first;
                        var offsets = zone.getRules().getValidOffsets(date);
                        return offsets.isEmpty() ? null : date.atOffset(offsets.getFirst());
                    })
                    .filter(Objects::nonNull)
                    .takeWhile(date -> end==null || !date.toInstant().isAfter(end))
                    .limit(limit)
                    .filter(date -> date.isAfter(after) && !except.contains(date.toLocalDate()) && included.test(date))
                    .findFirst().orElse(null);
        } catch (DateTimeException | IllegalArgumentException | ArithmeticException | IndexOutOfBoundsException e) {
            throw workError("请核对日程的时间、时区和重复规则");
        }
    }

    void checkCadence(boolean fixed) {
        if (fixed || rrule==null) return;
        var rule = new Recur<LocalDateTime>(rrule);
        if (rule.getFrequency()==net.fortuna.ical4j.transform.recurrence.Frequency.SECONDLY && rule.getInterval()<60)
            throw workError("需要模型的任务至少间隔一分钟");
    }

    private static int positive(String value, int max) {
        int n = Integer.parseInt(value);
        if (n < 1 || n > max) throw workError("间隔或次数须在 1 至 " + max + " 之间");
        return n;
    }

    private OffsetDateTime elapsed(ZoneId zone, OffsetDateTime first, OffsetDateTime after, Predicate<OffsetDateTime> included,
                                   Instant end, long seconds, int limit) {
        var cursor = after;
        while (true) {
            long index = Math.max(0, Math.floorDiv(cursor.toEpochSecond()-first.toEpochSecond(),seconds)+1);
            if (index>=limit) return null;
            var next = first.toInstant().plusSeconds(index*seconds);
            if (end!=null && next.isAfter(end)) return null;
            var slot = next.atZone(zone).toOffsetDateTime();
            if (slot.getYear()>9999) return null;
            if (except.contains(slot.toLocalDate()))
                cursor = slot.toLocalDate().plusDays(1).atStartOfDay(zone).minusSeconds(1).toOffsetDateTime();
            else if (!included.test(slot)) cursor = slot;
            else return slot;
        }
    }
}
