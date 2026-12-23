package com.linkmind.finance.calculation;

import com.linkmind.finance.data.evidence.FactRef;
import com.linkmind.finance.data.evidence.Quality;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ValuationTest {
    private static final Operand.Period DATE=instant(2025);
    private static final Operand.Period YEAR=new Operand.Period(LocalDate.of(2026,1,1),LocalDate.of(2026,12,31),
            2026,4,"forecast");
    private final Map<String,Operand> inputs=new LinkedHashMap<>();
    private final Map<FactRef,VerifiedFacts.Entry> facts=new HashMap<>();

    private static Operand.Period instant(int year) {
        var end=LocalDate.of(year,12,31);
        return new Operand.Period(end,end,year,4,"instant");
    }

    private void set(String role,String value,String unit) {
        set(role,value,unit,DATE);
    }

    private void set(String role,String value,String unit,Operand.Period period) {
        String currency=Set.of("price","money").contains(unit)?"USD":null;
        put(role,new Operand.Quantity(value,unit,currency,1,period,role.replaceAll("[0-9]+$",""),
                "X","consolidated","nominal"));
    }

    private void put(String role,Operand.Quantity q) {
        inputs.put(role,new Operand(role,null,null,new Operand.Literal(q,Operand.Author.assistant,"synthetic scenario")));
    }

    private void verify(String role,Quality quality) {
        var ref=new FactRef(UUID.randomUUID(),1,role,"1");
        var q=inputs.get(role).literal().quantity();
        facts.put(ref,new VerifiedFacts.Entry(q,quality));
        inputs.put(role,new Operand(role,ref,null,null));
    }

    private void amounts(String items) {
        for (var item:items.split(" ")) {
            var pair=item.split("=");
            set(pair[0],pair[1],"money");
        }
    }

    private CalcResult result(String method) {
        return Calculations.evaluate(new CalcInput(method,"2",List.copyOf(inputs.values()),List.of()),
                new VerifiedFacts(facts,Map.of()));
    }

    private static CalcResult.Node node(CalcResult result,String id) {
        return result.nodes().stream().filter(n->n.nodeId().equals(id)).findFirst()
                .orElseThrow(()->new AssertionError(id+" missing. Last node "+result.nodes().getLast().reason()));
    }

    private static void check(CalcResult result,String id,String expected) {
        var n=node(result,id);
        assertNotNull(n.value(),n.reason());
        var target=new BigDecimal(expected);
        assertEquals(target,new BigDecimal(n.value()).setScale(target.scale(),RoundingMode.HALF_EVEN),id);
    }

    private void forecast(String kind,int... flows) {
        for (int i=0;i<flows.length;i++) {
            var p=new Operand.Period(YEAR.start().plusYears(i),YEAR.end().plusYears(i),2026+i,4,"forecast");
            set(kind+(i+1),Integer.toString(flows[i]),"money",p);
        }
        set("stable","1","number");
        set("wacc","0.10","ratio");
        set("growth","0.02","ratio");
    }

    private void bridge() {
        amounts("excessCash=100 nonOperatingInvestments=50 interestBearingDebt=200 minority=20 preferred=0 otherClaims=0");
        set("investmentIncluded","0","number");
        set("minorityIncluded","1","number");
        set("dilutedShares","100","shares");
    }

    @Test void graphCoversNineCellsAndTheShareBridgeWithoutEarlyRounding() {
        forecast("fcff",70,80,90,100,110);
        bridge();
        var r=result("dcf");
        check(r,"enterpriseValue","1204.82");
        check(r,"perShare","11.35");
        check(r,"terminalShare","0.723");
        assertEquals("price",node(r,"perShare").unit());
        assertEquals(List.of("equityValue","input.dilutedShares"),node(r,"perShare").inputs());
        assertEquals(DATE,node(r,"enterpriseValue").period());
        assertEquals(9,r.nodes().stream().filter(n->n.nodeId().startsWith("sensitivity.") && n.value()!=null).count());
        assertTrue(node(r,"perShare").quality().flags().contains(Quality.Flag.UNVERIFIED));
    }

    @Test void retainEnterpriseValueWhenTheBridgeIsUnusable() {
        forecast("fcff",100,100);
        set("growth","0","ratio");
        bridge();
        inputs.remove("dilutedShares");
        var r=result("dcf");
        check(r,"enterpriseValue","1000.00");
        assertNull(node(r,"perShare").value());
        set("investmentIncluded","1","number");
        assertEquals("investment_already_in_cash_flow",node(result("dcf"),"equityValue").reason());
        set("investmentIncluded","0","number");
        put("interestBearingDebt",new Operand.Quantity("200","money","USD",1,DATE,"totalLiabilities",
                "X","consolidated","nominal"));
        r=result("dcf");
        assertNull(node(r,"equityValue").value());
        check(r,"enterpriseValue","1000.00");
        amounts("interestBearingDebt=200 replacementBuyback=10");
        set("sbcExpensed","1","number");
        assertEquals("incentives_counted_twice",node(result("dcf"),"equityValue").reason());
    }

    @Test void validateCashFlowClassScaleAndContiguousEconomicYears() {
        forecast("fcfe",100,100);
        assertEquals("cash_flow_and_rate_mismatch",node(result("dcf"),"unavailable").reason());
        inputs.remove("wacc");
        set("costOfEquity","0.1","ratio");
        set("growth","0","ratio");
        set("dilutedShares","100","shares");
        check(result("dcf"),"perShare","10.00");
        put("fcfe1",new Operand.Quantity("100","money","USD",1000,YEAR,"fcfe","X","consolidated","nominal"));
        assertEquals("forecast_currency_or_scale",node(result("dcf"),"unavailable").reason());
        set("fcfe1","100","money",YEAR);
        set("fcfe2","100","money",YEAR);
        assertEquals("non_contiguous_forecast",node(result("dcf"),"unavailable").reason());
    }

    @Test void showInvalidCellsAsGapsAndDoNotAssumePerpetuityWithoutConvergence() {
        forecast("fcff",100);
        set("growth","0.09","ratio");
        var r=result("dcf");
        assertNull(node(r,"sensitivity.rMinus100.gBase").value());
        assertNull(node(r,"sensitivity.rBase.gPlus100").value());
        assertNotNull(node(r,"sensitivity.rPlus100.gPlus100").value());
        set("growth","0.1","ratio");
        assertNull(node(result("dcf"),"enterpriseValue").value());
        set("stable","0","number");
        r=result("dcf");
        assertEquals("steady_state_not_supported",node(r,"enterpriseValue").reason());
        check(r,"pvExplicit","90.91");
        assertFalse(node(r,"pvExplicit").inputs().contains("input.growth"));
    }

    @Test void reverseRequiresAComparableTargetAndReportsBounds() {
        forecast("fcff",100);
        inputs.remove("wacc");
        set("growth","0","ratio");
        set("lower","0.01","ratio");
        set("upper","0.40","ratio");
        amounts("targetEnterpriseValue=1000");
        assertEquals("unverified_comparable_target",node(result("reverseDcf"),"unavailable").reason());
        verify("targetEnterpriseValue",Quality.available());
        var r=result("reverseDcf");
        check(r,"impliedRate","0.100000");
        check(r,"rootLower","0.100000");
        check(r,"rootUpper","0.100000");
        check(r,"residual","0.000000");
        amounts("targetEnterpriseValue=1000");
        verify("targetEnterpriseValue",Quality.available().with(Quality.Flag.STALE,"stale"));
        assertEquals("unverified_comparable_target",node(result("reverseDcf"),"unavailable").reason());
    }

    @Test void reverseFromVerifiedQuoteInvertsTheSameBridgeBeforeSolving() {
        forecast("fcff",100,100);
        bridge();
        inputs.remove("growth");
        set("lower","-0.02","ratio");
        set("upper","0.06","ratio");
        set("marketPrice","9.30","price");
        verify("marketPrice",Quality.available());
        assertEquals("unverified_comparable_target",node(result("reverseDcf"),"unavailable").reason());
        verify("dilutedShares",Quality.available());
        var r=result("reverseDcf");
        check(r,"targetEnterpriseValue","1000.00");
        check(r,"impliedGrowth","0.000000");
        assertTrue(node(r,"impliedGrowth").inputs().contains("targetEnterpriseValue"));
        set("investmentIncluded","1","number");
        assertEquals("investment_already_in_cash_flow",node(result("reverseDcf"),"unavailable").reason());
    }

    @Test void marketWeightedCostOfCapitalAndSteadyReinvestment() {
        amounts("marketEquity=80 marketDebt=20");
        set("riskFree","0.03","ratio");
        set("beta","1.2","ratio");
        set("equityPremium","0.05","ratio");
        set("debtCost","0.05","ratio");
        set("taxShieldRate","0.25","ratio");
        check(result("wacc"),"wacc","0.0795");
        inputs.clear();
        forecast("fcff",100);
        set("stableRoic","0.10","ratio");
        set("reinvestmentRate","0.15","ratio");
        check(result("dcf"),"reinvestmentGap","-0.05");
    }

    @Test void transitionTracksGrowthCapitalAndFreeCashAcrossYears() {
        amounts("openingCapital=100 capitalFloor=0");
        var prior=new Operand.Period(LocalDate.of(2025,1,1),DATE.end(),2025,4,"annual");
        put("priorRevenue",new Operand.Quantity("100","money","USD",1,prior,"revenue","X","consolidated","nominal"));
        var second=new Operand.Period(YEAR.start().plusYears(1),YEAR.end().plusYears(1),2027,4,"forecast");
        for (int i=1;i<=2;i++) {
            var period=i==1?YEAR:second;
            set("revenue"+i,i==1?"120":"132","money",period);
            set("operatingMargin"+i,i==1?"0.25":"0.20","ratio",period);
            set("cashTaxRate"+i,"0.20","ratio",period);
            set("reinvestment"+i,i==1?"20":"10","money",period);
        }
        var r=result("transition");
        check(r,"salesGrowth1","0.20");
        check(r,"salesGrowth2","0.10");
        check(r,"closingCapital2","130");
        check(r,"nopatMargin2","0.16");
        check(r,"roic2","0.16896");
        check(r,"fcff2","11.12");
        assertEquals(second,node(r,"fcff2").period());
        set("operatingMargin2","-0.10","ratio",second);
        r=result("transition");
        assertNull(node(r,"netReinvestmentRate2").value());
        check(r,"fcff2","-23.20");
        set("nopat1","99","money",YEAR);
        var invalid=result("transition");
        assertEquals("unexpected_or_non_contiguous_roles",node(invalid,"unavailable").reason());
        assertTrue(invalid.nodes().stream().noneMatch(n->n.nodeId().equals("fcff1")));
    }

    @Test void nineCellRangeAndIsolatedVariableSpansExcludeInvalidCombinations() {
        forecast("fcff",100);
        set("growth","0","ratio");
        var r=result("dcf");
        // One year with a converged 100 cash flow gives 100 / (r - g).
        check(r,"gridLow","833.33");
        check(r,"gridHigh","1250.00");
        check(r,"rateSpan","202.02");
        check(r,"growthSpan","202.02");
        set("growth","0.09","ratio");
        r=result("dcf");
        assertFalse(node(r,"gridLow").inputs().contains("sensitivity.rMinus100.gBase"));
    }

    @Test void treasurySharesOutstandingAwardsAndConversionsAreDistinct() {
        set("issuedShares","110","shares");
        set("treasuryShares","10","shares");
        set("equivalentClassShares","5","shares");
        set("vestedDilution","2","shares");
        set("conversionShares","3","shares");
        amounts("convertibleInDebt=0");
        set("conversionCashAdjusted","1","number");
        var r=result("shareCount");
        check(r,"outstandingShares","100");
        check(r,"dilutedShares","110");
        amounts("convertibleInDebt=100");
        assertEquals("inconsistent_convertible_treatment",node(result("shareCount"),"unavailable").reason());
    }

    @Test void adrUsesEffectiveRatioAndExplicitFxDirection() {
        set("sharePrice","5","price");
        set("sharesPerAdr1","2","number",instant(2024));
        set("sharesPerAdr2","3","number",instant(2026));
        check(result("adr"),"perAdr","10");
        set("sharesPerAdr3","4","number",DATE);
        check(result("adr"),"perAdr","20");
        put("fx",new Operand.Quantity("7","ratio",null,1,DATE,"fx.USD.CNY","X","consolidated","nominal"));
        var r=result("adr");
        check(r,"perAdr","140");
        assertEquals("CNY",node(r,"perAdr").currency());
        put("fx",new Operand.Quantity("7","ratio",null,1,DATE,"fx.CNY.USD","X","consolidated","nominal"));
        assertEquals("invalid_adr_fx_pair_or_date",node(result("adr"),"unavailable").reason());
    }

    @Test void marginUsesIntrinsicDenominatorAndOnlyFreshEvidence() {
        set("perShare","5","price");
        set("marketPrice","6","price");
        verify("marketPrice",Quality.available());
        check(result("marginOfSafety"),"marginOfSafety","-0.20");
        set("marketPrice","6","price");
        verify("marketPrice",Quality.available().with(Quality.Flag.STALE,"stale"));
        assertEquals("require_verified_quote",node(result("marginOfSafety"),"unavailable").reason());
    }

    @Test void bankDistinguishesCleanSurplusFinancingAndDistributionCapacity() {
        amounts("openingBook=100");
        set("costOfEquity","0.10","ratio");
        set("netIncome1","12","money",YEAR);
        set("cleanSurplusAdjustment1","0","money",YEAR);
        set("dividend1","4","money",YEAR);
        set("newCapital1","0","money",YEAR);
        set("buybacks1","0","money",YEAR);
        set("minimumBook1","110","money",instant(2026));
        var r=result("bankEquity");
        check(r,"closingBook1","108");
        check(r,"residualIncome1","2");
        check(r,"maxDividend1","2");
        check(r,"capitalHeadroom1","-2");
        assertNull(node(r,"equityValue").value());
        set("dividend1","2","money",YEAR);
        set("cleanSurplusAdjustment1","1","money",YEAR);
        set("newCapital1","3","money",YEAR);
        set("buybacks1","1","money",YEAR);
        set("terminalResidual","8","money",instant(2026));
        r=result("bankEquity");
        check(r,"closingBook1","113");
        check(r,"equityValue","110.00");
        check(r,"impliedPriceToBook","1.10");
        check(r,"adjustedRoe1","0.13");
    }

    @Test void dilutionAndFailureAreExplicitAndInsufficientRunwayBlocksSuccess() {
        amounts("cash=10 monthlyBurn=5 funding=10 successEquity=30 failureEquity=3");
        set("monthsToBreakEven","4","number");
        set("issuePrice","2","price");
        set("dilutedShares","10","shares");
        amounts("monthlyFixedCosts=50");
        set("unitContribution","2","price");
        var r=result("growthFunding");
        check(r,"runwayMonths","2");
        check(r,"breakEvenVolume","25");
        check(r,"postFundingShares","15");
        check(r,"successPerShare","2");
        check(r,"failurePerShare","0.2");
        assertNull(node(r,"expectedPerShare").value());
        set("failureProbability","0.25","ratio");
        check(result("growthFunding"),"expectedPerShare","1.55");
        amounts("funding=9");
        assertNull(node(result("growthFunding"),"successPerShare").value());
    }

    @Test void cycleUsesUtilizationNotPeakSalesAndReitDeductsMaintenance() {
        set("capacity","10","number",YEAR);
        set("utilization","0.8","ratio",YEAR);
        set("unitPrice","5","price",YEAR);
        set("unitCost","2","price",YEAR);
        set("fixedCosts","4","money",YEAR);
        set("taxRate","0.25","ratio",YEAR);
        set("nonCash","2","money",YEAR);
        set("capex","10","money",YEAR);
        set("workingCapitalChange","1","money",YEAR);
        set("replacementCost","100","money",instant(2026));
        check(result("midCycle"),"midCycleFcff","6");
        check(result("midCycle"),"replacementReturn","0.15");
        inputs.clear();
        set("grossRent","100","money",YEAR);
        set("occupancy","0.9","ratio",YEAR);
        set("operatingCosts","20","money",YEAR);
        set("interest","10","money",YEAR);
        set("cashTaxes","5","money",YEAR);
        set("maintenance","15","money",YEAR);
        set("principal","5","money",YEAR);
        set("distribution","28","money",YEAR);
        check(result("reitCash"),"distributionCoverage","1.25");
    }

    @Test void standAloneSegmentsExcludeParentAndDuplicateOwnership() {
        amounts("holdingClaims=10 crossHoldings=5 intercompany=2");
        segment(1,"A","100","0.8");
        segment(2,"B","40","1");
        check(result("sumOfParts"),"equityValue","103");
        segment(2,"A","40","1");
        assertEquals("duplicate_consolidated_or_incompatible_segment",node(result("sumOfParts"),"unavailable").reason());
    }

    @Test void invalidMeasurementUnitsDoNotCrashOrReturnFalseValues() {
        segment(1,"A","100","0.8");
        set("holdingClaims","10","ratio");
        assertEquals("wrong_metric_or_unit",node(result("sumOfParts"),"unavailable").reason());
        inputs.clear();
        forecast("fcff",100);
        set("fcff1","100","number",YEAR);
        assertEquals("wrong_metric_or_unit",node(result("dcf"),"unavailable").reason());
    }

    private void segment(int id,String subject,String value,String share) {
        put("segmentValue"+id,new Operand.Quantity(value,"money","USD",1,DATE,"segmentValue",subject,"standalone","nominal"));
        put("ownership"+id,new Operand.Quantity(share,"ratio",null,1,DATE,"ownership",subject,"standalone","nominal"));
    }

    @Test void fundNavAndTrackingDifferenceUseUnitsAndDistributions() {
        set("fundAssets","105","money",instant(2026));
        set("fundLiabilities","5","money",instant(2026));
        set("fundUnits","10","shares",instant(2026));
        set("openingNav","9","price",DATE);
        set("distributionPerUnit","1","price",YEAR);
        set("benchmarkReturn","0.20","ratio",YEAR);
        var r=result("fundNav");
        check(r,"navPerUnit","10");
        check(r,"trackingDifference","0.022222");
    }
}
