package com.linkmind.connector.finance;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.ReadResult.Item;
import tools.jackson.databind.JsonNode;

import java.math.*;
import java.time.*;
import java.util.*;
import static com.linkmind.finance.data.evidence.Quality.*;

/** Parse by original symbol. Batch timestamps, array position and missing values never establish a price. */
final class MarketRows {
    private MarketRows() {}
    static final ZoneId SH=ZoneId.of("Asia/Shanghai");
    static final ZoneId HK=ZoneId.of("Asia/Hong_Kong");
    private static final ZoneId NY=ZoneId.of("America/New_York");
    record Symbol(Subject subject, String code, String currency) {}

    static final Map<String,Map<String,String>> FIELDS=Map.of(
            "quote",Map.of("price","last_price","previousClose","prev_price","changeRate","price_change_ratio_pct",
                    "change","price_change","volume","volume","turnover","turnover"),
            "daily",Map.of("price","close_price","open","open_price","high","high_price","low","low_price",
                    "turnover","turnover","volume","volume"),
            "income",Map.of("revenue","operating_income","netIncome","net_profit","parentNetIncome","parent_holder_net_profit"),
            "balance",Map.of("liabilities","total_debt","assets","total_assets","equity","total_equity"),
            "cash",Map.of("operatingCash","act_cash_flow_net","capitalPayments","pay_fixed_assets_etc_cash",
                    "distributionsAndInterest","pay_dividends_profits_interest_cash"));

    static Item gap(Subject subject,Presence status,String reason) {
        return new Item(subject,null,null,null,Map.of(),Quality.gap(status,reason));
    }

    static String decimal(JsonNode node) {
        if (!node.isString() && !node.isNumber() || node.isDouble() || node.isFloat())
            throw new IllegalArgumentException("exact_decimal_required");
        return Fact.decimal(node.asString()).toPlainString();
    }

    static List<Item> decode(String dataset,List<Symbol> symbols,Query q,JsonNode data,Instant received,
                             int delaySeconds,boolean bridge,boolean bmp) {
        var rows=data.path(bridge?"secu_quote":"item");
        if (!rows.isArray() || rows.size()>1000) throw new IllegalArgumentException("invalid_groups");
        // MCP returns a flat period series for a single listing. REST groups the rows by code.
        if (!bridge && !"quote".equals(dataset) && symbols.size()==1 && !rows.isEmpty() && !rows.get(0).has("item")) {
            String code=symbols.getFirst().code();
            if ("daily".equals(dataset)) {
                if (!code.equals(data.path("thscode").asString("")) || !"1d".equals(data.path("interval").asString(""))
                        || !q.adjustment().method().name().equalsIgnoreCase(data.path("adjust").asString("")))
                    throw new IllegalArgumentException("unexpected_series");
            } else for (var row:rows)
                if (!code.equals(row.path("thscode").asString(""))) throw new IllegalArgumentException("unexpected_symbol");
            var groupedSeries=SourceReader.JSON.createArrayNode();
            groupedSeries.addObject().put("thscode",code).set("item",rows);
            rows=groupedSeries;
        }
        var grouped=new HashMap<String,JsonNode>();
        var duplicates=new HashSet<String>();
        var requested=new HashSet<String>();
        for (var s:symbols) if (!requested.add(s.code)) throw new IllegalArgumentException("ambiguous_symbol");
        for (var row:rows) {
            String code=row.path(bridge?"symbol":"thscode").asString("");
            if (!requested.contains(code)) throw new IllegalArgumentException("unexpected_symbol");
            if (grouped.putIfAbsent(code,row)!=null) duplicates.add(code);
        }
        var items=new ArrayList<Item>();
        for (var symbol:symbols) {
            var group=grouped.get(symbol.code);
            if (duplicates.contains(symbol.code)) items.add(gap(symbol.subject,Presence.FAILED,"duplicate_group"));
            else if (group==null) items.add(gap(symbol.subject,Presence.MISSING,"missing_group"));
            else if ("quote".equals(dataset)) {
                try {
                    items.add(quote(symbol,q,group,received,delaySeconds,bridge,bmp && symbols.size()>20));
                } catch (RuntimeException invalid) { items.add(gap(symbol.subject,Presence.FAILED,"invalid_quote")); }
            } else {
                var periodRows=group.path("item");
                if (!periodRows.isArray() || periodRows.size()>4096) {
                    items.add(gap(symbol.subject,Presence.FAILED,"invalid_periods"));
                    continue;
                }
                if (periodRows.isEmpty()) items.add(gap(symbol.subject,Presence.MISSING,"empty_group"));
                var seen=new HashSet<LocalDate>();
                int start=items.size();
                boolean duplicate=false;
                for (var row:periodRows) {
                    try {
                        var item=period(symbol,dataset,q,row,received);
                        if (!seen.add(LocalDate.parse(item.fields().get("end")))) duplicate=true;
                        items.add(item);
                    } catch (RuntimeException invalid) { items.add(gap(symbol.subject,Presence.FAILED,"invalid_period")); }
                }
                if (duplicate) {
                    items.subList(start,items.size()).clear();
                    items.add(gap(symbol.subject,Presence.FAILED,"duplicate_date"));
                }
            }
        }
        return List.copyOf(items);
    }

    private static Item quote(Symbol s, Query q, JsonNode row, Instant received, int delay, boolean bridge, boolean bmpDelay) {
        String session=q.fields().getFirst().session();
        var zone=bridge?(s.code.endsWith(".HK")?HK:NY):SH;
        var tick=switch (session) {
            case "regular" -> row;
            case "pre" -> row.path("pre_market_quote");
            case "post" -> row.path("post_market_quote");
            case "overnight" -> row.has("over_night_quote")?row.path("over_night_quote"):row.path("overnight_quote");
            default -> throw new IllegalArgumentException();
        };
        if (tick.isMissingNode()) return gap(s.subject,Presence.MISSING,"missing_session");
        var fields=new LinkedHashMap<String,String>();
        var mapping=bridge?Map.of("price","last_done","previousClose","prev_close","volume","volume","turnover","turnover")
                :FIELDS.get("quote");
        Quality quality=copy(q,tick,mapping,fields);
        if (fields.isEmpty()) return gap(s.subject,Presence.MISSING,"missing_fields");
        var stamp=tick.path("timestamp");
        if (!bridge && stamp.isMissingNode()) stamp=tick.path("timestamp_ms");
        Instant observed=null;
        if (bridge && stamp.isString() && stamp.asString().matches("[1-9][0-9]{8,10}"))
            observed=Instant.ofEpochSecond(Long.parseLong(stamp.asString()));
        if (!bridge && stamp.isIntegralNumber() && stamp.canConvertToLong() && stamp.asLong()>0)
            observed=Instant.ofEpochMilli(stamp.asLong());
        if (observed!=null && (observed.isAfter(received) || q.freshness()==Query.Freshness.HISTORICAL && observed.isAfter(q.asOf())))
            return gap(s.subject,Presence.FAILED,"future_price");
        if (observed==null) quality=quality.with(Flag.UNVERIFIED,"missing_item_time");
        else fields.put("observedAt",observed.toString());
        if (fields.containsKey("price") && Fact.decimal(fields.get("price")).signum()<=0)
            return gap(s.subject,Presence.FAILED,"nonpositive_price");
        var trade=row.path("trade_status");
        boolean normal=trade.isIntegralNumber() && trade.asInt(-1)==0;
        if (trade.isIntegralNumber()) fields.put("tradeStatus",trade.asString());
        if (!normal) quality=quality.with(Flag.STALE,"trading_state_not_confirmed");
        boolean recent=observed!=null && !observed.isBefore(received.minusSeconds(60));
        if (!recent || bmpDelay || delay!=0) quality=quality.with(Flag.STALE,bmpDelay?"bmp_delayed":
                delay<0?"unknown_delay":delay>0?"delayed_feed":"old_or_unconfirmed_tick");
        fields.put("session",session);
        fields.put("zone",zone.getId());
        fields.put("currency",s.currency);
        fields.put("adjustment","none");
        fields.put("delayStatus",bmpDelay || delay>0?"delayed":delay==0 && normal && recent?"realtime":"unknown");
        return new Item(s.subject,observed==null?"undated":observed.toString(),s.code+"/"+session,
                new InformationTime(observed,null,zone.getId(),null,received,received,false,null),fields,quality);
    }

    private static Quality copy(Query q,JsonNode row,Map<String,String> keys,Map<String,String> fields) {
        Quality quality=Quality.available();
        for (var f:q.fields()) {
            String name=keys.get(f.metric());
            if ("total_assets".equals(name) && !row.has(name)) name="assets_total";
            if ("total_equity".equals(name) && !row.has(name)) name="holder_equity_total";
            if (name==null || !row.hasNonNull(name)) { quality=quality.with(Flag.PARTIAL,"missing_"+f.metric()); continue; }
            String value=decimal(row.get(name));
            if ("price_change_ratio_pct".equals(name)) value=Fact.decimal(value).movePointLeft(2).toPlainString();
            fields.put(f.metric(),value);
        }
        return quality;
    }

    private static Item period(Symbol s,String dataset,Query q,JsonNode row,Instant received) {
        boolean bar=dataset.equals("daily");
        if (row.has("thscode") && !row.path("thscode").asString("").equals(s.code)) throw new IllegalArgumentException();
        var end=date(row.path(bar?"date_ms":"period_end_ms"));
        if (end.isBefore(q.period().from()) || end.isAfter(q.period().end())
                || end.isAfter(received.atZone(SH).toLocalDate())) throw new IllegalArgumentException();
        var fields=new LinkedHashMap<String,String>();
        var quality=copy(q,row,FIELDS.get(dataset),fields);
        if (fields.isEmpty()) throw new IllegalArgumentException();
        fields.put("end",end.toString());
        fields.put("currency",s.currency);
        LocalDate disclosure=null;
        if (bar) {
            if (fields.containsKey("price") && Fact.decimal(fields.get("price")).signum()<=0) throw new IllegalArgumentException();
            fields.put("adjustment",q.adjustment().method().name().toLowerCase(Locale.ROOT));
            fields.put("session","daily");
            if (q.adjustment().anchor()!=null) {
                fields.put("requestedAnchor",q.adjustment().anchor().toString());
                quality=quality.with(Flag.UNVERIFIED,"adjustment_anchor_not_confirmed");
            }
        } else {
            if (!s.currency.equals(row.path("currency").asString(null))) throw new IllegalArgumentException();
            disclosure=date(row.path("report_date_ms"));
            if (disclosure.isBefore(end) || disclosure.isAfter(received.atZone(SH).toLocalDate())) throw new IllegalArgumentException();
            fields.put("scope","consolidated");
            fields.put("basis","balance".equals(dataset)?"instant":"annual".equals(row.path("period").asString(""))?"annual":"unknown");
            fields.put("publishedOn",disclosure.toString());
            quality=quality.with(Flag.UNVERIFIED,"verify_original_and_fiscal_basis");
        }
        var info=new InformationTime(null,disclosure,SH.getId(),null,received,received,false,null);
        if (q.freshness()==Query.Freshness.HISTORICAL && !info.visible(q.asOf(),q.view()))
            throw new IllegalArgumentException();
        return new Item(s.subject,end.toString(),s.code+"/"+dataset+"/"+end,info,fields,quality);
    }

    private static LocalDate date(JsonNode n) {
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong()<=0) throw new IllegalArgumentException();
        var local=Instant.ofEpochMilli(n.asLong()).atZone(SH);
        if (!local.toLocalTime().equals(LocalTime.MIDNIGHT)) throw new IllegalArgumentException();
        return local.toLocalDate();
    }

    static Item hkma(Subject subject,LocalDate day,JsonNode response,Instant received) {
        var rows=response.at("/result/records");
        if (!"0".equals(response.at("/header/error_code").asString("")) || !rows.isArray())
            return gap(subject,Presence.FAILED,"hkma_response");
        JsonNode selected=null;
        for (var row:rows) if (day.toString().equals(row.path("end_of_day").asString(""))) {
            if (selected!=null) return gap(subject,Presence.FAILED,"duplicate_fixing");
            selected=row;
        }
        if (selected==null || !selected.hasNonNull("cny")) return gap(subject,Presence.MISSING,"missing_fixing");
        String raw=decimal(selected.get("cny"));
        if (Fact.decimal(raw).signum()<=0 || day.isAfter(received.atZone(HK).toLocalDate()))
            return gap(subject,Presence.FAILED,"invalid_fixing");
        var fields=Map.of("base","CNY","quote","HKD","rate",raw,"scale","1","market","HKMA",
                "observedOn",day.toString(),"session","daily","zone",HK.getId(),"delayStatus","daily");
        return new Item(subject,day.toString(),"HKMA/er-eeri-daily/cny/"+day,
                new InformationTime(null,null,HK.getId(),null,received,received,false,null),fields,
                Quality.available().with(Flag.STALE,"daily_reference_not_intraday"));
    }

    static BigDecimal convertHkdToCny(BigDecimal hkd, Item fixing) {
        if (!"CNY".equals(fixing.fields().get("base")) || !"HKD".equals(fixing.fields().get("quote")))
            throw new IllegalArgumentException("wrong_direction");
        var rate=Fact.decimal(fixing.fields().get("rate"));
        if (rate.signum()<=0) throw new IllegalArgumentException("invalid_rate");
        return hkd.divide(rate,MathContext.DECIMAL128);
    }
}
