package com.linkmind.finance;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.connector.ConnectorMapper;
import com.linkmind.conversation.tool.LocalReadTool;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import com.linkmind.agent.tool.AgentTool.Outcome;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.calculation.*;
import com.linkmind.finance.result.CalculationResults;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/** No network or writes. A connector citation resolves only against a delivered receipt in this turn. */
@Component
record FinancialAnalysis(ConnectorMapper db,ObjectMapper json,CalculationResults results) implements LocalReadTool {
    @Autowired FinancialAnalysis {}
    FinancialAnalysis(ConnectorMapper db,ObjectMapper json) { this(db,json,null); }
    private static final List<String> FIELDS=List.of("revenue","netIncome","operatingCash","assets","liabilities",
            "equity","openingCash","netCashChange","closingCash","receivables","inventory");

    public boolean available(Scope scope) { return scope.allowed() && scope.webOwner(); }
    public boolean retainReceipt() { return false; }

    public Definition definition() {
        var schema=json.createObjectNode().put("type","object").put("additionalProperties",false);
        var props=schema.putObject("properties");
        for (String field:List.of("entity","unit","scope")) props.putObject(field).put("type","string");
        schema.putArray("required").add("entity").add("unit").add("scope");
        var period=props.putObject("periods").put("type","array").put("maxItems",8)
                .putObject("items").put("type","object").put("additionalProperties",false);
        period.putArray("required").add("end").add("basis");
        var fields=period.putObject("properties");
        fields.putObject("end").put("type","string").put("description","Calendar quarter end YYYY-MM-DD");
        fields.putObject("basis").put("type","string").putArray("enum").add("quarter").add("ytd").add("annual");
        for (String field:FIELDS) fields.putObject(field).putArray("type").add("number").add("string");
        var dcf=props.putObject("dcf").put("type","object").put("additionalProperties",false);
        dcf.putArray("required").add("fcff").add("wacc").add("growth");
        var forecast=dcf.putObject("properties");
        forecast.putObject("fcff").put("type","array").put("maxItems",20).putObject("items").put("type","number");
        forecast.putObject("wacc").put("type","number");
        forecast.putObject("growth").put("type","number");
        return new Definition("financial_analysis","""
                Recompute net margin, operating cash / net income, profit minus operating cash, YoY, single-quarter
                flows and reconciliation. Prefer this for financial calculations from reports. One entity, scope,
                currency and scale. Omit missing metrics. Cite source, period, assumptions and evidence gaps.
                For connector figures pass "<requestId>#/data/rows/0/profit" using the actual JSON Pointer from
                the receipt data root (use #/rows/0/profit for a direct rows array). This preserves provenance. Literal inputs are unverified. Cite sources and periods, distinguish
                facts from hypotheses. DCF takes forecast year-end FCFF and decimal rates. One call includes WACC and growth ±100bp sensitivity.
                """,schema,1,false);
    }

    @Override public Definition definition(Scope scope) {
        var legacy=definition();
        var schema=(ObjectNode)legacy.parameters();
        CalculationRequest.extend(json,schema);
        return new Definition(legacy.name(),legacy.description()+"""
                Alternatively use version "2", method, operands and optional scenario replacements without legacy fields.
                Each unique role takes exactly one factRef, field (metric and actual end in the current authorized filings),
                selected result nodeId, or literal (author assistant and explicit basis). Literals are unverified assumptions.
                Plain decimal strings only. Scale is a multiplier. Use ratio 0.10 for 10%, money or price with currency,
                otherwise currency null. Period dates are inclusive. Fiscal quarter 1..4; basis instant (same date),
                quarter, ytd, annual, ttm or forecast. Same subject, scope and restatement comparabilityId for like measures.
                The verified result is presented locally. Never retype restricted inputs or claim an estimate is a fact.
                """+Calculations.methods(),schema,2,false);
    }

    @Override public Outcome execute(Scope scope,Turn turn,int step,UUID operationId,JsonNode arguments) {
        if (!available(scope)) return new Outcome("SKIPPED","TOOL_ACCESS_CHANGED",null);
        if (arguments==null || !arguments.isObject()) return new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        try {
            if (!arguments.has("method") && !arguments.has("version")) {
                var legacy=LocalReadTool.super.execute(scope,turn,step,operationId,arguments);
                if (results!=null && legacy.receipt()!=null) {
                    // Re-run the original receipt checks on every read. Capture no Turn, login or provider settings.
                    var owner=scope.owner();
                    var origin=scope.turn().turnId();
                    var args=arguments.deepCopy();
                    results.stageLegacy(scope,operationId,()->legacy(owner,origin,args));
                }
                return legacy;
            }
            results.stage(scope,operationId,arguments);
            // No private values or source ids in the caller's transient receipt, even on continuation.
            return new Outcome("SUCCEEDED",null,json.createObjectNode().put("delivery","local_result"));
        } catch (IllegalArgumentException | ArithmeticException | java.time.DateTimeException | ResponseStatusException invalid) {
            return new Outcome("SKIPPED","TOOL_ARGUMENTS",null);
        }
    }

    public Optional<JsonNode> read(Scope scope,JsonNode args) {
        if (scope!=null && !available(scope)) return Optional.empty();
        return scope==null || scope.turn()==null ? legacy(null,null,args)
                :legacy(scope.owner(),scope.turn().turnId(),args);
    }

    private Optional<JsonNode> legacy(String owner,UUID origin,JsonNode args) {
        try {
            var result=json.createObjectNode();
            check(args.isObject() && args.size()<=5 && Set.of("entity","unit","scope","periods","dcf").containsAll(args.propertyNames()));
            for (String key:List.of("entity","unit","scope")) result.put(key,text(args.path(key)));
            if (args.has("periods")) statements(owner,origin,args.path("periods"),result);
            if (args.has("dcf")) valuation(args.path("dcf"),result);
            check(result.size()>3);
            return Optional.of(result);
        } catch (IllegalArgumentException | ArithmeticException | java.time.DateTimeException invalid) {
            return Optional.empty();
        }
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }

    private static String text(JsonNode node) {
        check(node.isString() && !node.asString().isBlank() && node.asString().length()<=160);
        return node.asString().strip();
    }

    private static BigDecimal amount(JsonNode n) {
        check(n.isNumber() || n.isString());
        String value=n.asString();
        check(value.length()<=60);
        var number=new BigDecimal(value);
        check(number.precision()<=38 && Math.abs((long)number.scale())<=24);
        return number;
    }

    private void statements(String owner,UUID origin,JsonNode periods,ObjectNode out) {
        check(periods.isArray() && periods.size()>0 && periods.size()<=8);
        var sources=new HashMap<UUID,JsonNode>();
        var observations=new TreeMap<LocalDate,Map<String,BigDecimal>>();
        // For calendar-year statements the annual flow is also the December YTD total.
        var bases=new HashSet<String>();
        for (var period:periods) bases.add(text(period.path("basis")));
        check(Set.of("annual","ytd","quarter").containsAll(bases));
        check(!bases.contains("quarter") || bases.size()==1);
        String basis=bases.contains("ytd")?"ytd":bases.iterator().next();
        out.put("basis",basis);
        var rows=out.putObject("statements");
        var provenance=out.putObject("sources");
        for (var period:periods) {
            check(period.isObject());
            LocalDate end=LocalDate.parse(text(period.path("end")));
            check(end.getMonthValue()%3==0 && end.getDayOfMonth()==end.lengthOfMonth()
                    && (!text(period.path("basis")).equals("annual") || end.getMonthValue()==12));
            var values=new LinkedHashMap<String,BigDecimal>();
            check(observations.put(end,values)==null);
            var row=rows.putObject(end.toString());
            var inputs=row.putObject("inputs");
            for (String key:FIELDS) {
                if (!period.has(key)) continue;
                var input=period.get(key);
                var source=inputs.putObject(key);
                if (input.isString() && input.asString().contains("#")) {
                    String ref=text(input);
                    int hash=ref.indexOf('#');
                    check(hash==36 && ref.startsWith("/",hash+1));
                    UUID id=UUID.fromString(ref.substring(0,hash));
                    var data=sources.computeIfAbsent(id,k->{
                        check(sources.size()<12 && owner!=null && origin!=null);
                        var r=db.evidence(owner,origin,k).orElseThrow(IllegalArgumentException::new);
                        check(r.data()!=null);
                        provenance.putObject(k.toString()).put("source",r.source()).put("tool",r.tool())
                                .put("receivedAt",r.received().toString());
                        return json.readTree(r.data());
                    });
                    input=data.at(ref.substring(hash+1));
                    source.put("reference",ref);
                } else source.put("unverified",true);
                var number=amount(input);
                values.put(key,number);
                source.put("value",number);
            }
            check(!values.isEmpty() && period.size()==values.size()+2);
        }
        observations.forEach((date,values)->{
            var row=(ObjectNode)rows.get(date.toString());
            analyze(values,row);
            var prior=observations.get(date.minusYears(1));
            if (prior!=null) {
                var comparisons=row.putObject("yearOverYear");
                values.forEach((name,value)->{
                    var old=prior.get(name);
                    if (old==null) return;
                    var change=value.subtract(old);
                    var metric=comparisons.putObject(name).put("change",change);
                    if (old.signum()>0) metric.put("growthPct",divide(change.movePointRight(2),old));
                    else metric.put("growthUnavailable","non-positive base");
                });
            }
            if (basis.equals("ytd")) {
                var previous=observations.get(date.minusMonths(3).with(java.time.temporal.TemporalAdjusters.lastDayOfMonth()));
                if (date.getMonthValue()==3 || previous!=null) {
                    var quarter=row.putObject("singleQuarter");
                    for (String name:List.of("revenue","netIncome","operatingCash","netCashChange"))
                        if (values.containsKey(name) && (date.getMonthValue()==3 || previous.containsKey(name)))
                            quarter.put(name,date.getMonthValue()==3?values.get(name):values.get(name).subtract(previous.get(name)));
                }
            }
        });
        out.put("limits","Check period, consolidation, units and restatements against sources. Missing data is unknown. Cash gaps do not establish cause. Distinguish plausible drivers from verified changes in working capital.");
    }

    private static BigDecimal divide(BigDecimal a,BigDecimal b) {
        return a.divide(b,8,RoundingMode.HALF_EVEN).stripTrailingZeros();
    }

    private static void analyze(Map<String,BigDecimal> v,ObjectNode row) {
        var income=v.get("netIncome");
        var cash=v.get("operatingCash");
        if (income!=null && cash!=null) {
            row.put("netIncomeMinusOperatingCash",income.subtract(cash));
            if (income.signum()>0) row.put("operatingCashToNetIncome",divide(cash,income));
            else row.put("conversionUnavailable","non-positive earnings");
        }
        if (income!=null && v.containsKey("revenue") && v.get("revenue").signum()>0)
            row.put("netMarginPct",divide(income.movePointRight(2),v.get("revenue")));
        if (v.keySet().containsAll(List.of("assets","liabilities","equity")))
            row.put("balanceResidual",v.get("assets").subtract(v.get("liabilities")).subtract(v.get("equity")));
        if (v.keySet().containsAll(List.of("openingCash","netCashChange","closingCash")))
            row.put("cashResidual",v.get("closingCash").subtract(v.get("openingCash")).subtract(v.get("netCashChange")));
    }

    private static void valuation(JsonNode args,ObjectNode out) {
        var flows=args.path("fcff");
        check(args.isObject() && args.size()==3 && flows.isArray() && flows.size()>0 && flows.size()<=20);
        var wacc=amount(args.path("wacc"));
        var g=amount(args.path("growth"));
        check(wacc.signum()>0 && g.compareTo(BigDecimal.ONE.negate())>0 && g.compareTo(wacc)<0);
        var forecast=new ArrayList<BigDecimal>();
        for (var flow:flows) forecast.add(amount(flow));
        var last=forecast.getLast();
        check(last.signum()>0);
        out.set("forecastAssumptions",args);
        out.put("valuationMethod","Enterprise value = PV(year-end FCFF) + PV(last FCFF × (1+g)/(WACC−g)). Scenarios exclude WACC ≤ max(g,0).");
        var scenarios=out.putArray("enterpriseValues");
        var offsets=new int[]{0,-100,100};
        for (int bp:offsets) {
            var rate=wacc.add(BigDecimal.valueOf(bp,4));
            if (rate.signum()<=0) continue;
            for (int shift:offsets) {
                var growth=g.add(BigDecimal.valueOf(shift,4));
                if (rate.compareTo(growth)<=0 || growth.compareTo(BigDecimal.ONE.negate())<=0) continue;
                var present=ValuationDcf.discount(forecast,rate,growth,null);
                scenarios.addObject().put("wacc",rate).put("growth",growth)
                        .put("pvExplicit",present.explicit().setScale(6,RoundingMode.HALF_EVEN))
                        .put("pvTerminal",present.terminal().setScale(6,RoundingMode.HALF_EVEN))
                        .put("value",present.total().setScale(6,RoundingMode.HALF_EVEN));
            }
        }
    }
}
