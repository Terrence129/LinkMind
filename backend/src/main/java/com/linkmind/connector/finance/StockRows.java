package com.linkmind.connector.finance;

import com.linkmind.finance.calculation.StatementMetrics;
import com.linkmind.finance.data.evidence.Quality;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

import static com.linkmind.connector.finance.MarketRows.SH;
import static com.linkmind.connector.finance.SourceReader.JSON;

/** Only public scalar fields from a named A-share listing enter the current model exchange. */
final class StockRows {
    record Listing(String name,String code) {}
    static List<Listing> listings(JsonNode data) {
        var rows=data.path("item");
        if (!rows.isArray() || rows.size()>10) throw new IllegalArgumentException();
        var matches=new LinkedHashSet<Listing>();
        for (var row:rows) {
            String code=row.path("thscode").asString("");
            String name=row.path("name").asString("");
            if ("a-share".equals(row.path("asset_type").asString("")) && !row.hasNonNull("end_date")
                    && "CNY".equals(row.path("currency").asString("")) && code.matches("[0-9]{6}[.](SH|SZ|BJ)")
                    && code.equals(row.path("ticker").asString("")+"."+row.path("exchange").asString(""))
                    && validName(name)) matches.add(new Listing(name,code));
        }
        return List.copyOf(matches);
    }

    static boolean validName(String name) {
        return name.matches("[\\p{IsHan}A-Za-z0-9*·.\\-]{2,16}");
    }

    // Only short exchange identifiers or stock abbreviations, never a free-form lookup body.
    static boolean validQuery(String value) {
        return value.matches("(?i)[0-9]{6}([.](SZ|SH|BJ))?")
                || validName(value) && value.length()<=10 && value.codePoints().anyMatch(Character::isLetter)
                && value.codePoints().filter(Character::isDigit).count()<=3;
    }

    static List<Listing> exact(List<Listing> candidates,String query) {
        return candidates.stream().filter(c->c.name.equalsIgnoreCase(query) || c.code.equalsIgnoreCase(query)
                || c.code.substring(0,6).equals(query)).toList();
    }

    private final Listing listing;
    private final Query.PeriodRange range;
    private final MarketRows.Symbol symbol;
    private final Map<LocalDate,Map<String,BigDecimal>> annual=new TreeMap<>();
    private final ObjectNode out=JSON.createObjectNode();
    private final ObjectNode data=out.putObject("datasets");

    StockRows(Listing listing) {
        this.listing=listing;
        var today=LocalDate.now(SH);
        range=new Query.PeriodRange(today.minusDays(60),today);
        // Ephemeral key for the decoder, never registered as a durable issuer relationship.
        symbol=new MarketRows.Symbol(new Subject(UUID.randomUUID(),null,null,null,today),listing.code,"CNY");
        out.put("source","同花顺 MCP").put("name",listing.name).put("listing",listing.code)
                .put("units","人民币元，股，比例为小数，Pct 为百分数。估值为倍数。")
                .put("limits","快照时间为供应商批次时间，个股成交时间和延迟未确认。财报按报告期列示，未核公告原文和重述。");
    }

    Map<String,Object> params(String dataset, String period) {
        return switch (dataset) {
            case "quote","valuation" -> Map.of("thscodes",listing.code);
            case "daily" -> Map.of("thscode",listing.code,"interval","1d","adjust","none",
                    "start",range.from().atStartOfDay(SH).toInstant().toEpochMilli(),
                    "end",System.currentTimeMillis());
            case "income","balance","cash" -> Map.of("thscode",listing.code,"period",period,"limit",period.equals("annual")?3:6);
            default -> throw new IllegalArgumentException();
        };
    }

    boolean add(String dataset,String period,JsonNode raw) {
        var now=Instant.now();
        var result=JSON.createObjectNode();
        var stamp=raw.path("timestamp");
        if (stamp.isIntegralNumber() && stamp.canConvertToLong() && stamp.asLong()>0) {
            var time=Instant.ofEpochMilli(stamp.asLong());
            if (time.isAfter(now.plusSeconds(60))) throw new IllegalArgumentException();
            result.put("batchTime",time.atZone(SH).toOffsetDateTime().toString());
        }
        if ("valuation".equals(dataset)) {
            var items=raw.path("item");
            if (!items.isArray() || items.size()!=1 || !listing.code.equals(items.get(0).path("thscode").asString("")))
                throw new IllegalArgumentException();
            var values=result.putObject("multiples");
            for (String field:List.of("pe_ttm","pe_mrq","pb_mrq","ps_ttm","pcf_ttm"))
                if (items.get(0).hasNonNull(field)) values.put(field,MarketRows.decimal(items.get(0).get(field)));
            if (values.isEmpty()) throw new IllegalArgumentException();
            data.set(dataset,result);
            return true;
        }
        boolean report=!"quote".equals(dataset) && !"daily".equals(dataset);
        if (report) {
            for (var row:raw.path("item"))
                if (!period.equals(row.path("period").asString(""))) throw new IllegalArgumentException();
            result.put("period",period.equals("annual")?"annual":"quarter ends; flow basis not confirmed");
        }
        var fields=MarketRows.FIELDS.get(dataset).keySet().stream()
                .map(f->new Query.Field(f,"1",switch(f) {
                    case "volume" -> "shares";
                    case "turnover" -> "money";
                    case "changeRate" -> "ratio";
                    default -> report?"money":"price";
                },"CNY",report?"filing":"regular")).toList();
        var query=new Query(List.of(symbol.subject()),fields,report?new Query.PeriodRange(range.end().minusYears(10),range.end()):range,
                now,KnowledgeView.SYSTEM,Query.Freshness.LATEST,new Query.Adjustment(Query.Method.NONE,null));
        var rows=MarketRows.decode(dataset,List.of(symbol),query,raw,now,-1,false,false);
        var values=result.putArray("rows");
        boolean complete=true;
        for (var item:rows) {
            if (item.quality().presence()!=Quality.Presence.AVAILABLE) { complete=false; continue; }
            var facts=item.fields();
            if (item.quality().flags().contains(Quality.Flag.PARTIAL)) complete=false;
            values.add(JSON.valueToTree(facts));
            if (report && period.equals("annual")) {
                var date=LocalDate.parse(facts.get("end"));
                var observations=annual.computeIfAbsent(date,key->new LinkedHashMap<>());
                for (var key:MarketRows.FIELDS.get(dataset).keySet())
                    if (facts.containsKey(key)) observations.put(key,new BigDecimal(facts.get(key)));
            }
        }
        if (values.isEmpty()) throw new IllegalArgumentException();
        data.set(dataset,result);
        return complete;
    }

    ObjectNode result() {
        if (!annual.isEmpty()) StatementMetrics.append(annual,"annual",out.putObject("annualCalculations"));
        return out;
    }
}
