package com.linkmind.finance.calculation;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static java.math.MathContext.DECIMAL128;

final class Accounting {
    static final String METHODS = """
            quarter(current,previous cumulative except Q1), ttm(q1..q4 consecutive or annual,current,previous),
            yoy(current,previous), statements(revenue,netIncome,operatingCash,assets,liabilities,equity,openingCash,
            netCashChange,closingCash,capex; omit unavailable groups), ownerEarnings(normalizedIncome,nonCash,
            maintenance,workingCapitalChange OR operatingCash,maintenance), prepayment(prepaid,settlement,reclassified),
            fcff(nopat,nonCash,capex,workingCapitalChange), fcfe(netIncome,nonCash,capex,workingCapitalChange,netBorrowing),
            cfoToFcff(operatingCash,capex,taxShield,otherAdjustments,operatingInterest OR financingInterest),
            issuerFcf(operatingCash,capex,content,lease,optional issuerAdjustedFcf), roic(nopat,openingCapital,closingCapital,
            capitalFloor), incrementalRoic(nopat,priorNopat,openingCapital,closingCapital,capitalFloor).
            Role matches metric except temporal aliases. Expenditures are positive. Changes and adjustments are signed.
            """;
    private static final Set<String> FLOWS = Set.of("revenue","netIncome","parentNetIncome","operatingCash","capex",
            "netCashChange","operatingProfit","operatingInterest","cashTax","dividends","nopat","researchExpense");

    private Accounting() {}

    static boolean evaluate(String method,Calculations c) {
        switch (method) {
            case "quarter" -> quarter(c);
            case "ttm" -> trailing(c);
            case "yoy" -> yearOverYear(c);
            case "statements" -> statements(c);
            case "ownerEarnings","prepayment","fcff","fcfe","cfoToFcff","issuerFcf" -> cashFlow(c,method);
            case "roic","incrementalRoic" -> capitalReturn(c,method.equals("incrementalRoic"));
            default -> { return false; }
        }
        return true;
    }

    private static void check(boolean test,String reason) {
        if (!test) throw new IllegalArgumentException(reason);
    }

    private static void require(Calculations c,String... roles) {
        check(c.roles().equals(Set.of(roles)),"missing_or_unexpected_role");
    }

    private static void comparable(Operand.Quantity a,Operand.Quantity b) {
        check(a.unit().equals(b.unit()) && Objects.equals(a.currency(),b.currency()),"incompatible_units");
        check(a.subject().equals(b.subject()) && a.scope().equals(b.scope())
                && a.comparabilityId().equals(b.comparabilityId())
                && !Set.of("unknown","N/A").contains(a.comparabilityId()),"incomparable_basis");
    }

    private static long days(Operand.Period p) { return ChronoUnit.DAYS.between(p.start(),p.end())+1; }

    private static void sameMetric(Operand.Quantity a,Operand.Quantity b) {
        comparable(a,b);
        check(a.metric().equals(b.metric()),"different_metric");
    }

    private static boolean cumulative(Operand.Period p) {
        return Set.of("ytd","annual").contains(p.basis()) && Math.abs(days(p)-91*p.quarter())<=10;
    }

    private static void quarter(Calculations c) {
        var q=c.quantity("current");
        var p=q.period();
        check(FLOWS.contains(q.metric()) && q.unit().equals("money") && cumulative(p),"not_cumulative_flow");
        var start=p.start();
        var result=q.normalized();
        if (p.quarter()==1) require(c,"current");
        else {
            require(c,"current","previous");
            var prior=c.quantity("previous");
            sameMetric(q,prior);
            var prev=prior.period();
            check(cumulative(prev) && prev.fiscalYear()==p.fiscalYear() && prev.start().equals(p.start())
                    && prev.quarter()+1==p.quarter(),"non_adjacent_cumulative");
            start=prev.end().plusDays(1);
            result=result.subtract(prior.normalized());
        }
        var period=new Operand.Period(start,p.end(),p.fiscalYear(),p.quarter(),"quarter");
        check(Math.abs(days(period)-91)<=10,"non_adjacent_dates");
        c.emitPeriod("singleQuarter",result,q.unit(),q.currency(),period);
    }

    private static void trailing(Calculations c) {
        var first=c.quantity(c.has("annual")?"annual":"q1");
        check(FLOWS.contains(first.metric()) && first.unit().equals("money"),"not_additive");
        var p=first.period();
        var start=p.start();
        var value=first.normalized();
        if (c.has("annual")) {
            require(c,"annual","current","previous");
            var prior=c.quantity("previous");
            var current=c.quantity("current");
            sameMetric(first,prior);
            sameMetric(first,current);
            var prev=prior.period();
            var now=current.period();
            check(p.basis().equals("annual") && cumulative(p) && cumulative(prev) && cumulative(now)
                    && prev.fiscalYear()==p.fiscalYear() && prev.start().equals(p.start())
                    && prev.quarter()==now.quarter() && now.fiscalYear()==p.fiscalYear()+1
                    && p.end().plusDays(1).equals(now.start()),"non_contiguous_ttm");
            value=value.subtract(prior.normalized()).add(current.normalized());
            start=prev.end().plusDays(1);
            p=now;
        } else {
            require(c,"q1","q2","q3","q4");
            check(p.basis().equals("quarter") && Math.abs(days(p)-91)<=10,"not_quarter");
            for(int i=2;i<=4;i++) {
                var q=c.quantity("q"+i);
                sameMetric(first,q);
                var next=q.period();
                check(next.basis().equals("quarter") && Math.abs(days(next)-91)<=10
                        && next.quarter()==p.quarter()%4+1 && next.fiscalYear()==p.fiscalYear()+p.quarter()/4
                        && next.start().equals(p.end().plusDays(1)),"non_contiguous_ttm");
                value=value.add(q.normalized());
                p=next;
            }
        }
        var period=new Operand.Period(start,p.end(),p.fiscalYear(),p.quarter(),"ttm");
        check(Math.abs(days(period)-365)<=8,"non_contiguous_ttm");
        c.note("actual_days_"+days(period));
        c.emitPeriod("trailing",value,first.unit(),first.currency(),period);
    }

    private static void yearOverYear(Calculations c) {
        require(c,"current","previous");
        var current=c.quantity("current");
        var previous=c.quantity("previous");
        sameMetric(current,previous);
        var now=current.period();
        var old=previous.period();
        check(now.fiscalYear()==old.fiscalYear()+1 && now.basis().equals(old.basis()) && now.quarter()==old.quarter()
                && Math.abs(ChronoUnit.DAYS.between(old.end(),now.end())-365)<=8
                && Math.abs(days(now)-days(old))<=8,"non_comparable_periods");
        var change=current.normalized().subtract(previous.normalized());
        c.emitPeriod("change",change,current.unit(),current.currency(),now);
        if (Math.abs(days(now)-days(old))>=6) c.note("different_week_counts");
        if (previous.normalized().signum()<=0) c.gap("growth","non_positive_base");
        else {
            c.emitPeriod("growth",change.divide(previous.normalized(),DECIMAL128),"ratio",null,now);
            if (current.normalized().signum()<0 && Set.of("netIncome","operatingProfit","parentNetIncome").contains(current.metric()))
                c.note("turned_to_loss");
        }
    }

    private static void money(Calculations c,String... roles) {
        var first=c.quantity(roles[0]);
        for (var role:roles) {
            var q=c.quantity(role);
            comparable(first,q);
            check(q.unit().equals("money") && q.metric().equals(role),"wrong_accounting_metric");
            check(first.period().equals(q.period()),"different_period");
        }
    }

    private static void statements(Calculations c) {
        check(Set.of("revenue","netIncome","operatingCash","assets","liabilities","equity","openingCash","netCashChange",
                "closingCash","capex").containsAll(c.roles()),"unsupported_statement_item");
        for (var item:List.of(
                List.of("cashConversion","operatingCash","netIncome"),
                List.of("netMargin","netIncome","revenue"),
                List.of("simpleCashGap","operatingCash","capex"),
                List.of("balanceResidual","assets","liabilities","equity"),
                List.of("cashResidual","closingCash","openingCash","netCashChange"))) {
            var output=item.getFirst();
            var roles=item.subList(1,item.size()).toArray(String[]::new);
            if (!c.roles().containsAll(item.subList(1,item.size()))) {
                c.gap(output,"missing_input",roles);
                continue;
            }
            try {
                if (output.equals("cashResidual")) cashDates(c);
                else {
                    money(c,roles);
                    if (item.contains("netIncome"))
                        check(c.quantity("netIncome").scope().equals("consolidated"),"require_consolidated_income");
                    boolean instant=c.quantity(roles[0]).period().basis().equals("instant");
                    check(output.equals("balanceResidual")==instant,"wrong_period_basis");
                }
                var a=c.value(roles[0]);
                var b=c.value(roles[1]);
                var currency=c.quantity(roles[0]).currency();
                if (output.equals("cashConversion") || output.equals("netMargin")) {
                    if (output.equals("cashConversion")) c.emit("incomeMinusCash",b.subtract(a),"money",currency,roles);
                    if (b.signum()>0) c.emit(output,a.divide(b,DECIMAL128),"ratio",null,roles);
                    else c.gap(output,"non_positive_denominator",roles);
                } else {
                    if (output.equals("simpleCashGap")) check(b.signum()>=0,"negative_spending");
                    c.emitPeriod(output,roles.length==2?a.subtract(b):a.subtract(b).subtract(c.value(roles[2])),"money",currency,
                            c.quantity(output.equals("cashResidual")?"netCashChange":roles[0]).period(),roles);
                }
            } catch (IllegalArgumentException invalid) { c.gap(output,invalid.getMessage(),roles); }
        }
        c.note("cash_difference_does_not_establish_cause");
    }

    private static void cashDates(Calculations c) {
        var flow=c.quantity("netCashChange");
        var p=flow.period();
        check(flow.unit().equals("money") && flow.metric().equals("netCashChange") && !p.basis().equals("instant"),"not_flow");
        for(var role:List.of("openingCash","closingCash")) {
            var stock=c.quantity(role);
            comparable(flow,stock);
            check(stock.metric().equals(role) && stock.period().basis().equals("instant") && stock.period().end()
                    .equals(role.equals("openingCash")?p.start().minusDays(1):p.end()),"wrong_cash_dates");
        }
    }

    private static void cashFlow(Calculations c,String method) {
        String[] roles=switch (method) {
            case "ownerEarnings" -> c.has("operatingCash") ? new String[]{"operatingCash","maintenance"}
                    : new String[]{"normalizedIncome","nonCash","maintenance","workingCapitalChange"};
            case "prepayment" -> new String[]{"prepaid","settlement","reclassified"};
            case "fcff" -> new String[]{"nopat","nonCash","capex","workingCapitalChange"};
            case "fcfe" -> new String[]{"netIncome","nonCash","capex","workingCapitalChange","netBorrowing"};
            case "cfoToFcff" -> new String[]{"operatingCash","capex","taxShield","otherAdjustments",
                    c.has("operatingInterest")?"operatingInterest":"financingInterest"};
            default -> c.has("issuerAdjustedFcf") ? new String[]{"operatingCash","capex","content","lease","issuerAdjustedFcf"}
                    : new String[]{"operatingCash","capex","content","lease"};
        };
        require(c,roles);
        if (method.equals("prepayment")) {
            // Reclassification changes the carrying category, never the cash paid.
            var first=c.quantity("prepaid");
            for (var role:roles) {
                var q=c.quantity(role);
                comparable(first,q);
                check(q.unit().equals("money") && q.metric().equals(role) && q.normalized().signum()>=0
                        && !q.period().end().isBefore(first.period().end()),"invalid_payment");
            }
            check(c.value("reclassified").compareTo(first.normalized())<=0,"unexplained_reclassification");
            c.emitPeriod("cashPaid",first.normalized().add(c.value("settlement")),"money",first.currency(),
                    c.quantity("settlement").period(),"prepaid","settlement");
            c.note("reclassification_is_non_cash");
            return;
        }
        money(c,roles);
        check(!c.quantity(roles[0]).period().basis().equals("instant"),"not_flow");
        for (var role:List.of("maintenance","capex","content","lease","operatingInterest","financingInterest","taxShield"))
            if (c.has(role)) check(c.value(role).signum()>=0,"negative_spending");
        var value=c.value(roles[0]);
        var currency=c.quantity(roles[0]).currency();
        switch (method) {
            case "issuerFcf" -> {
                value=value.subtract(c.value("capex")).subtract(c.value("content")).subtract(c.value("lease"));
                c.emit("reportedFcf",value,"money",currency,"operatingCash","capex","content","lease");
                if (c.has("issuerAdjustedFcf")) c.emit("impliedAdjustment",c.value("issuerAdjustedFcf").subtract(value),
                        "money",currency,"issuerAdjustedFcf","reportedFcf");
                c.note("issuer_adjustment_is_not_normalized_fcff");
                return;
            }
            case "cfoToFcff" -> {
                var interest=c.value(roles[4]);
                check(c.value("taxShield").compareTo(interest)<=0,"excess_tax_shield");
                if (c.has("operatingInterest")) value=value.add(interest);
                value=value.subtract(c.value("taxShield")).subtract(c.value("capex")).add(c.value("otherAdjustments"));
                c.note("verify_leases_nonoperating_items_and_interest_classification");
            }
            default -> {
                if (c.has("nonCash")) value=value.add(c.value("nonCash")).subtract(c.value("workingCapitalChange"));
                if (c.has("netBorrowing")) value=value.add(c.value("netBorrowing"));
                value=value.subtract(c.value(c.has("maintenance")?"maintenance":"capex"));
                if (method.equals("ownerEarnings")) c.note("maintenance_estimate_excludes_growth");
            }
        }
        c.emit(method.equals("cfoToFcff")?"fcff":method,value,"money",currency);
    }

    private static void capitalReturn(Calculations c,boolean incremental) {
        var roles=incremental ? new String[]{"nopat","priorNopat","openingCapital","closingCapital","capitalFloor"}
                : new String[]{"nopat","openingCapital","closingCapital","capitalFloor"};
        require(c,roles);
        var q=c.quantity("nopat");
        for (var role:roles) {
            var x=c.quantity(role);
            comparable(q,x);
            check(x.unit().equals("money") && (x.metric().equals(role)
                    || role.equals("priorNopat") && x.metric().equals("nopat")),"wrong_capital_measure");
        }
        var from=c.quantity("openingCapital").period();
        var to=c.quantity("closingCapital").period();
        var prior=incremental?c.quantity("priorNopat").period():null;
        check(from.basis().equals("instant") && to.basis().equals("instant") && from.end().isBefore(to.end())
                && to.end().equals(q.period().end()) && (incremental
                ? prior.end().equals(from.end()) && prior.basis().equals(q.period().basis())
                    && Math.abs(days(prior)-days(q.period()))<=8
                : from.end().plusDays(1).equals(q.period().start())),"capital_period_mismatch");
        var start=c.value("openingCapital");
        var end=c.value("closingCapital");
        var profit=incremental?c.value("nopat").subtract(c.value("priorNopat")):c.value("nopat");
        var denominator=incremental?end.subtract(start):end.add(start).divide(BigDecimal.TWO);
        c.emit("profitBasis",profit,"money",q.currency(),incremental?new String[]{"nopat","priorNopat"}:new String[]{"nopat"});
        c.emit("capitalBasis",denominator,"money",q.currency(),"openingCapital","closingCapital");
        var floor=c.value("capitalFloor");
        if (floor.signum()<0 || denominator.compareTo(floor)<=0) c.gap("return","non_positive_or_immaterial_capital");
        else c.emit("return",profit.divide(denominator,DECIMAL128),"ratio",null,"profitBasis","capitalBasis","capitalFloor");
        c.note("review_acquisitions_and_scope_changes");
    }
}
