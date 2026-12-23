package com.linkmind.finance.calculation;

import java.math.BigDecimal;
import java.util.*;

import static com.linkmind.finance.calculation.Valuation.*;
import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

/** The caller selects the economic model. No industry or ticker based routing. */
final class Sector {
    private Sector() {}

    static final String METHODS="""
            transition: priorRevenue (metric revenue, last full year),openingCapital,capitalFloor (at year end), annual forecast
            revenueN,operatingMarginN,cashTaxRateN,reinvestmentN (net). N starts at 1.
            bankEquity: openingBook,costOfEquity,forecast netIncomeN,cleanSurplusAdjustmentN,dividendN,newCapitalN,
            buybacksN and closing instant minimumBookN (N=1..), optional terminalResidual at last close.
            growthFunding: cash,monthlyBurn,monthsToBreakEven(number),funding,issuePrice,dilutedShares,
            successEquity,failureEquity (post-financing PVs), optional failureProbability and monthlyFixedCosts+unitContribution(price).
            midCycle (one full year): capacity(number),utilization,unitPrice,unitCost,fixedCosts,taxRate,nonCash,
            capex,workingCapitalChange, optional replacementCost at close. sumOfParts: standalone segmentValueN,ownershipN by subject,
            holdingClaims,crossHoldings,intercompany. fundNav: fundAssets,fundLiabilities,fundUnits(shares),
            optional openingNav+distributionPerUnit+benchmarkReturn. reitCash (one full year): grossRent,occupancy,
            operatingCosts,interest,cashTaxes,maintenance,principal,distribution.
            """;

    // Validate the whole sequence before emitting anything. An extra input cannot shadow an intermediate node.
    private static int groups(Valuation v,int limit,List<String> fields,String... fixed) {
        var roles=new HashSet<String>();
        int n=0;
        while (n<limit && v.c().has(fields.getFirst()+(n+1))) {
            n++;
            for (var field:fields) roles.add(field+n);
        }
        require(n>0 && v.c().roles().containsAll(roles),"incomplete_series");
        v.only(roles,fixed);
        return n;
    }

    /** Track capital consumed by growth through the forecast, without assuming a free terminal reinvestment. */
    static void transition(Valuation v) {
        var c=v.c();
        var previous=c.quantity("priorRevenue").period();
        var currency=v.base().currency();
        var revenue=positive(v.read("priorRevenue","revenue","money"));
        var capital=v.money("openingCapital");
        var floor=nonnegative(v.money("capitalFloor"));
        long days=java.time.temporal.ChronoUnit.DAYS.between(previous.start(),previous.end())+1;
        require(days>=364 && days<=371 && Set.of("annual","ttm").contains(previous.basis())
                && previous.end().equals(v.base().period().end()),
                "wrong_opening_year");
        int years=groups(v,20,List.of("revenue","operatingMargin","cashTaxRate","reinvestment"),
                "priorRevenue","openingCapital","capitalFloor");
        for (int i=1;i<=years;i++) {
            var p=v.year("revenue"+i,previous);
            String sales="revenue"+i, margin="operatingMargin"+i, tax="cashTaxRate"+i, investment="reinvestment"+i;
            for (var role:List.of(sales,margin,tax,investment))
                require(c.quantity(role).period().equals(p),"transition_period_mismatch");
            var current=positive(v.read(sales,"revenue","money"));
            var ebit=current.multiply(v.read(margin,"operatingMargin","ratio"));
            var rate=nonnegative(v.read(tax,"cashTaxRate","ratio"));
            require(rate.compareTo(ONE)<=0,"fraction_out_of_bounds");
            var nopat=ebit.subtract(ebit.max(ZERO).multiply(rate));
            var net=v.read(investment,"reinvestment","money");
            var closing=capital.add(net);
            var opening=i==1?"openingCapital":"closingCapital"+(i-1);
            var end=new Operand.Period(p.end(),p.end(),p.fiscalYear(),4,"instant");
            c.emitPeriod("salesGrowth"+i,current.divide(revenue,DECIMAL128).subtract(ONE),"ratio",null,p,
                    sales,i==1?"priorRevenue":"revenue"+(i-1));
            c.emitPeriod("nopat"+i,nopat,"money",currency,p,sales,margin,tax);
            c.emitPeriod("nopatMargin"+i,nopat.divide(current,DECIMAL128),"ratio",null,p,"nopat"+i,sales);
            c.emitPeriod("closingCapital"+i,closing,"money",currency,end,opening,investment);
            var average=capital.add(closing).divide(TWO);
            if (average.compareTo(floor)>0)
                c.emitPeriod("roic"+i,nopat.divide(average,DECIMAL128),"ratio",null,p,
                        "nopat"+i,opening,"closingCapital"+i,"capitalFloor");
            else c.gap("roic"+i,"non_positive_or_immaterial_capital",opening,"closingCapital"+i,"capitalFloor");
            if (nopat.signum()>0)
                c.emitPeriod("netReinvestmentRate"+i,net.divide(nopat,DECIMAL128),"ratio",null,p,investment,"nopat"+i);
            else c.gap("netReinvestmentRate"+i,"non_positive_denominator","nopat"+i);
            c.emitPeriod("fcff"+i,nopat.subtract(net),"money",currency,p,"nopat"+i,investment);
            capital=closing;
            revenue=current;
            previous=p;
        }
        c.note("净再投资包含扣除非现金项后的资本开支和营运资金增量。亏损不预认抵税收益，逐年核对利润率和资本回报。");
    }

    static void bank(Valuation v) {
        var c=v.c();
        var currency=v.base().currency();
        var opening=positive(v.money("openingBook"));
        var cost=positive(v.ratio("costOfEquity"));
        var book=opening;
        var value=opening;
        var previous=v.base().period();
        int years=groups(v,20,List.of("netIncome","cleanSurplusAdjustment","dividend","newCapital","buybacks","minimumBook"),
                "openingBook","costOfEquity","terminalResidual");
        var start="openingBook";
        boolean feasible=true;
        for (int year=1;year<=years;year++) {
            var period=v.year("netIncome"+year,previous);
            for (var name:List.of("netIncome","cleanSurplusAdjustment","dividend","newCapital","buybacks")) {
                var key=name+year;
                require(c.quantity(key).period().equals(period),"bank_period_mismatch");
                var amount=v.read(key,name,"money");
                if (!name.equals("netIncome") && !name.equals("cleanSurplusAdjustment")) nonnegative(amount);
            }
            var minimum="minimumBook"+year;
            var end=c.quantity(minimum).period();
            require(end.basis().equals("instant") && end.end().equals(period.end()),"capital_constraint_date");
            var required=nonnegative(v.read(minimum,"minimumBook","money"));
            var income=c.value("netIncome"+year).add(c.value("cleanSurplusAdjustment"+year));
            var ri=income.subtract(cost.multiply(book));
            var available=book.add(income).subtract(c.value("buybacks"+year));
            var organic=available.subtract(required).max(ZERO);
            var dividend=c.value("dividend"+year);
            var closing=available.add(c.value("newCapital"+year)).subtract(dividend);
            var room=closing.subtract(required);
            c.emitPeriod("comprehensiveIncome"+year,income,"money",currency,period,
                    "netIncome"+year,"cleanSurplusAdjustment"+year);
            c.emitPeriod("residualIncome"+year,ri,"money",currency,period,
                    "comprehensiveIncome"+year,"costOfEquity",start);
            if (book.signum()>0)
                c.emitPeriod("adjustedRoe"+year,income.divide(book,DECIMAL128),"ratio",null,period,
                        "comprehensiveIncome"+year,start);
            else c.gap("adjustedRoe"+year,"non_positive_denominator",start);
            c.emitPeriod("maxDividend"+year,organic,"money",currency,period,
                    start,"comprehensiveIncome"+year,"buybacks"+year,minimum);
            c.emitPeriod("closingBook"+year,closing,"money",currency,end,start,"comprehensiveIncome"+year,
                    "newCapital"+year,"dividend"+year,"buybacks"+year);
            c.emitPeriod("capitalHeadroom"+year,room,"money",currency,end,"closingBook"+year,minimum);
            if (room.signum()<0 || dividend.compareTo(organic)>0 || closing.signum()<=0) feasible=false;
            value=value.add(ri.divide(ONE.add(cost).pow(year,DECIMAL128),DECIMAL128),DECIMAL128);
            book=closing;
            start="closingBook"+year;
            previous=period;
        }
        c.note("最大股利按维持期末监管资本且不依赖新融资计算。拨备或资本要求上升会压缩可分配额。");
        if (!feasible) {
            c.gap("equityValue","unsustainable_payout_or_capital_shortfall");
        } else if (!c.has("terminalResidual")) {
            c.gap("equityValue","missing_continuing_residual_value");
        } else {
            var end=c.quantity("terminalResidual").period();
            require(end.basis().equals("instant") && end.end().equals(previous.end()),"terminal_date_mismatch");
            var terminal=v.read("terminalResidual","terminalResidual","money");
            value=value.add(terminal.divide(ONE.add(cost).pow(years,DECIMAL128),DECIMAL128));
            c.emitPeriod("equityValue",value,"money",currency,v.base().period());
            c.emit("impliedPriceToBook",value.divide(opening,DECIMAL128),"number",null,"equityValue","openingBook");
        }
    }

    static void funding(Valuation v) {
        v.only("cash","monthlyBurn","monthsToBreakEven","funding","issuePrice","dilutedShares",
                "successEquity","failureEquity","failureProbability","monthlyFixedCosts","unitContribution");
        var c=v.c();
        var currency=v.base().currency();
        var cash=nonnegative(v.money("cash"));
        var burn=positive(v.money("monthlyBurn"));
        var need=burn.multiply(nonnegative(v.number("monthsToBreakEven"))).subtract(cash).max(ZERO);
        c.emit("runwayMonths",cash.divide(burn,DECIMAL128),"number",null,"cash","monthlyBurn");
        c.emit("fundingNeed",need,"money",currency,"cash","monthlyBurn","monthsToBreakEven");
        if (c.has("unitContribution") || c.has("monthlyFixedCosts")) {
            var margin=v.at("unitContribution","price");
            var fixed=nonnegative(v.money("monthlyFixedCosts"));
            if (margin.signum()>0)
                c.emit("breakEvenVolume",fixed.divide(margin,DECIMAL128),"number",null,"monthlyFixedCosts","unitContribution");
            else c.gap("breakEvenVolume","non_positive_unit_contribution","unitContribution");
        }
        var funding=nonnegative(v.money("funding"));
        var issue=funding.divide(positive(v.at("issuePrice","price")),DECIMAL128);
        var total=positive(v.at("dilutedShares","shares")).add(issue);
        c.emit("newShares",issue,"shares",null,"funding","issuePrice");
        c.emit("postFundingShares",total,"shares",null,"dilutedShares","newShares");
        c.emit("dilution",issue.divide(total,DECIMAL128),"ratio",null,"newShares","postFundingShares");
        c.note("假设每月现金消耗固定且新股同权。延迟盈亏平衡、融资降价或优先清偿会降低普通股残值。");
        var failure=nonnegative(v.money("failureEquity")).divide(total,DECIMAL128);
        c.emit("failurePerShare",failure,"price",currency,"failureEquity","postFundingShares");
        if (funding.compareTo(need)<0) {
            c.gap("successPerShare","insufficient_runway","funding","fundingNeed");
            c.gap("expectedPerShare","insufficient_runway","successPerShare");
            return;
        }
        var success=nonnegative(v.money("successEquity")).divide(total,DECIMAL128);
        c.emit("successPerShare",success,"price",currency,"successEquity","postFundingShares","fundingNeed");
        if (!c.has("failureProbability")) c.gap("expectedPerShare","missing_failure_probability");
        else {
            var p=v.fraction("failureProbability");
            c.emit("expectedPerShare",success.multiply(ONE.subtract(p)).add(failure.multiply(p)),
                    "price",currency,"successPerShare","failurePerShare","failureProbability");
        }
    }

    static void cycle(Valuation v) {
        var c=v.c();
        v.only("capacity","utilization","unitPrice","unitCost","fixedCosts","taxRate","nonCash","capex",
                "workingCapitalChange","replacementCost");
        var currency=v.base().currency();
        var volume=nonnegative(annual(v,"capacity","number")).multiply(annualRate(v,"utilization"));
        var spread=nonnegative(annual(v,"unitPrice","price")).subtract(nonnegative(annual(v,"unitCost","price")));
        var profit=volume.multiply(spread).subtract(nonnegative(annual(v,"fixedCosts","money")));
        var taxes=profit.max(ZERO).multiply(annualRate(v,"taxRate"));
        var fcff=profit.subtract(taxes).add(annual(v,"nonCash","money"))
                .subtract(nonnegative(annual(v,"capex","money"))).subtract(annual(v,"workingCapitalChange","money"));
        c.emit("normalizedVolume",volume,"number",null,"capacity","utilization");
        c.emit("midCycleOperatingProfit",profit,"money",currency,"normalizedVolume","unitPrice","unitCost","fixedCosts");
        c.emit("midCycleFcff",fcff,"money",currency,"midCycleOperatingProfit","taxRate","nonCash","capex","workingCapitalChange");
        if (c.has("replacementCost")) {
            var p=c.quantity("replacementCost").period();
            require(p.basis().equals("instant") && p.end().equals(v.base().period().end()),"replacement_cost_date");
            var cost=positive(v.read("replacementCost","replacementCost","money"));
            c.emit("replacementReturn",profit.subtract(taxes).divide(cost,DECIMAL128),"ratio",null,
                    "midCycleOperatingProfit","taxRate","replacementCost");
        }
        c.note("按中周期销量和价差估算，亏损不预认抵税收益。若价格战或闲置产能持续，常态利用率可能过高。");
    }

    static void parts(Valuation v) {
        var c=v.c();
        var currency=v.base().currency();
        var claims=nonnegative(v.money("holdingClaims"));
        var total=ZERO;
        var subjects=new HashSet<String>();
        subjects.add(v.base().subject());
        int segments=groups(v,64,List.of("segmentValue","ownership"),"holdingClaims","crossHoldings","intercompany");
        for (int i=1;i<=segments;i++) {
            var id="segmentValue"+i;
            var weight="ownership"+i;
            var segment=new Valuation(c,id);
            var q=segment.base();
            require(q.scope().equals("standalone") && subjects.add(q.subject()) && q.period().equals(v.base().period())
                    && currency.equals(q.currency()),"duplicate_consolidated_or_incompatible_segment");
            var share=segment.read(weight,"ownership","ratio");
            require(c.quantity(weight).period().equals(q.period()) && share.signum()>=0 && share.compareTo(ONE)<=0,
                    "invalid_ownership");
            var contribution=share.multiply(segment.read(id,"segmentValue","money"));
            total=total.add(contribution);
            c.emit("attributableValue"+i,contribution,"money",currency,id,weight);
        }
        var nav=total.subtract(claims).subtract(nonnegative(v.money("crossHoldings")))
                .subtract(nonnegative(v.money("intercompany")));
        c.emit("equityValue",nav,"money",currency);
        c.note("按独立分部股权价值乘有效权益比例，抵销交叉持股和内部往来。流通或上划限制会降低可实现价值。");
    }

    static void fund(Valuation v) {
        v.only("fundAssets","fundLiabilities","fundUnits","openingNav","distributionPerUnit","benchmarkReturn");
        var c=v.c();
        var currency=v.base().currency();
        var assets=nonnegative(v.money("fundAssets")).subtract(nonnegative(v.money("fundLiabilities")));
        var nav=assets.divide(positive(v.at("fundUnits","shares")),DECIMAL128);
        c.emit("netAssets",assets,"money",currency,"fundAssets","fundLiabilities");
        c.emit("navPerUnit",nav,"price",currency,"netAssets","fundUnits");
        c.note("基金净值和二级市场成交额口径不同。跟踪偏差按期内分配不再投资的持有收益计算，需核对基准与费用。");
        if (!c.has("benchmarkReturn") && !c.has("openingNav") && !c.has("distributionPerUnit")) return;
        var period=c.quantity("benchmarkReturn").period();
        var start=c.quantity("openingNav").period();
        require(!period.basis().equals("instant") && start.basis().equals("instant")
                && period.equals(c.quantity("distributionPerUnit").period())
                && period.end().equals(v.base().period().end()) && java.time.temporal.ChronoUnit.DAYS.between(start.end(),period.start())==1,
                "tracking_period_mismatch");
        var opening=positive(v.read("openingNav","openingNav","price"));
        var distribution=nonnegative(v.read("distributionPerUnit","distributionPerUnit","price"));
        var actual=nav.add(distribution).divide(opening,DECIMAL128).subtract(ONE);
        c.emitPeriod("trackingDifference",actual.subtract(v.read("benchmarkReturn","benchmarkReturn","ratio")),
                "ratio",null,period,"navPerUnit","openingNav","distributionPerUnit","benchmarkReturn");
    }

    static void reit(Valuation v) {
        var c=v.c();
        var currency=v.base().currency();
        v.only("grossRent","occupancy","operatingCosts","interest","cashTaxes","maintenance","principal","distribution");
        var rental=nonnegative(annual(v,"grossRent","money")).multiply(annualRate(v,"occupancy"));
        var noi=rental.subtract(nonnegative(annual(v,"operatingCosts","money")));
        var available=noi;
        for (var key:List.of("interest","cashTaxes","maintenance","principal"))
            available=available.subtract(nonnegative(annual(v,key,"money")));
        c.emit("netOperatingIncome",noi,"money",currency,"grossRent","occupancy","operatingCosts");
        c.emit("distributableCash",available,"money",currency,"netOperatingIncome","interest","cashTaxes","maintenance","principal");
        var distribution=nonnegative(annual(v,"distribution","money"));
        if (distribution.signum()>0)
            c.emit("distributionCoverage",available.divide(distribution,DECIMAL128),"ratio",null,"distributableCash","distribution");
        else c.gap("distributionCoverage","zero_distribution","distribution");
        c.note("以可收租金扣除现金支出、维护和偿债估算分配能力。空置或再融资成本上升会压低覆盖率。");
    }

    private static BigDecimal annual(Valuation v,String role,String unit) {
        var p=v.c().quantity(role).period();
        long days=java.time.temporal.ChronoUnit.DAYS.between(p.start(),p.end())+1;
        require(p.equals(v.base().period()) && Set.of("annual","forecast","ttm").contains(p.basis())
                && days>=364 && days<=371,"require_comparable_full_year");
        return v.read(role,role,unit);
    }

    private static BigDecimal annualRate(Valuation v,String role) {
        var rate=nonnegative(annual(v,role,"ratio"));
        require(rate.compareTo(ONE)<=0,"fraction_out_of_bounds");
        return rate;
    }
}
