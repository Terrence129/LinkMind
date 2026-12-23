package com.linkmind.finance.calculation;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static com.linkmind.finance.calculation.Valuation.*;
import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

final class ShareBridge {
    private ShareBridge() {}

    static final String METHODS="""
            equityBridge (also optional in dcf) uses enterpriseValue,excessCash,nonOperatingInvestments,
            interestBearingDebt,preferred,minority,otherClaims,dilutedShares. Explicit zeros. For positive investments
            require investmentIncluded=0, for minority require minorityIncluded=1 (business included in EV).
            shareCount: issuedShares,treasuryShares,equivalentClassShares,vestedDilution,conversionShares.
            For conversion require convertibleInDebt=0,conversionCashAdjusted=1. Optional replacementBuyback PV
            or futureGrantShares requires sbcExpensed=0. Flags use number. adr: sharePrice,sharesPerAdr1..N
            (number effective from instant), optional fx (ratio metric fx.SRC.DST), depositaryFee in destination.
            marginOfSafety: perShare,marketPrice (verified quote).
            """;
    static final Set<String> BRIDGE=Set.of("excessCash","nonOperatingInvestments","interestBearingDebt",
            "preferred","minority","otherClaims","dilutedShares","investmentIncluded","minorityIncluded",
            "replacementBuyback","sbcExpensed","convertibleInDebt","conversionShares","conversionCashAdjusted");

    static void equity(Valuation v) {
        v.only(BRIDGE,"enterpriseValue");
        fromDiscount(v,v.money("enterpriseValue"),v.base().currency(),true);
    }

    static void fromDiscount(Valuation v,BigDecimal value,String currency,boolean firm) {
        var c=v.c();
        if (firm) {
            var deps=new LinkedHashSet<String>();
            deps.add("enterpriseValue");
            for (var role:c.roles()) if (BRIDGE.contains(role) && !role.equals("dilutedShares")) deps.add(role);
            var refs=deps.toArray(String[]::new);
            try {
                value=value.add(adjustment(v,currency));
                c.emit("equityValue",value,"money",currency,refs);
                c.note("桥表仅适用于可上划的税后超额现金和未计价的资产。账面少数权益替代经济价值会改变结论。");
            } catch (IllegalArgumentException invalid) {
                c.gap("equityValue",invalid.getMessage(),refs);
                c.gap("perShare","incomplete_equity_bridge","equityValue","dilutedShares");
                return;
            }
        }
        try {
            var shares=positive(v.at("dilutedShares","shares"));
            c.emit("perShare",value.divide(shares,DECIMAL128),"price",currency,"equityValue","dilutedShares");
        } catch (IllegalArgumentException invalid) {
            c.gap("perShare","require_diluted_shares_at_valuation_date","equityValue","dilutedShares");
        }
    }

    /** Quote and diluted shares must be current, comparable, verified observations. */
    static BigDecimal target(Valuation v,String currency,boolean firm) {
        var c=v.c();
        require(c.pristine("marketPrice") && c.verified("dilutedShares"),"unverified_comparable_target");
        var price=positive(v.at("marketPrice","price"));
        require(currency.equals(c.quantity("marketPrice").currency()),"target_currency_mismatch");
        var equity=price.multiply(positive(v.at("dilutedShares","shares")));
        var amount=firm?equity.subtract(adjustment(v,currency)):equity;
        var roles=c.roles().stream().filter(k->k.equals("marketPrice") || BRIDGE.contains(k)).toArray(String[]::new);
        c.emit(firm?"targetEnterpriseValue":"targetEquityValue",amount,"money",currency,roles);
        return amount;
    }

    private static BigDecimal adjustment(Valuation v,String currency) {
        var c=v.c();
        for (var role:c.roles()) {
            if (!BRIDGE.contains(role) || role.equals("dilutedShares")) continue;
            var q=c.quantity(role);
            if (q.currency()!=null) require(currency.equals(q.currency()),"bridge_currency_mismatch");
        }
        var investments=nonnegative(v.money("nonOperatingInvestments"));
        var minority=nonnegative(v.money("minority"));
        if (investments.signum()>0)
            require(v.number("investmentIncluded").signum()==0,"investment_already_in_cash_flow");
        if (minority.signum()>0)
            require(v.number("minorityIncluded").compareTo(ONE)==0,"minority_not_in_enterprise_value");
        var debt=nonnegative(v.money("interestBearingDebt"));
        if (c.has("conversionShares") || c.has("convertibleInDebt") || c.has("conversionCashAdjusted")) {
            conversion(v);
            require(v.money("convertibleInDebt").compareTo(debt)<=0,"convertible_exceeds_debt");
        }
        var value=nonnegative(v.money("excessCash")).add(investments).subtract(debt)
                .subtract(nonnegative(v.money("preferred"))).subtract(minority)
                .subtract(nonnegative(v.money("otherClaims")));
        if (c.has("replacementBuyback")) {
            var cost=nonnegative(v.money("replacementBuyback"));
            if (cost.signum()>0) require(v.number("sbcExpensed").signum()==0,"incentives_counted_twice");
            value=value.subtract(cost);
        }
        return value;
    }

    static void count(Valuation v) {
        var c=v.c();
        v.only("issuedShares","treasuryShares","equivalentClassShares","vestedDilution","conversionShares",
                "convertibleInDebt","conversionCashAdjusted","sbcExpensed","futureGrantShares");
        var basic=positive(positive(v.at("issuedShares","shares")).subtract(nonnegative(v.at("treasuryShares","shares"))));
        c.emit("outstandingShares",basic,"shares",null,"issuedShares","treasuryShares");
        var diluted=basic.add(nonnegative(v.at("equivalentClassShares","shares")))
                .add(nonnegative(v.at("vestedDilution","shares"))).add(conversion(v));
        if (c.has("futureGrantShares")) {
            var future=nonnegative(v.at("futureGrantShares","shares"));
            if (future.signum()>0) require(v.number("sbcExpensed").signum()==0,"incentives_counted_twice");
            diluted=diluted.add(future);
        }
        c.emit("dilutedShares",diluted,"shares",null);
        c.note("按期末等价普通股计算。已授予权利按净稀释股数计入，未来激励须与费用口径一致。");
    }

    private static BigDecimal conversion(Valuation v) {
        var shares=nonnegative(v.at("conversionShares","shares"));
        if (shares.signum()>0)
            require(v.money("convertibleInDebt").signum()==0 && v.number("conversionCashAdjusted").compareTo(ONE)==0,
                    "inconsistent_convertible_treatment");
        else if (v.c().has("convertibleInDebt")) nonnegative(v.money("convertibleInDebt"));
        return shares;
    }

    static void adr(Valuation v) {
        var c=v.c();
        var ordinary=v.at("sharePrice","price");
        var currency=v.base().currency();
        var ratios=new TreeMap<LocalDate,String>();
        for (int i=1;c.has("sharesPerAdr"+i);i++) {
            var role="sharesPerAdr"+i;
            var period=c.quantity(role).period();
            require(period.basis().equals("instant") && ratios.put(period.end(),role)==null,"ambiguous_adr_effective_date");
            positive(v.read(role,"sharesPerAdr","number"));
        }
        v.only(Set.copyOf(ratios.values()),"sharePrice","fx","depositaryFee");
        var active=ratios.floorEntry(v.base().period().end());
        require(active!=null,"no_effective_adr_ratio");
        var value=ordinary.multiply(c.value(active.getValue()));
        if (c.has("fx")) {
            var fx=c.quantity("fx");
            var pair=fx.metric().split("\\.",-1);
            require(pair.length==3 && pair[0].equals("fx") && pair[1].equals(currency)
                    && !pair[2].equals(currency) && fx.period().equals(v.base().period()),"invalid_adr_fx_pair_or_date");
            currency=Currency.getInstance(pair[2]).getCurrencyCode();
            value=value.multiply(positive(v.read("fx",fx.metric(),"ratio")));
        }
        c.emit("perAdr",value,"price",currency,c.has("fx")?new String[]{"sharePrice",active.getValue(),"fx"}
                :new String[]{"sharePrice",active.getValue()});
        if (c.has("depositaryFee")) {
            var fee=c.quantity("depositaryFee");
            require(currency.equals(fee.currency()) && fee.period().equals(v.base().period())
                    && fee.subject().equals(v.base().subject()) && fee.unit().equals("price")
                    && fee.metric().equals("depositaryFee"),"wrong_depositary_fee");
            c.emit("afterDepositaryFee",value.subtract(nonnegative(c.value("depositaryFee"))),
                    "price",currency,"perAdr","depositaryFee");
        }
        c.note("每份按估值日有效的存托比率折算。存托费用与投票、分配等权利差异需另核。");
    }

    static void margin(Valuation v) {
        var c=v.c();
        v.only("perShare","marketPrice");
        require(c.pristine("marketPrice"),"require_verified_quote");
        var intrinsic=positive(v.at("perShare","price"));
        var price=nonnegative(v.at("marketPrice","price"));
        c.emit("marginOfSafety",ONE.subtract(price.divide(intrinsic,DECIMAL128)),"ratio",null);
        c.note("分母为每股内在价值，安全边际可为负。需另核证据缺口和尾部风险。");
    }
}
