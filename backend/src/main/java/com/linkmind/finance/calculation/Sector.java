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
            bankEquity: openingBook,costOfEquity,forecast netIncomeN,cleanSurplusAdjustmentN,dividendN,newCapitalN,
            buybacksN and closing instant minimumBookN (N=1..), optional terminalResidual at last close.
            growthFunding: cash,monthlyBurn,monthsToBreakEven(number),funding,issuePrice,dilutedShares,
            successEquity,failureEquity (post-financing PVs), optional failureProbability.
            midCycle (one full year): capacity(number),utilization,unitPrice,unitCost,fixedCosts,taxRate,nonCash,
            capex,workingCapitalChange. sumOfParts: standalone segmentValueN,ownershipN by distinct subject,
            holdingClaims,crossHoldings,intercompany. fundNav: fundAssets,fundLiabilities,fundUnits(shares),
            optional openingNav+distributionPerUnit+benchmarkReturn. reitCash (one full year): grossRent,occupancy,
            operatingCosts,interest,cashTaxes,maintenance,principal,distribution.
            """;

    static void bank(Valuation v) {
        var c=v.c();
        var currency=v.base().currency();
        var opening=positive(v.money("openingBook"));
        var cost=positive(v.ratio("costOfEquity"));
        var book=opening;
        var value=opening;
        var previous=v.base().period();
        var roles=new LinkedHashSet<>(List.of("openingBook","costOfEquity"));
        var start="openingBook";
        boolean feasible=true;
        int year=1;
        for (;year<=20 && c.has("netIncome"+year);year++) {
            var period=v.year("netIncome"+year,previous);
            for (var name:List.of("netIncome","cleanSurplusAdjustment","dividend","newCapital","buybacks")) {
                var key=name+year;
                roles.add(key);
                require(c.quantity(key).period().equals(period),"bank_period_mismatch");
                var amount=v.read(key,name,"money");
                if (!name.equals("netIncome") && !name.equals("cleanSurplusAdjustment")) nonnegative(amount);
            }
            var minimum="minimumBook"+year;
            roles.add(minimum);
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
        require(year>1,"missing_bank_forecast");
        v.only(roles,"terminalResidual");
        c.note("最大股利按维持期末监管资本且不依赖新融资计算。拨备或资本要求上升会压缩可分配额。");
        if (!feasible) {
            c.gap("equityValue","unsustainable_payout_or_capital_shortfall");
        } else if (!c.has("terminalResidual")) {
            c.gap("equityValue","missing_continuing_residual_value");
        } else {
            var end=c.quantity("terminalResidual").period();
            require(end.basis().equals("instant") && end.end().equals(previous.end()),"terminal_date_mismatch");
            var terminal=v.read("terminalResidual","terminalResidual","money");
            value=value.add(terminal.divide(ONE.add(cost).pow(year-1,DECIMAL128),DECIMAL128));
            c.emitPeriod("equityValue",value,"money",currency,v.base().period());
        }
    }

    static void funding(Valuation v) {
        v.only("cash","monthlyBurn","monthsToBreakEven","funding","issuePrice","dilutedShares",
                "successEquity","failureEquity","failureProbability");
        var c=v.c();
        var currency=v.base().currency();
        var cash=nonnegative(v.money("cash"));
        var burn=positive(v.money("monthlyBurn"));
        var need=burn.multiply(nonnegative(v.number("monthsToBreakEven"))).subtract(cash).max(ZERO);
        c.emit("runwayMonths",cash.divide(burn,DECIMAL128),"number",null,"cash","monthlyBurn");
        c.emit("fundingNeed",need,"money",currency,"cash","monthlyBurn","monthsToBreakEven");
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
        v.only("capacity","utilization","unitPrice","unitCost","fixedCosts","taxRate","nonCash","capex","workingCapitalChange");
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
        c.note("按中周期销量和价差估算，亏损不预认抵税收益。若价格战或闲置产能持续，常态利用率可能过高。");
    }

    static void parts(Valuation v) {
        var c=v.c();
        var currency=v.base().currency();
        var claims=nonnegative(v.money("holdingClaims"));
        var total=ZERO;
        var subjects=new HashSet<String>();
        subjects.add(v.base().subject());
        var roles=new LinkedHashSet<String>();
        for (int i=1;c.has("segmentValue"+i);i++) {
            var id="segmentValue"+i;
            var weight="ownership"+i;
            roles.add(id);
            roles.add(weight);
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
        require(!roles.isEmpty(),"missing_segments");
        v.only(roles,"holdingClaims","crossHoldings","intercompany");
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
