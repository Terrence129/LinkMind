package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.Projection.*;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.conversation.result.ResultPlan;
import com.linkmind.finance.portfolio.Portfolio.*;
import com.linkmind.finance.portfolio.PortfolioExposure;
import com.linkmind.finance.portfolio.PortfolioPerformance;
import com.linkmind.finance.portfolio.PortfolioScenario;
import com.linkmind.finance.portfolio.PortfolioScenario.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static com.linkmind.finance.portfolio.Portfolio.VENUES;
import static java.math.RoundingMode.HALF_EVEN;

/** Build display and export values from the same authorized revision. No raw custody or provider labels. */
final class PortfolioProjection {
    private static final JsonMapper JSON=JsonMapper.builder().build();
    private static final DateTimeFormatter TIME=DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss XXX");
    private static final Map<Factor,String> FACTORS=Map.of(Factor.price,"价格",Factor.quantity,"数量",
            Factor.fx,"汇率",Factor.cash,"现金");

    private PortfolioProjection() {}

    private record Parameter(String ref, Factor factor) {
        String id() { return factor+"_"+ref; }
        String label(String base) {
            return VENUES.getOrDefault(ref,ref)+FACTORS.get(factor)
                    +(factor==Factor.fx ? "（每 "+ref+" 折 "+base+"）" : "");
        }
        String min() { return factor==Factor.fx ? "-0.9999" : "-1"; }
        Control control(BigDecimal value,String base) {
            return new Control(id(),factor==Factor.price ? "range" : "number",label(base)+"变化","ratio",
                    value.setScale(4,HALF_EVEN).toPlainString(),min(),"10","0.0001",null,true,null);
        }
    }

    /** Only a held market, actual currency conversion or real cash bucket can be a shock target. */
    private static Map<Parameter,BigDecimal> parameters(PortfolioScenario scenario) {
        var params=new LinkedHashMap<Parameter,BigDecimal>();
        for (var shock:scenario.shocks()) params.put(new Parameter(shock.targetRef(),shock.factor()),shock.value());
        for (var row:scenario.portfolio().positions()) {
            if (row.kind()==Kind.security && VENUES.containsKey(row.market())) {
                params.putIfAbsent(new Parameter(row.market(),Factor.price),BigDecimal.ZERO);
                params.putIfAbsent(new Parameter(row.market(),Factor.quantity),BigDecimal.ZERO);
            }
            if (row.kind()==Kind.cash) params.putIfAbsent(new Parameter(row.currency(),Factor.cash),BigDecimal.ZERO);
            if (!row.currency().equals(scenario.portfolio().baseCurrency()))
                params.putIfAbsent(new Parameter(row.currency(),Factor.fx),BigDecimal.ZERO);
        }
        return params;
    }

    static List<Control> controls(PortfolioScenario scenario) {
        return controls(scenario,scenario.hidden(null));
    }

    private static List<Control> controls(PortfolioScenario scenario,Hidden value) {
        var controls=new ArrayList<Control>();
        if (value.covered()==value.count()) {
            parameters(scenario).forEach((p,v)->controls.add(p.control(v,scenario.portfolio().baseCurrency())));
            if (!controls.isEmpty()) controls.add(Control.action("apply"));
        }
        if (!scenario.shocks().isEmpty()) controls.add(Control.action("end"));
        controls.add(Control.action("refresh"));
        controls.add(Control.action("hide"));
        controls.add(Control.action("reveal"));
        return List.copyOf(controls);
    }

    static PortfolioScenario apply(PortfolioScenario scenario,Map<String,String> inputs) {
        if (inputs.isEmpty() || inputs.size()>64) throw new IllegalArgumentException("shock_count");
        var changes=new ArrayList<Shock>();
        for (var parameter:parameters(scenario).keySet()) {
            if (!inputs.containsKey(parameter.id())) continue;
            var text=inputs.get(parameter.id());
            if (text==null || !text.matches("-?(0|[1-9][0-9]?)([.][0-9]{1,4})?"))
                throw new IllegalArgumentException("invalid_decimal");
            var value=new BigDecimal(text);
            var control=parameter.control(value,scenario.portfolio().baseCurrency());
            if (value.compareTo(new BigDecimal(control.min()))<0 || value.compareTo(new BigDecimal(control.max()))>0)
                throw new IllegalArgumentException("shock_out_of_range");
            changes.add(new Shock(parameter.ref,parameter.factor,Change.relative,value.stripTrailingZeros(),"ratio"));
        }
        if (changes.size()!=inputs.size()) throw new IllegalArgumentException("unknown_control");
        return scenario.apply(changes,false,true);
    }

    static Projection project(PortfolioScenario scenario,Market compareTo,ResultLink link,UUID baseRef,
                              boolean hidden,boolean output) {
        if ("expired".equals(link.status())) throw new IllegalArgumentException("expired");
        hidden|=output;
        boolean simulation=!scenario.shocks().isEmpty();
        var displayed=scenario.hidden(simulation ? null : compareTo);
        var zone=zone(displayed);
        var asOf=scenario.base().asOf().atZone(zone).toOffsetDateTime();
        boolean active=link.active() && link.rev()==link.headRev();
        List<Control> controls=output ? List.of() : active ? controls(scenario,displayed) : List.of(Control.action("hide"));
        var datasets=new LinkedHashMap<String,Dataset>();
        var summary=new StringBuilder();
        boolean ended="ended".equals(link.status());
        if (simulation) {
            summary.append(ended && !active ? "历史模拟（已结束）。" : "模拟。");
            var changes=new StringJoiner("，");
            for (var s:scenario.shocks()) changes.add(new Parameter(s.targetRef(),s.factor()).label(scenario.portfolio().baseCurrency())
                    +" "+percent(s.value().setScale(4,HALF_EVEN).toPlainString(),true));
            if (scenario.shocks().stream().noneMatch(s->s.factor()==Factor.fx)) changes.add("汇率不变");
            else if (scenario.shocks().stream().noneMatch(s->s.factor()==Factor.price)) changes.add("本币价格不变");
            summary.append(changes).append("。");
        } else if (ended) summary.append("已结束模拟，恢复 ").append(TIME.format(asOf)).append(" 基准。");
        if (displayed.change()!=null)
            summary.append(compareTo==null || simulation ? "组合较基准约 " : "组合较上次基准约 ")
                    .append(percent(displayed.change(),true)).append("。");
        if (compareTo!=null && simulation) {
            var baseline=scenario.end().hidden(compareTo);
            if (baseline.change()!=null)
                summary.append("新基准较上次约 ").append(percent(baseline.change(),true)).append("。");
        }
        if (hidden) summary.append("金额已隐藏。");
        if (displayed.covered()!=displayed.count()) {
            summary.append("可计价 ").append(displayed.covered()).append("/").append(displayed.count())
                    .append(" 笔，缺少可比报价、汇率或公司行动依据，未计算整体净值和权重。");
        } else if (displayed.weights().isEmpty()) summary.append("组合净值非正，无法计算净权重或整体变动率。");
        var amounts=hidden ? null : scenario.amounts();
        if (amounts!=null && amounts.net()!=null)
            summary.append("净值 ").append(amounts.net()).append(" ").append(amounts.currency()).append("。");
        if (!displayed.weights().isEmpty()) {
            var overview=new StringJoiner("，");
            displayed.weights().stream().limit(3).forEach(w->overview.add(label(w.group())+" "+percent(w.weight(),false)));
            summary.append(overview).append("。");
        }
        var before=simulation ? scenario.end() : compareTo==null ? null
                : new PortfolioScenario(scenario.portfolio(),compareTo,List.of());
        if (!displayed.weights().isEmpty() || amounts!=null && amounts.net()!=null)
            datasets.put("weights",allocation(displayed,before,simulation,amounts));
        supplements(scenario,zone,summary,datasets);
        var evidence=List.of(new Evidence("basis","基准、来源与计算口径"));
        String freshness=displayed.covered()==displayed.count() ? delay(displayed.freshness())
                : "部分覆盖 · "+delay(displayed.freshness());
        var projection=new Projection(1,link,baseRef,asOf,freshness,hidden,
                sources(displayed),summary.toString(),null,Collections.unmodifiableMap(datasets),controls,evidence,null);
        if (output || datasets.isEmpty()) return projection;
        return new Projection(1,link,baseRef,asOf,projection.freshness(),hidden,projection.sourceLabels(),
                projection.summaryMarkdown(),null,projection.datasets(),controls,evidence,plan(projection));
    }

    /** An inspection does not replace the active base or apply its simulation to the new quotes. */
    static Projection inspected(Projection head,PortfolioScenario baseline,Market latest) {
        if (!head.asOf().toInstant().equals(baseline.base().asOf()))
            throw new IllegalArgumentException("inspection_base_changed");
        var next=baseline.end().refresh(baseline.portfolio(),latest,null,false).inspected();
        var view=next.hidden(baseline.base());
        var at=TIME.format(latest.asOf().atZone(zone(view)));
        String impact=view.change()==null ? "净值非正，无法比较整体变动率" : "较原基准约 "+percent(view.change(),true);
        String note="另看 "+at+" 的"+delay(view.freshness())+"，未套用模拟，"+impact+"。原基准"
                +(baseline.shocks().isEmpty() ? "" : "与当前模拟")+"保持不变。";
        var labels=new ArrayList<>(head.sourceLabels());
        for (var label:sources(view)) labels.add("新行情对照 · "+label);
        return new Projection(head.schemaVersion(),head.link(),head.baseRef(),head.asOf(),head.freshness(),
                head.hidden(),List.copyOf(labels),head.summaryMarkdown()+"\n\n"+note,null,
                head.datasets(),head.controls(),head.evidence(),head.plan());
    }

    private static String label(String group) {
        return switch (group) {
            case "CASH" -> "现金";
            case "LIABILITY" -> "负债";
            default -> VENUES.getOrDefault(group,"其他");
        };
    }

    private static String percent(String ratio,boolean signed) {
        var n=new BigDecimal(ratio);
        return (signed && n.signum()>0 ? "+" : "")+n.movePointRight(2).setScale(2,HALF_EVEN).toPlainString()+"%";
    }

    private static Column labelColumn(String id,String name) {
        return new Column(id,"text",null,"text",name,null);
    }

    private static Column rateColumn(String id,String name) {
        return new Column(id,"decimal","ratio","percent2",name,"net");
    }

    private static Dataset allocation(Hidden displayed,PortfolioScenario before,boolean simulation,Amounts amounts) {
        var columns=new ArrayList<Column>();
        columns.add(labelColumn("market","分组"));
        var baseline=new HashMap<String,String>();
        if (before!=null && !displayed.weights().isEmpty())
            before.hidden(null).weights().forEach(w->baseline.put(w.group(),w.weight()));
        var rates=new LinkedHashMap<String,String>();
        displayed.weights().forEach(w->rates.put(w.group(),w.weight()));
        if (!baseline.isEmpty()) columns.add(rateColumn("baseWeight",simulation ? "基准" : "上次基准"));
        String current=baseline.isEmpty() ? "baseWeight" : simulation ? "scenarioWeight" : "currentWeight";
        if (!rates.isEmpty()) columns.add(rateColumn(current,simulation ? "模拟" : "当前"));
        var money=new HashMap<String,String>();
        if (amounts!=null) {
            columns.add(new Column("amount","decimal",amounts.currency(),"decimal","折算额","net"));
            amounts.groups().forEach(a->money.put(a.group(),a.value()));
        }
        var rows=new ArrayList<Row>();
        // Ordering is itself visible. Sort only by the ratios that the reader can see.
        var groups=new TreeSet<>(Comparator.<String,BigDecimal>comparing(k->new BigDecimal(rates.getOrDefault(k,"0")))
                .reversed().thenComparing(String::compareTo));
        groups.addAll(rates.keySet());
        groups.addAll(money.keySet());
        for (var group:groups) {
            var cells=new LinkedHashMap<String,String>();
            var missing=new HashMap<String,String>();
            var evidence=new HashMap<String,String>();
            cells.put("market",label(group));
            if (!baseline.isEmpty()) {
                if (baseline.containsKey(group)) cells.put("baseWeight",baseline.get(group));
                else missing.put("baseWeight","基准无该项");
            }
            if (rates.containsKey(group)) cells.put(current,rates.get(group));
            if (money.containsKey(group)) cells.put("amount",money.get(group));
            cells.keySet().stream().filter(id->!id.equals("market")).forEach(id->evidence.put(id,"basis"));
            rows.add(new Row("row"+(rows.size()+1),cells,missing.isEmpty()?null:missing,evidence));
        }
        return new Dataset(List.copyOf(columns),List.copyOf(rows));
    }

    private static void supplements(PortfolioScenario scenario,ZoneId zone,StringBuilder summary,
                                    Map<String,Dataset> datasets) {
        var portfolio=scenario.portfolio();
        if (!portfolio.funds().isEmpty()) {
            var known=new HashMap<UUID,PortfolioExposure.Classification>();
            for (var p:portfolio.positions()) if (p.instrument()!=null)
                known.put(p.instrument(),new PortfolioExposure.Classification(null,p.currency(),null,null,null));
            var exposure=PortfolioExposure.analyze(scenario,PortfolioExposure.Dimension.currency,known);
            if (!exposure.weights().isEmpty()) {
                var rows=new ArrayList<Row>();
                new TreeMap<>(exposure.weights()).forEach((key,ratio)->rows.add(new Row("part"+(rows.size()+1),
                        Map.of("currency",key.equals("UNKNOWN") ? "未覆盖" : key,"weight",ratio),
                        null,Map.of("weight","basis"))));
                datasets.put("exposure",new Dataset(List.of(labelColumn("currency","穿透币种"),
                        rateColumn("weight","净值占比")),List.copyOf(rows)));
                summary.append("基金按披露日穿透，最早资料日为 ")
                        .append(Collections.min(exposure.disclosures().values()).atZone(zone).toLocalDate()).append("。");
                if (!exposure.gaps().isEmpty()) summary.append("未覆盖部分单列。");
            }
        }
        if (!portfolio.ledger().isEmpty()) {
            summary.append("本人流水重建，未经核验的历史表现，不包含模拟。");
            try {
                var r=PortfolioPerformance.reconstruct(portfolio,zone);
                summary.append("累计时间加权收益 ").append(returnText(r.twr())).append("，资金加权年收益 ")
                        .append(returnText(r.mwr())).append("。");
                if (r.gaps().contains("multiple_mwr_roots")) summary.append("资金加权收益存在多解。");
                if (r.gaps().contains("no_mwr_root")) summary.append("资金加权收益无解。");
                if (r.gaps().contains("short_annualization_period")) summary.append("期间不足一年，未年化。");
                if (r.gaps().contains("missing_pre_flow_value")) summary.append("缺少出入金前净值。");
                if (r.gaps().contains("missing_flow_fx")) summary.append("缺少出入金日汇率。");
            } catch (IllegalArgumentException invalid) {
                summary.append("流水时序或估值不完整，无法计算收益。");
            }
        }
    }

    private static String returnText(BigDecimal rate) {
        return rate==null ? "不可用" : percent(rate.setScale(4,HALF_EVEN).toPlainString(),true);
    }

    private static ZoneId zone(Hidden shown) {
        return shown.observations().isEmpty() ? ZoneOffset.UTC : ZoneId.of(shown.observations().getFirst().zone());
    }

    private static String delay(Delay delay) {
        return switch (delay) {
            case realtime -> "实时行情";
            case delayed -> "延迟行情";
            case unknown -> "时效未知";
            case snapshot -> "本人快照";
            case stale -> "已过期";
            case suspended -> "停牌参考";
            case closed -> "休市参考";
        };
    }

    private static List<String> sources(Hidden displayed) {
        var labels=new LinkedHashSet<String>();
        for (var o:displayed.observations()) {
            String session=switch (o.session()) {
                case "regular" -> "正常时段";
                case "pre" -> "盘前";
                case "post" -> "盘后";
                case "auction" -> "竞价";
                case "closed" -> "休市";
                default -> "时段未知";
            };
            var group=o.group().contains("/") ? o.group().replace("/"," 兑 ") : label(o.group());
            String source=o.delayStatus()==Delay.realtime ? "已授权行情源" : "本人提供";
            var zone=ZoneId.of(o.zone());
            labels.add(group+" · "+source+" · "+delay(o.delayStatus())+" · "+session+" · "+zone.getId()
                    +" · 观察 "+TIME.format(o.observedAt().atZone(zone))+" · 收到 "+TIME.format(o.receivedAt().atZone(zone)));
            if (labels.size()>=64) {
                if (displayed.observations().size()>64) labels.add("其余记录未逐项列出");
                break;
            }
        }
        return labels.isEmpty() ? List.of("本人快照") : List.copyOf(labels);
    }

    static String basis(PortfolioScenario scenario) {
        var view=scenario.hidden(null);
        return "按本人确认的只读持仓和未复权报价计算。按生效日调整拆合股和分红，按报价乘数折算，"
                +"外币按对应方向换为 "+scenario.portfolio().baseCurrency()+"。现金计入，负债与空头计负。"
                +"分组金额除以组合净值得到权重，按原数计算后保留两位百分数，恰逢中点时取偶数。"
                +"模拟仅覆盖所选因子，结束后恢复原基准。"
                +(scenario.portfolio().ledger().isEmpty() ? "" : "收益重建按外部出入金切段，年收益按实际日数除以 365 求解。")
                +"\n"+String.join("\n",sources(view));
    }

    private static JsonNode plan(Projection view) {
        var proposal=JSON.createObjectNode().put("root","body");
        var nodes=proposal.putArray("nodes");
        var children=nodes.addObject().put("id","body").put("kind","stack").putArray("children");
        children.add("summary");
        nodes.addObject().put("id","summary").put("kind","summary").put("bind","impact");
        view.datasets().forEach((name,dataset)->{
            var ratio=dataset.columns().stream().filter(c->"percent2".equals(c.format())).reduce((a,b)->b);
            if (dataset.rows().size()>=4 && ratio.isPresent()) {
                children.add(name+"Chart");
                nodes.addObject().put("id",name+"Chart").put("kind","chart").put("mark","bar")
                        .put("dataset",name).put("x",dataset.columns().getFirst().id()).put("y",ratio.get().id());
            }
            children.add(name);
            var columns=nodes.addObject().put("id",name).put("kind","compare").put("dataset",name)
                    .put("label",dataset.columns().getFirst().id()).putArray("columns");
            dataset.columns().stream().skip(1).forEach(c->columns.add(c.id()));
        });
        var inputs=view.controls().stream().filter(c->!"action".equals(c.kind())).toList();
        if (inputs.size()>28) return null;
        var slots=children;
        for (int i=0;i<inputs.size();i++) {
            if (i==1) {
                children.add("more");
                slots=nodes.addObject().put("id","more").put("kind","disclosure").putArray("children");
            }
            var input=inputs.get(i);
            slots.add(input.id());
            nodes.addObject().put("id",input.id()).put("kind",input.kind()).put("param",input.id())
                    .put("onInput","preview").put("onCommit","apply");
        }
        if (view.controls().stream().anyMatch(c->"end".equals(c.id()))) {
            children.add("end");
            nodes.addObject().put("id","end").put("kind","action").put("action","end");
        }
        children.add("source");
        nodes.addObject().put("id","source").put("kind","evidence").put("bind","basis");
        return ResultPlan.bind(JSON.writeValueAsString(proposal),view);
    }
}
