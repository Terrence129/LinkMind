package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.finance.data.evidence.Fact;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.*;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static com.linkmind.conversation.work.WorkView.workError;

/** The target is resolved by the server. Credentials, audience, cost and grant versions are not parameters. */
record ObservationSpec(String targetRef, Operator operator, String threshold, int periods,
                       Cadence cadence, String time, String zone, OffsetDateTime expiresAt,
                       UUID researchId, Integer rev) {
    enum Operator { CHANGE, GT, GTE, LT, LTE }
    enum Cadence { DAILY, MONTHLY, QUARTERLY }

    ObservationSpec {
        if (targetRef == null || !targetRef.matches("[a-f0-9]{64}") || operator == null || cadence == null
                || periods < 1 || periods > 36 || expiresAt == null || expiresAt.getYear() > 9999
                || (researchId == null) != (rev == null) || rev != null && rev < 1)
            throw workError("请核对观察目标、期限和研究版本");
        WorkSchedule.of(List.of(1), time, zone);
        if (operator == Operator.CHANGE) {
            if (threshold != null || periods != 1) throw workError("关注变化无需设定阈值和连续期数");
        } else {
            try { Fact.decimal(threshold); }
            catch (IllegalArgumentException e) { throw workError("请输入与观察指标同单位的十进制阈值"); }
        }
    }

    boolean satisfied(String amount) {
        int comparison = Fact.decimal(amount).compareTo(Fact.decimal(threshold));
        return switch (operator) {
            case GT -> comparison > 0;
            case GTE -> comparison >= 0;
            case LT -> comparison < 0;
            case LTE -> comparison <= 0;
            case CHANGE -> throw new IllegalStateException("No numeric predicate");
        };
    }

    // Local imports can arrive every day. Market feeds supply their own authorised trading calendar.
    OffsetDateTime next(OffsetDateTime after, Predicate<LocalDate> open) {
        ZoneId id = ZoneId.of(zone);
        var today = after.atZoneSameInstant(id).toLocalDate();
        var clock = new WorkSchedule(127, time, zone);
        var end = today.plusYears(1);
        for (var day = today; !day.isAfter(end); day = day.plusDays(1)) {
            if (cadence == Cadence.QUARTERLY && day.getMonthValue() % 3 != 0) continue;
            if (!open.test(day)) continue;
            if (cadence != Cadence.DAILY && !lastOpenDay(day, open)) continue;
            var slot = clock.at(day, time);
            if (slot.isAfter(after)) return slot;
        }
        throw workError("缺少下一次检查所需的日历");
    }

    private static boolean lastOpenDay(LocalDate day, Predicate<LocalDate> open) {
        for (var next = day.plusDays(1); next.getMonth() == day.getMonth(); next = next.plusDays(1))
            if (open.test(next)) return false;
        return true;
    }

    private static final String[] FIELDS = {"targetRef", "operator", "threshold", "periods", "cadence", "time",
            "zone", "expiresAt", "researchId", "rev"};

    static ObjectNode schema(ObjectMapper json) {
        var schema = (ObjectNode) AgentTool.define("observation", "", key -> {
            var property = json.createObjectNode();
            String type = Set.of("periods", "rev").contains(key) ? "integer" : "string";
            if (Set.of("threshold", "researchId", "rev").contains(key)) property.putArray("type").add(type).add("null");
            else property.put("type", type);
            if (key.equals("operator")) property.set("enum", json.valueToTree(Operator.values()));
            if (key.equals("cadence")) property.set("enum", json.valueToTree(Cadence.values()));
            if (key.equals("periods")) property.put("minimum", 1).put("maximum", 36);
            return property;
        }, FIELDS).parameters();
        schema.putArray("type").add("object").add("null");
        return schema.put("description", "Only for an explicit private observation of a listed targetRef. "
                + "Use decimal threshold in listed units over consecutive periods; CHANGE uses null and 1. "
                + "HH:mm, IANA zone, offset expiry. Optional saved researchId and rev together. Local checks only.");
    }

    static boolean valid(JsonNode value) {
        try { parse(value); return true; }
        catch (RuntimeException invalid) { return false; }
    }

    static ObservationSpec parse(JsonNode value) {
        if (!value.isObject() || value.size() != FIELDS.length) throw workError("请核对观察范围");
        for (String field : FIELDS) {
            var v = value.path(field);
            if (v.isNull() && Set.of("threshold", "researchId", "rev").contains(field)) continue;
            if (Set.of("periods", "rev").contains(field) ? !v.isIntegralNumber() || !v.canConvertToInt() : !v.isString())
                throw workError("请核对观察参数");
        }
        try {
            String research = value.path("researchId").asString(null);
            return new ObservationSpec(value.path("targetRef").asString(), Operator.valueOf(value.path("operator").asString()),
                    value.path("threshold").asString(null), value.path("periods").asInt(),
                    Cadence.valueOf(value.path("cadence").asString()), value.path("time").asString(),
                    value.path("zone").asString(), OffsetDateTime.parse(value.path("expiresAt").asString()),
                    research == null ? null : UUID.fromString(research),
                    value.path("rev").isNull() ? null : value.path("rev").asInt());
        } catch (IllegalArgumentException | DateTimeException invalid) {
            throw workError("请核对观察参数");
        }
    }
}
