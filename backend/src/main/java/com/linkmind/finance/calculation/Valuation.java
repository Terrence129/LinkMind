package com.linkmind.finance.calculation;

import java.math.BigDecimal;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static java.math.BigDecimal.*;
import static java.math.MathContext.DECIMAL128;

/** A valuation is tied to one economic subject, unit basis and measurement date. */
record Valuation(Calculations c,Operand.Quantity base) {
    private static final BigDecimal STEP=new BigDecimal("0.01");

    Valuation(Calculations c,String anchor) {
        this(c,c.quantity(anchor));
    }

    static boolean evaluate(String method,Calculations c) {
        switch (method) {
            case "dcf","reverseDcf" -> forecast(c,method.equals("reverseDcf"));
            case "transition" -> Sector.transition(new Valuation(c,"openingCapital"));
            case "wacc" -> new Valuation(c,"marketEquity").wacc();
            case "equityBridge" -> ShareBridge.equity(new Valuation(c,"enterpriseValue"));
            case "shareCount" -> ShareBridge.count(new Valuation(c,"issuedShares"));
            case "adr" -> ShareBridge.adr(new Valuation(c,"sharePrice"));
            case "marginOfSafety" -> ShareBridge.margin(new Valuation(c,"perShare"));
            case "sumOfParts" -> Sector.parts(new Valuation(c,"holdingClaims"));
            case "bankEquity" -> Sector.bank(new Valuation(c,"openingBook"));
            case "growthFunding" -> Sector.funding(new Valuation(c,"cash"));
            case "midCycle" -> Sector.cycle(new Valuation(c,"unitPrice"));
            case "fundNav" -> Sector.fund(new Valuation(c,"fundAssets"));
            case "reitCash" -> Sector.reit(new Valuation(c,"grossRent"));
            default -> { return false; }
        }
        return true;
    }

    static String methods() {
        return """
                Valuation roles use matching metrics (drop year suffix), same subject, scope, currency and comparabilityId
                including nominal/real basis. As-of instant unless forecast. dcf: contiguous full forecast years fcff1..N
                with wacc OR fcfe1..N with costOfEquity, growth, stable=1 (number: sustainable leverage, tax, margin and
                reinvestment converged), optional stableNext (next forecast, metric fcff or fcfe), stableRoic+reinvestmentRate.
                Rates are ratios. reverseDcf: omit one rate, give lower,upper and verified targetEnterpriseValue or
                targetEquityValue, or verified marketPrice+dilutedShares (also supply the full equity bridge for FCFF).
                wacc: marketEquity,marketDebt,riskFree,beta,equityPremium,debtCost,taxShieldRate.
                """+ShareBridge.METHODS+Sector.METHODS;
    }

    private static void forecast(Calculations c,boolean reverse) {
        boolean firm=c.has("fcff1");
        var kind=firm?"fcff":"fcfe";
        var rateRole=firm?"wacc":"costOfEquity";
        require(firm!=c.has("fcfe1") && !c.has(firm?"costOfEquity":"wacc"),"cash_flow_and_rate_mismatch");
        var v=new Valuation(c,c.has(rateRole)?rateRole:"growth");
        BigDecimal rate=c.has(rateRole)?v.ratio(rateRole):null;
        BigDecimal growth=c.has("growth")?v.ratio("growth"):null;
        require(reverse?(rate==null)!=(growth==null):rate!=null && growth!=null,"missing_or_extra_rate");
        boolean stable=c.has("stable") && v.number("stable").compareTo(ONE)==0;
        var roles=new LinkedHashSet<String>();
        if (rate!=null) roles.add(rateRole);
        if (growth!=null) roles.add("growth");
        roles.add("stable");
        var flows=new ArrayList<BigDecimal>();
        var previous=v.base.period();
        var first=c.quantity(kind+"1");
        for (int year=1;year<=20 && c.has(kind+year);year++) {
            var role=kind+year;
            previous=v.year(role,previous);
            var q=c.quantity(role);
            require(Objects.equals(q.currency(),first.currency()) && q.scale()==first.scale(),"forecast_currency_or_scale");
            flows.add(v.read(role,kind,"money"));
            roles.add(role);
        }
        BigDecimal next=null;
        if (c.has("stableNext")) {
            v.year("stableNext",previous);
            next=v.read("stableNext",kind,"money");
            var q=c.quantity("stableNext");
            require(Objects.equals(q.currency(),first.currency()) && q.scale()==first.scale(),"forecast_currency_or_scale");
            roles.add("stableNext");
        }
        var target=firm?"targetEnterpriseValue":"targetEquityValue";
        var allowed=new HashSet<>(roles);
        if (reverse) Collections.addAll(allowed,"lower","upper",c.has("marketPrice")?"marketPrice":target);
        if (!reverse || c.has("marketPrice")) {
            if (firm) allowed.addAll(ShareBridge.BRIDGE);
            else allowed.add("dilutedShares");
        }
        v.only(allowed,"stableRoic","reinvestmentRate");
        if (c.has("stableRoic") || c.has("reinvestmentRate")) {
            require(firm && growth!=null,"stable_growth_basis");
            var incremental=v.ratio("stableRoic");
            require(incremental.signum()>0,"non_positive_incremental_return");
            var implied=growth.divide(incremental,DECIMAL128);
            c.emit("impliedReinvestmentRate",implied,"ratio",null,"growth","stableRoic");
            var gap=v.ratio("reinvestmentRate").subtract(implied);
            c.emit("reinvestmentGap",gap,"ratio",null,"reinvestmentRate","impliedReinvestmentRate");
            if (gap.signum()!=0) c.note("再投资率与永续增长除以新增资本回报率存在差额，需解释稳态资金来源。");
        } else if (firm) c.note("缺少稳态新增资本回报率和再投资率，无法交叉核对增长所需资金。");
        c.note(next==null?"等距年末折现，稳态按末年现金流乘以 1 加增长率推算。"
                :"等距年末折现，直接采用下一年稳态现金流，敏感性分析固定该笔现金。");
        var currency=first.currency();
        if (reverse) {
            require(stable,"steady_state_not_supported");
            BigDecimal amount;
            if (c.has("marketPrice")) amount=ShareBridge.target(v,currency,firm);
            else {
                require(c.verified(target),"unverified_comparable_target");
                require(currency.equals(c.quantity(target).currency()),"target_currency_mismatch");
                amount=v.money(target);
            }
            var root=ValuationDcf.reverse(flows,rate,growth,next,amount,v.ratio("lower"),v.ratio("upper"));
            Collections.addAll(roles,target,"lower","upper");
            var refs=roles.toArray(String[]::new);
            c.emit(rate==null?"impliedRate":"impliedGrowth",root.value(),"ratio",null,refs);
            c.emit("rootLower",root.lower(),"ratio",null,refs);
            c.emit("rootUpper",root.upper(),"ratio",null,refs);
            c.emit("residual",root.residual(),"money",currency,refs);
            c.note("隐含参数只解释给定价格与现金流路径，区间为二分法收敛区间。");
            return;
        }
        var refs=roles.toArray(String[]::new);
        var valueId=firm?"enterpriseValue":"equityValue";
        var names=List.of("Minus100","Base","Plus100");
        var grid=new LinkedHashMap<String,BigDecimal>();
        for (int r=-1;r<=1;r++) {
            var discount=rate.add(STEP.multiply(valueOf(r)));
            var periods=discount.signum()>0?ValuationDcf.periods(flows,discount):null;
            if (r==0 && periods!=null) {
                var explicitInputs=new ArrayList<String>();
                explicitInputs.add(rateRole);
                for (int i=1;i<=flows.size();i++) explicitInputs.add(kind+i);
                c.emit("pvExplicit",periods.explicit(),"money",currency,explicitInputs.toArray(String[]::new));
            }
            for (int g=-1;g<=1;g++) {
                var id="sensitivity.r"+names.get(r+1)+".g"+names.get(g+1);
                var terminalGrowth=growth.add(STEP.multiply(valueOf(g)));
                ValuationDcf.Present pv;
                try {
                    require(periods!=null,"non_positive_rate");
                    require(stable,"steady_state_not_supported");
                    pv=periods.discount(terminalGrowth,next);
                } catch (IllegalArgumentException invalid) {
                    c.gap(id,invalid.getMessage(),refs);
                    if (r==0 && g==0) {
                        c.gap("pvTerminal",invalid.getMessage(),refs);
                        c.gap(valueId,invalid.getMessage(),refs);
                    }
                    continue;
                }
                if (r==0 && g==0) {
                    c.emit("pvTerminal",pv.terminal(),"money",currency,
                            rateRole,"growth","stable",next==null?kind+flows.size():"stableNext");
                    c.emit(valueId,pv.total(),"money",currency,"pvExplicit","pvTerminal");
                    if (pv.total().signum()>0)
                        c.emit("terminalShare",pv.terminal().divide(pv.total(),DECIMAL128),"ratio",null,"pvTerminal",valueId);
                    else c.gap("terminalShare","non_positive_value",valueId);
                    if (!Collections.disjoint(c.roles(),ShareBridge.BRIDGE))
                        ShareBridge.fromDiscount(v,pv.total(),currency,firm);
                    else c.gap("perShare",firm?"missing_equity_bridge":"missing_diluted_shares",valueId);
                }
                c.emit(id,pv.total(),"money",currency,refs);
                grid.put(id,pv.total());
            }
        }
        if (grid.containsKey("sensitivity.rBase.gBase") && grid.size()>1) {
            var cells=grid.keySet().toArray(String[]::new);
            c.emit("gridLow",Collections.min(grid.values()),"money",currency,cells);
            c.emit("gridHigh",Collections.max(grid.values()),"money",currency,cells);
            span(c,grid,currency,"rateSpan","sensitivity.rMinus100.gBase","sensitivity.rPlus100.gBase");
            span(c,grid,currency,"growthSpan","sensitivity.rBase.gMinus100","sensitivity.rBase.gPlus100");
        }
        c.note("敏感性按折现率和永续增长率各上下移动 100 个基点。估值依赖稳态假设，区间不代表概率。");
    }

    private static void span(Calculations c,Map<String,BigDecimal> grid,String currency,String id,String low,String high) {
        if (grid.containsKey(low) && grid.containsKey(high))
            c.emit(id,grid.get(high).subtract(grid.get(low)).abs(),"money",currency,low,high);
    }

    private void wacc() {
        only("marketEquity","marketDebt","riskFree","beta","equityPremium","debtCost","taxShieldRate");
        var equity=positive(money("marketEquity"));
        var debt=nonnegative(money("marketDebt"));
        var ke=ratio("riskFree").add(ratio("beta").multiply(ratio("equityPremium")));
        var afterTax=ratio("debtCost").multiply(ONE.subtract(fraction("taxShieldRate")));
        c.emit("costOfEquity",ke,"ratio",null,"riskFree","beta","equityPremium");
        c.emit("afterTaxDebtCost",afterTax,"ratio",null,"debtCost","taxShieldRate");
        c.emit("wacc",equity.multiply(ke).add(debt.multiply(afterTax)).divide(equity.add(debt),DECIMAL128),
                "ratio",null,"marketEquity","marketDebt","costOfEquity","afterTaxDebtCost");
        c.note("按市场价值权重、同币种无风险利率和边际债务成本估算。未核实的利率或权重仅构成情景。");
    }

    Operand.Period year(String role,Operand.Period previous) {
        var p=c.quantity(role).period();
        long days=ChronoUnit.DAYS.between(p.start(),p.end())+1;
        require(p.basis().equals("forecast") && ChronoUnit.DAYS.between(previous.end(),p.start())==1
                && days>=364 && days<=371 && (previous.basis().equals("instant") ||
                p.fiscalYear()==previous.fiscalYear()+1),"non_contiguous_forecast");
        return p;
    }

    BigDecimal read(String role,String metric,String unit) {
        var q=c.quantity(role);
        require(q.metric().equals(metric) && q.unit().equals(unit),"wrong_metric_or_unit");
        require(base.scope().equals(q.scope()) && base.subject().equals(q.subject()) &&
                base.comparabilityId().equals(q.comparabilityId()) && !Set.of("unknown","N/A").contains(q.comparabilityId()),
                "incompatible_valuation_basis");
        if (q.currency()!=null && base.currency()!=null)
            require(q.currency().equals(base.currency()),"currency_mismatch");
        return c.value(role);
    }

    BigDecimal at(String role,String unit) {
        var value=read(role,role,unit);
        var period=c.quantity(role).period();
        require(period.equals(base.period()) && period.basis().equals("instant"),"measurement_date_mismatch");
        return value;
    }

    BigDecimal money(String role) { return at(role,"money"); }
    BigDecimal ratio(String role) { return at(role,"ratio"); }
    BigDecimal number(String role) { return at(role,"number"); }

    BigDecimal fraction(String role) {
        var value=nonnegative(ratio(role));
        require(value.compareTo(ONE)<=0,"fraction_out_of_bounds");
        return value;
    }

    void only(String... roles) { only(Set.of(),roles); }

    void only(Set<String> expected,String... extra) {
        var allowed=new HashSet<>(expected);
        Collections.addAll(allowed,extra);
        require(allowed.containsAll(c.roles()),"unexpected_or_non_contiguous_roles");
    }

    static BigDecimal positive(BigDecimal value) {
        require(value.signum()>0,"positive_value_required");
        return value;
    }

    static BigDecimal nonnegative(BigDecimal value) {
        require(value.signum()>=0,"negative_amount_or_count");
        return value;
    }

    static void require(boolean valid,String reason) {
        if (!valid) throw new IllegalArgumentException(reason);
    }
}
