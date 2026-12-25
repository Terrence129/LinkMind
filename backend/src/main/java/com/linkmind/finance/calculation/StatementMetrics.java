package com.linkmind.finance.calculation;

import tools.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Same-period calculations on one entity, currency, scale and accounting basis. */
public final class StatementMetrics {
    private StatementMetrics() {}

    public static void append(Map<LocalDate,Map<String,BigDecimal>> observations, String basis, ObjectNode rows) {
        observations.forEach((date,values)->{
            var row=rows.withObjectProperty(date.toString());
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
}
