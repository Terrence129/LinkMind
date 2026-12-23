package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.Projection.*;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import com.linkmind.finance.calculation.CalcInput;
import com.linkmind.finance.calculation.CalcResult;
import com.linkmind.finance.calculation.CalcResult.Node;
import com.linkmind.finance.calculation.Operand;
import com.linkmind.finance.calculation.ValuationDcf.Shift;
import com.linkmind.finance.data.evidence.Quality.Flag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static java.math.RoundingMode.HALF_EVEN;

/** The caller authorizes the exact graph and reader. No source text, raw input, upstream ID or model label is copied. */
final class CalculationProjection {
    private CalculationProjection() {}

    private record Parameter(String label,String min,String max) {
        boolean accepts(BigDecimal x) {
            return x.stripTrailingZeros().scale()<=4 && x.compareTo(new BigDecimal(min))>=0 && x.compareTo(new BigDecimal(max))<=0;
        }
    }

    private static final Map<String,Parameter> PARAMETERS=Map.of(
            "wacc",new Parameter("加权平均资本成本","0.0001","1"),
            "costOfEquity",new Parameter("股权成本","0.0001","1"),
            "growth",new Parameter("永续增长率","-0.9999","1"),
            "utilization",new Parameter("产能利用率","0","1"),
            "failureProbability",new Parameter("失败概率","0","1"),
            "occupancy",new Parameter("出租率","0","1"));

    private static Map<String,Control> parameters(CalcInput input) {
        var options=switch (input.method()) {
            case "dcf" -> Set.of("wacc","costOfEquity","growth");
            case "bankEquity" -> Set.of("costOfEquity");
            case "midCycle" -> Set.of("utilization");
            case "growthFunding" -> Set.of("failureProbability");
            case "reitCash" -> Set.of("occupancy");
            default -> Set.<String>of();
        };
        var controls=new LinkedHashMap<String,Control>();
        var overrides=new HashMap<String,Operand>();
        input.scenario().forEach(o->overrides.put(o.role(),o));
        for (var original:input.operands()) {
            var role=original.role();
            if (!options.contains(role) || original.literal()==null) continue;
            var q=overrides.getOrDefault(role,original).literal().quantity();
            var p=PARAMETERS.get(role);
            if (!q.metric().equals(role) || !q.unit().equals("ratio") || q.scale()!=1 || !p.accepts(q.normalized())) continue;
            controls.put(role,new Control(role,"range",p.label(),"ratio",q.normalized().setScale(4).toPlainString(),
                    p.min(),p.max(),"0.0001",null,true,null));
        }
        return controls;
    }

    /** Explicit owner Web controls only. Replacing an assumption never mutates the baseline or grants source access. */
    static CalcInput change(CalcInput input,Map<String,String> inputs) {
        if (inputs.isEmpty() || !parameters(input).keySet().containsAll(inputs.keySet()))
            throw new IllegalArgumentException("unknown_assumption");
        var scenario=new LinkedHashMap<String,Operand>();
        input.scenario().forEach(o->scenario.put(o.role(),o));
        for (var original:input.operands()) {
            var role=original.role();
            if (!inputs.containsKey(role)) continue;
            var value=Operand.decimal(inputs.get(role));
            if (!PARAMETERS.get(role).accepts(value)) throw new IllegalArgumentException("outside_assumption_range");
            var q=original.literal().quantity();
            var next=new Operand.Quantity(value.stripTrailingZeros().toPlainString(),q.unit(),q.currency(),q.scale(),
                    q.period(),q.metric(),q.subject(),q.scope(),q.comparabilityId());
            scenario.put(role,new Operand(role,null,null,new Operand.Literal(next,Operand.Author.user,"owner_web_control")));
        }
        return new CalcInput(input.method(),input.version(),input.operands(),List.copyOf(scenario.values()));
    }

    private record Item(String id,String label,Node node) {
        String value() {
            if (node.value()==null) return null;
            var raw=new BigDecimal(node.value());
            int scale=switch (node.unit()) {
                case "ratio" -> 4;
                case "price","money" -> 2;
                default -> Math.min(6,Math.max(raw.scale(),0));
            };
            if (node.nodeId().equals("residual")) scale=Math.min(18,Math.max(scale,raw.scale()));
            var amount=raw.setScale(scale,HALF_EVEN);
            if (amount.precision()-amount.scale()>38) return null;
            return amount.toPlainString();
        }

        String unit() {
            if (node.unit()==null) return null;
            return switch (node.unit()) {
                case "money" -> node.currency();
                case "price" -> node.currency()+(node.nodeId().equals("perShare") || node.nodeId().endsWith("PerShare")
                        ? "/股" : "/份");
                case "shares" -> "股";
                case "number" -> switch (node.nodeId()) {
                    case "runwayMonths" -> "月";
                    case "impliedPriceToBook" -> "倍";
                    default -> "单位";
                };
                case "ratio" -> "ratio";
                default -> null;
            };
        }

        String display() {
            var value=value();
            if (value==null) return reason(node);
            if ("ratio".equals(unit())) return new BigDecimal(value).movePointRight(2).toPlainString()+"%";
            return value+" "+unit();
        }
    }

    private static Map<String,Item> visible(CalcResult result) {
        var items=new LinkedHashMap<String,Item>();
        for (var n:result.nodes()) {
            if (n.source()!=null || !"2".equals(n.version())) continue;
            var name=name(n.nodeId());
            if (name!=null) items.put(n.nodeId(),new Item("e"+(items.size()+1),name,n));
        }
        return items;
    }

    /** A separate summary only. No chart, private source identifiers, raw fields, notes, evidence or controls. */
    static Projection forAudience(CalcInput input,CalcResult result,ResultLink link,UUID baseRef,Instant asOf,
                                  List<String> attributions) {
        var items=visible(result);
        var primary=items.values().stream().filter(i->i.value()!=null).findFirst().orElseThrow(
                ()->new IllegalArgumentException("no_shareable_result"));
        var period=primary.node().period();
        var date=period==null?"":"首项口径 "+(period.start().equals(period.end())?period.end()
                :period.start()+" 至 "+period.end())+"。";
        var stale=result.nodes().stream().anyMatch(n->n.quality().flags().contains(Flag.STALE));
        return new Projection(1,link,baseRef,asOf.atOffset(ZoneOffset.UTC),stale?"含过期输入，仅供回顾":"基于所选时点的测算",
                false,attributions,summary(input,items,link)+date,null,Map.of(),List.of(),List.of(),null);
    }

    static Projection project(CalcInput input,CalcResult result,ResultLink link,UUID baseRef,Instant asOf) {
        if ("expired".equals(link.status())) throw new IllegalArgumentException("expired");
        var items=visible(result);
        var data=new LinkedHashMap<String,Dataset>();
        var evidence=new ArrayList<Evidence>();
        var byMeasure=new LinkedHashMap<Column,List<Row>>();
        var assumptions=new LinkedHashSet<String>();
        for (var node:result.nodes()) {
            if (node.source()==null) continue;
            assumptions.add(origin(node.source()));
        }
        for (var i:items.values()) {
            evidence.add(new Evidence(i.id(),i.label()));
            if (i.node().nodeId().startsWith("sensitivity.")) continue;
            var value=i.value();
            var col=measure("value","结果",i.unit());
            var cells=new LinkedHashMap<String,String>();
            cells.put("label",i.label());
            if (value!=null) cells.put("value",value);
            byMeasure.computeIfAbsent(col,k->new ArrayList<>()).add(new Row("r"+i.id(),cells,
                    value==null?Map.of("value",reason(i.node())):null,Map.of("value",i.id())));
        }
        byMeasure.forEach((measure,rows)->data.put("metrics"+data.size(),
                new Dataset(List.of(text("label","项目"),measure),List.copyOf(rows))));
        sensitivity(items).ifPresent(grid->data.put("sensitivity",grid));
        var controls=new ArrayList<Control>();
        var parameters=parameters(input);
        if (link.active() && link.rev()==link.headRev() && !data.isEmpty()) {
            controls.addAll(parameters.values());
            if (!controls.isEmpty()) controls.add(Control.action("apply"));
            if (!input.scenario().isEmpty()) controls.add(Control.action("end"));
        }
        var summary=summary(input,items,link);
        if (!parameters.isEmpty()) {
            var rates=new StringJoiner("，","采用","。");
            parameters.values().forEach(p->rates.add(p.label()+" "
                    +new BigDecimal(p.value()).movePointRight(2).toPlainString()+"%"));
            summary+=rates;
        }
        var freshness=result.nodes().stream().anyMatch(n->n.quality().flags().contains(Flag.STALE))
                ?"含过期输入，仅供回顾":"基于所选时点的测算";
        var raw=new Projection(1,link,baseRef,asOf.atOffset(ZoneOffset.UTC),freshness,false,
                List.copyOf(assumptions),summary,null,Collections.unmodifiableMap(data),List.copyOf(controls),
                List.copyOf(evidence),null);
        return new Projection(1,link,baseRef,raw.asOf(),freshness,false,raw.sourceLabels(),summary,null,
                raw.datasets(),raw.controls(),raw.evidence(),plan(raw));
    }

    private static Column text(String id,String label) {
        return new Column(id,"text",null,"text",label,null);
    }

    private static Column measure(String id,String label,String unit) {
        if (unit==null) return text(id,label);
        return new Column(id,"decimal",unit,"ratio".equals(unit)?"percent2":"decimal",label,"calculated");
    }

    private static final Map<Shift,String> STEPS=Map.of(Shift.DOWN,"−100 基点",Shift.BASE,"当前",Shift.UP,"+100 基点");

    private static Optional<Dataset> sensitivity(Map<String,Item> items) {
        var grid=items.entrySet().stream().filter(e->e.getKey().startsWith("sensitivity.")).map(Map.Entry::getValue).toList();
        if (grid.size()!=STEPS.size()*STEPS.size()) return Optional.empty();
        var unit=grid.stream().map(Item::unit).filter(Objects::nonNull).findFirst().orElse(null);
        var columns=new ArrayList<Column>();
        columns.add(text("rate","折现率"));
        var measures=new EnumMap<Shift,Column>(Shift.class);
        for (var g:Shift.values()) measures.put(g,measure("growth"+measures.size(),"增长率 "+STEPS.get(g),unit));
        columns.addAll(measures.values());
        var rows=new ArrayList<Row>();
        CurrentCell current=null;
        for (var r:Shift.values()) {
            var rowId="rate"+rows.size();
            var cells=new LinkedHashMap<String,String>();
            var missing=new LinkedHashMap<String,String>();
            var evidence=new LinkedHashMap<String,String>();
            cells.put("rate",STEPS.get(r));
            for (var g:Shift.values()) {
                var item=items.get(r.cell(g));
                var col=measures.get(g).id();
                var value=item.value();
                if (value==null) missing.put(col,reason(item.node()));
                else {
                    cells.put(col,value);
                    if (r==Shift.BASE && g==Shift.BASE) current=new CurrentCell(rowId,col);
                }
                evidence.put(col,item.id());
            }
            rows.add(new Row(rowId,cells,missing.isEmpty()?null:missing,evidence));
        }
        return Optional.of(new Dataset(List.copyOf(columns),List.copyOf(rows),current));
    }

    private static JsonNode plan(Projection view) {
        var proposal=JsonNodeFactory.instance.objectNode().put("root","body");
        var nodes=proposal.putArray("nodes");
        var children=nodes.addObject().put("id","body").put("kind","stack").putArray("children");
        children.add("summary");
        nodes.addObject().put("id","summary").put("kind","summary").put("bind","impact");
        view.datasets().forEach((id,table)->{
            if (id.equals("sensitivity")) {
                children.add("expand");
                nodes.addObject().put("id","expand").put("kind","disclosure").putArray("children").add(id);
            } else children.add(id);
            var fields=nodes.addObject().put("id",id).put("kind","table").put("dataset",id)
                    .put("label",table.columns().getFirst().id()).putArray("columns");
            table.columns().stream().skip(1).forEach(c->fields.add(c.id()));
        });
        for (var control:view.controls()) {
            if (control.kind().equals("action")) continue;
            children.add(control.id());
            nodes.addObject().put("id",control.id()).put("kind",control.kind()).put("param",control.id())
                    .put("onInput","preview").put("onCommit","apply");
        }
        return ResultPlan.bind(proposal.toString(),view);
    }

    private static String summary(CalcInput input,Map<String,Item> items,ResultLink link) {
        boolean simulation=!input.scenario().isEmpty();
        String state="ended".equals(link.status())?(simulation?"历史模拟已结束。":"已恢复基准。"):simulation?"模拟。":"";
        var focus=switch (input.method()) {
            case "dcf" -> List.of(input.operands().stream().anyMatch(o->o.role().equals("fcff1"))?"enterpriseValue":"equityValue",
                    "terminalShare","perShare");
            case "reverseDcf" -> List.of("impliedRate","impliedGrowth","unavailable");
            case "transition" -> List.of("fcff1","roic1");
            case "bankEquity" -> List.of("equityValue","maxDividend1","capitalHeadroom1");
            case "growthFunding" -> List.of("runwayMonths","successPerShare","failurePerShare");
            case "shareCount" -> List.of("dilutedShares");
            case "roic","incrementalRoic" -> List.of("return");
            case "midCycle" -> List.of("midCycleFcff");
            case "sumOfParts" -> List.of("equityValue");
            default -> List.<String>of();
        };
        var primary=focus.stream().map(items::get).filter(Objects::nonNull).toList();
        if (primary.isEmpty()) primary=items.values().stream().filter(i->i.value()!=null).limit(2).toList();
        if (primary.isEmpty()) primary=items.values().stream().limit(1).toList();
        var body=new StringJoiner("，");
        var gaps=new StringBuilder();
        for (var item:primary) {
            if (item.value()!=null) body.add(item.label()+" "+item.display());
            else if (item.node().nodeId().equals("unavailable")) gaps.append("无法计算，").append(item.display()).append("。");
            else gaps.append(item.label()).append("暂不可得，").append(item.display()).append("。");
        }
        if (body.length()==0 && !gaps.isEmpty()) return state+gaps;
        if (body.length()==0) body.add("没有可展示的计算结果");
        var caution=switch (input.method()) {
            case "dcf" -> sensitivitySummary(items);
            case "reverseDcf" -> "隐含参数不代表预测。";
            case "ownerEarnings" -> "维持性投入取决于更新周期，尚需核实。";
            case "statements","issuerFcf","cfoToFcff" -> "现金差额不能单独说明原因。";
            case "bankEquity" -> "可分配额须满足监管资本约束。";
            case "growthFunding" -> "假设现金消耗固定且融资后同股同权。";
            default -> "";
        };
        return state+body+"。"+caution+gaps;
    }

    private static String sensitivitySummary(Map<String,Item> items) {
        var low=items.get("gridLow");
        var high=items.get("gridHigh");
        if (low==null || high==null || low.value()==null || high.value()==null) return "按年末现金流折现。";
        var range="折现率和增长率各变动 100 基点时，有效估值为 "+low.display()+" 至 "+high.display()+"。";
        var rate=items.get("rateSpan");
        var growth=items.get("growthSpan");
        if (rate==null || growth==null || rate.value()==null || growth.value()==null)
            return range+"部分组合无效，无法比较两项敏感度。";
        int comparison=new BigDecimal(rate.value()).compareTo(new BigDecimal(growth.value()));
        return range+(comparison==0?"按显示精度，两项影响相当。":comparison>0?"对折现率更敏感。":"对永续增长率更敏感。");
    }

    private static String reason(Node n) {
        if (n.reason()==null) return "超出显示精度";
        return switch (n.reason()) {
            case "require_positive_rate_above_growth" -> "折现率须高于增长率";
            case "growth_below_floor" -> "增长率须高于 −100%";
            case "non_positive_rate" -> "折现率须为正";
            case "non_positive_stable_cash_flow" -> "稳态现金流须为正";
            case "steady_state_not_supported" -> "稳态或杠杆可持续性未确认";
            case "non_positive_base","non_positive_denominator" -> "分母非正";
            case "non_positive_or_immaterial_capital" -> "资本基数非正或过小";
            case "non_positive_value" -> "价值非正，无法计算占比";
            case "unverified_comparable_target","require_verified_quote" -> "缺少同口径的已核价格";
            case "missing_equity_bridge","incomplete_equity_bridge" -> "尚未核全债务等股权调整项";
            case "require_diluted_shares_at_valuation_date","missing_diluted_shares" -> "缺少同日完全稀释股数";
            case "investment_already_in_cash_flow" -> "投资已计入现金流";
            case "incentives_counted_twice" -> "股权激励重复扣除";
            case "cash_flow_and_rate_mismatch" -> "现金流与折现率口径不匹配";
            case "monotonicity_unproven_possible_multiple_roots" -> "区间单调性未证实，可能有多解";
            case "no_root_in_interval" -> "区间内无解";
            case "unsustainable_payout_or_capital_shortfall" -> "股利不可持续或资本不足";
            case "insufficient_runway" -> "融资不足以支撑到盈亏平衡";
            case "non_positive_unit_contribution" -> "单位贡献非正，增加销量无法覆盖固定成本";
            case "missing_failure_probability" -> "未提供失败概率";
            case "currency_mismatch","forecast_currency_or_scale","bridge_currency_mismatch" -> "币种或计量倍率不一致";
            case "non_adjacent_cumulative","incomparable_basis","non_contiguous_forecast" -> "期间或报表口径不可比";
            default -> "缺少可用的同口径输入";
        };
    }

    static String origin(Operand source) {
        if (source.literal()!=null) return source.literal().author()==Operand.Author.user?"本人输入":"助手假设";
        return source.factRef()!=null?"获准的证据字段":"已授权计算";
    }

    static Optional<Detail> detail(CalcResult result,String item) {
        var items=visible(result);
        return items.values().stream().filter(i->i.id().equals(item)).findFirst().map(i->{
            var n=i.node();
            var inputs=new LinkedHashSet<String>();
            for (var key:n.inputs()) {
                var previous=items.get(key);
                if (previous!=null) inputs.add(previous.label());
                else if (key.startsWith("input.")) inputs.add(role(key.substring(6)));
            }
            var date=n.period()==null?"":" · "+(n.period().basis().equals("instant")?n.period().end()
                    :n.period().start()+" 至 "+n.period().end());
            var text=i.label()+" "+i.display()+date+"。"+formula(n)+" 使用"+String.join("、",inputs)+"。";
            if (n.method().equals("reverseDcf") && n.value()!=null)
                text+="计算值 "+n.value()+("ratio".equals(n.unit())?"（小数率）":" "+n.currency())+"。";
            if (n.quality().flags().contains(Flag.UNVERIFIED)) text+="含未经核实的输入。";
            var breakdown=n.method().equals("dcf") && n.nodeId().startsWith("sensitivity.") && i.value()!=null
                    ?DcfBreakdown.of(result,n):null;
            return new Detail(item,text+"按第 2 版公式以十进制计算，展示按最接近值舍入，等距时取偶数。",breakdown);
        });
    }

    private static String formula(Node n) {
        return switch (n.method()) {
            case "quarter" -> "首季取本期累计，其余季度以同一基线的相邻累计流量相减。";
            case "ttm" -> "连续四季求和，或上个完整财年加本年累计再减上年同期累计。";
            case "yoy" -> "两期相减，增长率以正的上年同期为分母。";
            case "ownerEarnings" -> "正常化盈利加非现金调整，减维持开支和必要营运增量。以经营现金起算时仅减维持开支。";
            case "prepayment" -> "预付和交付时的新增现金支付相加，结转不重复扣减。";
            case "fcff" -> "税后经营利润加非现金项，减资本开支和营运资金增量。";
            case "fcfe" -> "净利润加非现金项和净举债，减资本开支和营运资金增量。";
            case "cfoToFcff" -> "从经营现金还原已扣经营利息，减税盾和资本开支，再计入其他调整。";
            case "issuerFcf" -> "经营现金减资本、内容及租赁支出。发行人调整口径另列。";
            case "roic" -> "税后经营利润除以平均经营投入资本。";
            case "incrementalRoic" -> "同口径税后经营利润增量除以投入资本增量。";
            case "dcf","equityBridge" -> switch (n.nodeId()) {
                case "terminalShare" -> "终值现值除以总估值。";
                case "gridLow","gridHigh" -> "只在九格敏感性表的有效组合中取极值，区间不代表概率。";
                case "rateSpan","growthSpan" -> "固定另一变量，比较上下各 100 基点的估值差额绝对值。";
                case "equityValue" -> n.inputs().contains("enterpriseValue") || n.inputs().contains("input.enterpriseValue")
                        ?"企业价值加超额现金与未计价投资，减有息债务、优先权、少数权益和其他权利。"
                        :"逐年股东现金流与终值按股权成本折现，不再扣债。";
                case "perShare" -> "普通股价值除以估值日完全稀释股数。";
                case "impliedReinvestmentRate","reinvestmentGap" -> "稳态增长率除以新增资本回报率，再核对与假设的差额。";
                default -> "逐年现金流折至期初，终值按稳定期首年现金流除以折现率与增长率之差后再折现。";
            };
            case "reverseDcf" -> n.nodeId().startsWith("target")
                    ?"同期已核价格乘稀释股数得到普通股价值，反向调整超额资产和其他权利得到企业价值。"
                    :"验证单调性后在给定区间二分求解，残差为同口径估值与目标值之差。";
            case "marginOfSafety" -> "一减去同权益已核价格除以每股内在价值。";
            case "shareCount" -> "已发行股数减库存股，再计入其他类别、已授予权利与转股产生的净稀释。";
            case "adr" -> "普通股每股价值乘生效的每份股数，按指定方向换汇，费用另列。";
            case "wacc" -> "股权成本及税后债务成本按市场价值权重加总。";
            case "bankEquity" -> "剩余收益为综合收益减期初普通权益乘股权成本。最大股利按满足期末资本约束且不靠新融资计算。";
            case "growthFunding" -> "资金需求按每月消耗与盈亏平衡时间估算。成功和失败情景均按融资后的稀释股数分摊。";
            case "sumOfParts" -> "按有效权益比例归集独立分部价值，扣控股层权利、交叉持股和内部往来。";
            case "midCycle" -> "按中周期产量和单位价差求经营利润，再扣税和再投资。";
            case "transition" -> "税后经营利润减净再投资得到企业现金流，资本回报以平均投入资本为分母。亏损不预认抵税收益。";
            case "fundNav" -> "净资产除以基金份额。含分配的持有收益与基准收益相减得到跟踪偏差。";
            case "reitCash" -> "按出租率估计租金，再扣现金成本、维护投入和偿债。";
            default -> switch (n.nodeId()) {
                case "cashConversion" -> "经营现金流除以合并净利润。";
                case "netMargin" -> "合并净利润除以营业收入。";
                case "balanceResidual" -> "资产减负债和权益。";
                case "cashResidual" -> "期末现金减期初现金和现金净变动。";
                default -> "按同一报表口径逐项求差额。";
            };
        };
    }

    private static String role(String key) {
        var role=key.replaceFirst("[0-9]+$","");
        if (PARAMETERS.containsKey(role)) return PARAMETERS.get(role).label();
        return switch (role) {
            case "fcff" -> "企业现金流";
            case "fcfe" -> "股东现金流";
            case "stableNext" -> "稳态下一年现金流";
            case "stable" -> "稳态前提";
            case "dilutedShares" -> "完全稀释股数";
            case "interestBearingDebt" -> "有息债务";
            case "excessCash" -> "超额现金";
            case "nonOperatingInvestments" -> "非经营投资";
            case "minority" -> "少数权益";
            case "current" -> "本期数";
            case "previous" -> "可比前期数";
            case "netIncome" -> "净利润";
            case "revenue" -> "营业收入";
            case "reinvestment" -> "净再投资";
            case "operatingMargin" -> "营业利润率";
            case "cashTaxRate" -> "现金税率";
            case "operatingCash" -> "经营现金流";
            case "capex" -> "资本支出";
            case "maintenance" -> "维护支出";
            case "nonCash" -> "非现金调整";
            case "workingCapitalChange" -> "营运资金增量";
            case "marketPrice" -> "同期价格";
            case "openingBook" -> "期初权益";
            case "minimumBook" -> "最低资本";
            default -> "相应口径的输入";
        };
    }

    private static String name(String id) {
        if (id.startsWith("sensitivity.")) {
            for (var r:Shift.values()) for (var g:Shift.values())
                if (id.equals(r.cell(g)))
                    return "折现率 "+STEPS.get(r)+"，增长率 "+STEPS.get(g);
        }
        String base=id.replaceFirst("[0-9]{1,2}$","");
        String label=switch (base) {
            case "singleQuarter" -> "单季流量";
            case "trailing" -> "过去十二个月";
            case "growth" -> "同比增速";
            case "change" -> "同比增减额";
            case "netMargin" -> "净利率";
            case "cashConversion" -> "经营现金与合并净利之比";
            case "incomeMinusCash" -> "净利与经营现金差额";
            case "simpleCashGap" -> "经营现金减购建支出";
            case "balanceResidual" -> "资产负债勾稽差额";
            case "cashResidual" -> "现金勾稽差额";
            case "profitBasis" -> "利润基数";
            case "capitalBasis" -> "资本基数";
            case "return" -> "投入资本回报率";
            case "cashPaid" -> "累计现金支付";
            case "fcff" -> "企业自由现金流";
            case "fcfe" -> "股权自由现金流";
            case "ownerEarnings" -> "所有者收益估计";
            case "reportedFcf" -> "披露口径自由现金流";
            case "impliedAdjustment" -> "倒算调整差额";
            case "pvExplicit" -> "显式期现值";
            case "pvTerminal" -> "终值现值";
            case "terminalShare" -> "终值占比";
            case "gridLow" -> "敏感性区间下限";
            case "gridHigh" -> "敏感性区间上限";
            case "rateSpan" -> "折现率影响幅度";
            case "growthSpan" -> "增长率影响幅度";
            case "salesGrowth" -> "收入增速";
            case "nopat" -> "税后经营利润";
            case "nopatMargin" -> "税后经营利润率";
            case "closingCapital" -> "期末投入资本";
            case "roic" -> "投入资本回报率";
            case "netReinvestmentRate" -> "净再投资率";
            case "enterpriseValue" -> "企业价值";
            case "equityValue" -> "普通股价值";
            case "perShare" -> "每股价值";
            case "impliedReinvestmentRate" -> "隐含再投资率";
            case "reinvestmentGap" -> "再投资率差额";
            case "impliedRate" -> "隐含折现率";
            case "impliedGrowth" -> "隐含增长率";
            case "targetEnterpriseValue" -> "报价对应企业价值";
            case "targetEquityValue" -> "报价对应股权价值";
            case "rootLower" -> "收敛下界";
            case "rootUpper" -> "收敛上界";
            case "residual" -> "反解残差";
            case "costOfEquity" -> "股权成本";
            case "afterTaxDebtCost" -> "税后债务成本";
            case "wacc" -> "加权平均资本成本";
            case "outstandingShares" -> "流通在外股数";
            case "dilutedShares" -> "完全稀释股数";
            case "perAdr" -> "每份存托凭证价值";
            case "afterDepositaryFee" -> "扣存托费后价值";
            case "marginOfSafety" -> "安全边际";
            case "comprehensiveIncome" -> "综合收益";
            case "residualIncome" -> "剩余收益";
            case "adjustedRoe" -> "综合收益与期初权益之比";
            case "impliedPriceToBook" -> "估值对应市净率";
            case "maxDividend" -> "可持续股利上限";
            case "capitalHeadroom" -> "资本余量";
            case "closingBook" -> "期末普通权益";
            case "runwayMonths" -> "可用现金月数";
            case "fundingNeed" -> "资金缺口";
            case "breakEvenVolume" -> "月度盈亏平衡销量";
            case "newShares" -> "新增股份";
            case "postFundingShares" -> "融资后股数";
            case "dilution" -> "稀释比例";
            case "failurePerShare" -> "失败残值（每股）";
            case "successPerShare" -> "成功情景（每股）";
            case "expectedPerShare" -> "概率加权每股价值";
            case "normalizedVolume" -> "中周期销量";
            case "midCycleOperatingProfit" -> "中周期营业利润";
            case "midCycleFcff" -> "中周期企业现金流";
            case "replacementReturn" -> "税后经营利润与重置成本之比";
            case "attributableValue" -> "分部归属价值";
            case "netAssets" -> "净资产";
            case "navPerUnit" -> "每份净值";
            case "trackingDifference" -> "跟踪偏差";
            case "netOperatingIncome" -> "物业净营业收入";
            case "distributableCash" -> "可分配现金";
            case "distributionCoverage" -> "分配覆盖率";
            case "unavailable" -> "无法计算";
            default -> null;
        };
        return label==null || id.equals(base)?label:label+"（"+id.substring(base.length())+"）";
    }
}
