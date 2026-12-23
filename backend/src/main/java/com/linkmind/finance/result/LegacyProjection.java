package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.Projection.*;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;

/** Display the authorized v1 receipt exactly once. No raw strings, citations or control paths are inherited. */
final class LegacyProjection {
    private LegacyProjection() {}

    private static final List<String> KEYS=List.of("revenue","netIncome","operatingCash","assets","liabilities",
            "equity","openingCash","netCashChange","closingCash","receivables","inventory");
    private static final List<String> LABELS=List.of("营业收入","净利润","经营现金流","总资产","负债合计",
            "权益","期初现金","现金净变动","期末现金","应收款","存货");
    private static final List<String> DCF=List.of("wacc","growth","pvExplicit","pvTerminal","value");
    private static final String DECIMAL="-?[0-9]{1,38}([.][0-9]{1,18})?";
    private static final String UNKNOWN_UNIT="原输入单位待核";

    static Projection project(JsonNode legacy,ResultLink link,UUID base,Instant asOf) {
        if ("expired".equals(link.status()) || !legacy.isObject()) throw new IllegalArgumentException("legacy_result");
        var unit=unit(legacy.path("unit").asString(""));
        var sources=new LinkedHashSet<String>();
        var datasets=new LinkedHashMap<String,Dataset>();
        var periods=legacy.path("statements");
        var summary=new StringBuilder();
        if (periods.isObject() && !periods.isEmpty() && periods.size()<=8) {
            var basis=switch(legacy.path("basis").asString("")) {
                case "ytd" -> "年初累计";
                case "annual" -> "年度";
                case "quarter" -> "季度";
                default -> "期间口径待核";
            };
            var rows=new ArrayList<Row>();
            for (var key:new TreeSet<>(periods.propertyNames())) {
                LocalDate date;
                try { date=LocalDate.parse(key); }
                catch (DateTimeException bad) { continue; }
                if (date.getMonthValue()%3!=0 || date.getDayOfMonth()!=date.lengthOfMonth()) continue;
                var end=date.toString();
                var row=periods.path(key);
                add(rows,end,"净利率","%",row.path("netMarginPct"),null);
                add(rows,end,"经营现金流与净利润之比","倍",row.path("operatingCashToNetIncome"),
                        row.has("conversionUnavailable")?"净利润非正":null);
                add(rows,end,"净利润减经营现金流",unit,row.path("netIncomeMinusOperatingCash"),null);
                add(rows,end,"资产负债勾稽差额",unit,row.path("balanceResidual"),null);
                add(rows,end,"现金勾稽差额",unit,row.path("cashResidual"),null);
                for (int i=0;i<KEYS.size();i++) {
                    var field=KEYS.get(i);
                    var label=LABELS.get(i);
                    var input=row.path("inputs").path(field);
                    if (input.path("value").isNumber()) {
                        sources.add(input.has("reference")?"当轮连接器回执":"未核实的输入");
                        add(rows,end,label,unit,input.path("value"),null);
                    }
                    if (Set.of("revenue","netIncome","operatingCash","netCashChange").contains(field))
                        add(rows,end,"单季"+label,unit,row.path("singleQuarter").path(field),null);
                    var yoy=row.path("yearOverYear").path(field);
                    add(rows,end,label+"同比增减额",unit,yoy.path("change"),null);
                    add(rows,end,label+"同比增速","%",yoy.path("growthPct"),yoy.has("growthUnavailable")?"基期非正":null);
                }
            }
            if (!rows.isEmpty()) {
                if ("annual".equals(legacy.path("basis").asString("")))
                    annualGaps(periods,unit).ifPresent(data->datasets.put("gaps",data));
                datasets.put("statements",new Dataset(List.of(new Column("end","date",null,"date","期末",null),
                        text("metric",basis+"指标"),text("value","数值"),text("unit","单位")),List.copyOf(rows)));
                summary.append(basis).append("报表复算。现金差额不能单独说明原因。");
                if (datasets.containsKey("gaps")) {
                    var largest=datasets.get("gaps").rows().stream().map(Row::cells)
                            .filter(c->c.containsKey("gap"))
                            .max(Comparator.comparing(c->new BigDecimal(c.get("gap")).abs())).orElseThrow();
                    summary.append("全期可比年份中，").append(largest.get("end"),0,4)
                            .append(" 年净利润减经营现金流为 ").append(largest.get("gap")).append(" ").append(unit)
                            .append("，差额绝对值最大。");
                }
            }
        }
        var grid=legacy.path("enterpriseValues");
        if (grid.isArray() && !grid.isEmpty() && grid.size()<=9) {
            var rows=new ArrayList<Row>();
            var assumptions=legacy.path("forecastAssumptions");
            var matches=new ArrayList<CurrentCell>();
            for (var cell:grid) {
                var values=new LinkedHashMap<String,String>();
                for (var key:DCF) {
                    var amount=number(cell.path(key),!key.equals("wacc") && !key.equals("growth"));
                    if (amount!=null) values.put(key,amount);
                }
                if (values.size()!=DCF.size()) continue;
                var row=new Row("case"+rows.size(),values,null,null);
                rows.add(row);
                if (sameRate(assumptions,cell,"wacc") && sameRate(assumptions,cell,"growth"))
                    matches.add(new CurrentCell(row.id(),"value"));
            }
            if (!rows.isEmpty()) {
                var labels=List.of("折现率","永续增长率","显式期现值","终值现值","企业价值");
                var columns=new ArrayList<Column>();
                for (int i=0;i<DCF.size();i++) {
                    var key=DCF.get(i);
                    boolean fits=rows.stream().allMatch(r->r.cells().get(key).matches(DECIMAL));
                    var kind=fits?"decimal":"text";
                    columns.add(new Column(key,kind,i<2?"小数率":unit,kind,labels.get(i),null));
                }
                datasets.put("sensitivity",new Dataset(List.copyOf(columns),List.copyOf(rows),
                        matches.size()==1?matches.getFirst():null));
                sources.add("年末现金流假设");
                summary.append("折现估值仅列有效组合，利率以小数表示。");
            }
        }
        if (datasets.isEmpty()) throw new IllegalArgumentException("empty_legacy_result");
        summary.append("金额按输入单位列示，币种、倍率、合并范围和重述口径仍需核对。");
        var view=new Projection(1,link,base,asOf.atOffset(ZoneOffset.UTC),"第 1 版只读复算",false,List.copyOf(sources),
                summary.toString(),null,Collections.unmodifiableMap(datasets),List.of(),List.of(),null);
        if (!datasets.containsKey("gaps")) return view;
        var plan=ResultPlan.bind("""
                {"root":"annual","nodes":[{"id":"annual","kind":"chart","dataset":"gaps","mark":"bar","x":"end","y":"gap"}]}
                """,view);
        return new Projection(1,link,base,view.asOf(),view.freshness(),false,view.sourceLabels(),view.summaryMarkdown(),
                null,view.datasets(),view.controls(),view.evidence(),plan);
    }

    // The v1 receipt already computed each difference. Never round a value just to make it plottable.
    private static Optional<Dataset> annualGaps(JsonNode periods,String unit) {
        if (periods.size()<3 || UNKNOWN_UNIT.equals(unit)) return Optional.empty();
        var rows=new ArrayList<Row>();
        int comparable=0;
        for (var end:new TreeSet<>(periods.propertyNames())) {
            if (!end.matches("[0-9]{4}-12-31")) return Optional.empty();
            var period=periods.path(end);
            var cells=new LinkedHashMap<String,String>();
            var missing=new LinkedHashMap<String,String>();
            cells.put("end",end);
            for (var field:List.of("netIncome","operatingCash","gap")) {
                var node=field.equals("gap")?period.path("netIncomeMinusOperatingCash")
                        :period.path("inputs").path(field).path("value");
                if (node.isMissingNode()) {
                    missing.put(field,field.equals("gap")?"差额不可得":"未提供");
                    continue;
                }
                var value=number(node,false);
                if (value==null || !value.matches(DECIMAL)) return Optional.empty();
                cells.put(field,value);
            }
            if (cells.containsKey("gap")) {
                if (!missing.isEmpty()) return Optional.empty();
                comparable++;
            }
            rows.add(new Row("year"+end.substring(0,4),cells,missing.isEmpty()?null:missing,null));
        }
        if (comparable<2) return Optional.empty();
        return Optional.of(new Dataset(List.of(new Column("end","date",null,"date","年度期末",null),
                new Column("netIncome","decimal",unit,"decimal","净利润","annual"),
                new Column("operatingCash","decimal",unit,"decimal","经营现金流","annual"),
                new Column("gap","decimal",unit,"decimal","净利润减经营现金流","annual")),List.copyOf(rows)));
    }

    private static boolean sameRate(JsonNode assumptions,JsonNode cell,String key) {
        var value=assumptions.path(key);
        return number(value,false)!=null && value.decimalValue().compareTo(cell.path(key).decimalValue())==0;
    }

    // Text cells preserve v1 decimals beyond the transport's 18-place numeric limit.
    private static void add(List<Row> rows,String end,String metric,String unit,JsonNode node,String missing) {
        var value=number(node,false);
        if (value==null && missing==null) return;
        var cells=new LinkedHashMap<>(Map.of("end",end,"metric",metric,"unit",unit));
        if (value!=null) cells.put("value",value);
        rows.add(new Row("row"+rows.size(),cells,value==null?Map.of("value",missing):null,null));
    }

    private static String number(JsonNode node,boolean valuation) {
        if (!node.isNumber()) return null;
        var n=node.decimalValue();
        if (n.precision()>160 || Math.abs((long)n.scale())>64) return null;
        if (valuation) {
            if (n.stripTrailingZeros().scale()>6) return null;
            n=n.setScale(6);
        }
        return n.toPlainString();
    }

    private static Column text(String key,String label) { return new Column(key,"text",null,"text",label,null); }

    private static String unit(String input) {
        var tokens=input.strip().toUpperCase(Locale.ROOT).split(" ",-1);
        if (tokens.length>2 || !Set.of("CNY","USD","HKD").contains(tokens[0])) return UNKNOWN_UNIT;
        return switch (tokens.length==1?"":tokens[1]) {
            case "" -> tokens[0];
            case "THOUSANDS" -> "千 "+tokens[0];
            case "MILLIONS" -> "百万 "+tokens[0];
            case "BILLIONS" -> "十亿 "+tokens[0];
            default -> UNKNOWN_UNIT;
        };
    }
}
