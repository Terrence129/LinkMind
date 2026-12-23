package com.linkmind.finance.result;

import com.linkmind.conversation.result.Projection.Breakdown;
import com.linkmind.conversation.result.Projection.DetailRow;
import com.linkmind.finance.calculation.CalcResult;
import com.linkmind.finance.calculation.CalcResult.Node;
import com.linkmind.finance.calculation.ValuationDcf;
import com.linkmind.finance.calculation.ValuationDcf.Shift;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static java.math.RoundingMode.HALF_EVEN;

/** Only the selected cell's normalized, authorized inputs. Never copy free-form notes or source identifiers. */
final class DcfBreakdown {
    private DcfBreakdown() {}

    static Breakdown of(CalcResult graph,Node cell) {
        var inputs=new HashMap<String,Node>();
        for (var node:graph.nodes())
            if (node.source()!=null && cell.inputs().contains(node.nodeId())) inputs.put(node.source().role(),node);
        boolean firm=inputs.containsKey("fcff1");
        var kind=firm?"fcff":"fcfe";
        var flows=new ArrayList<Node>();
        for (int n=1;inputs.containsKey(kind+n);n++) flows.add(inputs.get(kind+n));
        var capital=inputs.get(firm?"wacc":"costOfEquity");
        var growth=inputs.get("growth");
        for (var r:Shift.values()) for (var g:Shift.values()) {
            if (!cell.nodeId().equals(r.cell(g))) continue;
            var rate=r.apply(amount(capital));
            var terminalGrowth=g.apply(amount(growth));
            var next=inputs.get("stableNext");
            var schedule=ValuationDcf.schedule(flows.stream().map(DcfBreakdown::amount).toList(),
                    rate,terminalGrowth,next==null?null:amount(next));
            var pv=schedule.valuation();
            if (pv.total().round(MathContext.DECIMAL128).compareTo(amount(cell))!=0) return null;
            var rows=new ArrayList<DetailRow>();
            rows.add(new DetailRow("本格参数","折现率 "+parameter(rate,capital)
                    +"\n永续增长率 "+parameter(terminalGrowth,growth)));
            for (int i=0;i<flows.size();i++) {
                var flow=flows.get(i);
                var year=schedule.years().get(i);
                var factor=year.factor().round(new MathContext(10,HALF_EVEN)).stripTrailingZeros();
                rows.add(new DetailRow("第 "+(i+1)+" 年 · "+flow.period().end()+" · "+origin(flow),
                        (firm?"企业自由现金流 ":"股东自由现金流 ")+exact(amount(flow))
                                +"\n折现因子 "+factor+" · 现值 "+money(year.present())));
            }
            rows.add(new DetailRow("显式期现值",money(pv.explicit())));
            rows.add(new DetailRow("稳态首年现金流",exact(pv.nextCash())+" · "+
                    (next==null?"末年现金流 × (1 + 本格永续增长率)":next.period().end()+" · "+origin(next)+" · 固定输入")));
            rows.add(new DetailRow("第 "+flows.size()+" 年末终值",money(pv.terminalValue())+
                    " · 折至估值日 "+money(pv.terminal())));
            rows.add(new DetailRow(firm?"企业价值":"股权价值",money(amount(cell))
                    +" · 用未舍入的现值合计"));
            return new Breakdown("逐年现金流与终值 · "+cell.currency(),List.copyOf(rows));
        }
        return null;
    }

    private static String origin(Node n) { return CalculationProjection.origin(n.source()); }
    private static String parameter(BigDecimal value,Node input) {
        var base=amount(input);
        return percent(value)+" · "+(value.compareTo(base)==0?"":"由 "+percent(base)+" 调整 · ")+origin(input);
    }
    private static BigDecimal amount(Node n) { return new BigDecimal(n.value()); }
    private static String money(BigDecimal value) { return value.setScale(2,HALF_EVEN).toPlainString(); }
    private static String exact(BigDecimal value) {
        var trimmed=value.stripTrailingZeros();
        return trimmed.setScale(Math.max(2,trimmed.scale())).toPlainString();
    }
    private static String percent(BigDecimal value) { return exact(value.movePointRight(2))+"%"; }
}
