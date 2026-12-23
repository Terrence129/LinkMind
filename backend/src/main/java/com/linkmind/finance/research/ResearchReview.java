package com.linkmind.finance.research;

import com.linkmind.conversation.result.Projection.*;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.EvidenceComparison;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.research.Research.*;
import com.linkmind.finance.research.ResearchArchive.Page;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static com.linkmind.finance.research.Claim.check;

/** Compare complete original cohorts. Neither a later price nor a rewritten threshold can determine an earlier test. */
final class ResearchReview {
    enum Decision { hold, wait, noAction }
    enum Relation { below, atMost, above, atLeast }
    record Test(UUID metric, Relation invalidIf, String threshold, LocalDate end, UUID price, Decision scenario,
                String invalidProbability) {
        Test(UUID metric, Relation invalidIf, String threshold, LocalDate end, UUID price, Decision scenario) {
            this(metric,invalidIf,threshold,end,price,scenario,null);
        }

        Test {
            check(metric != null && invalidIf != null && end != null && !metric.equals(price));
            Fact.decimal(threshold);
            if (invalidProbability!=null) {
                var p = Fact.decimal(invalidProbability);
                check(p.signum()>=0 && p.compareTo(BigDecimal.ONE)<=0);
            }
        }

        void validate(Claim claim, Map<UUID,Claim> claims) {
            check(claim.kind() == Kind.hypothesis && claim.nextCheck() != null && !claim.nextCheck().isBefore(end));
            for (var id : price == null ? List.of(metric) : List.of(metric,price)) {
                check(claims.containsKey(id) && claims.get(id).kind() == Kind.fact);
                check(claim.evidence().stream().anyMatch(e -> id.equals(e.claim())));
            }
        }

        boolean invalid(String value) {
            int cmp = Fact.decimal(value).compareTo(Fact.decimal(threshold));
            return switch (invalidIf) {
                case below -> cmp < 0;
                case atMost -> cmp <= 0;
                case above -> cmp > 0;
                case atLeast -> cmp >= 0;
            };
        }

        String rule() {
            String sign = switch (invalidIf) {
                case below -> "<";
                case atMost -> "≤";
                case above -> ">";
                case atLeast -> "≥";
            };
            return end + " 指标 " + sign + " " + threshold + " 则失效"
                    + (invalidProbability==null ? "" : " · 假设失效概率 " + invalidProbability);
        }
    }

    private static Column column(String id, String label) {
        return new Column(id,"text",null,"text",label,null);
    }

    static Dataset compare(Page prior, Page current) {
        check(prior.head().id().equals(current.head().id()) && prior.edition().rev() < current.edition().rev());
        var columns = List.of(column("original","原始论点 · 第 " + prior.edition().rev() + " 版"),
                column("scenario","假设选择"),column("test","原定条件"),column("outcome","经营验证"),
                column("market","价格变化"),column("revision","本版记录"));
        var rows = new ArrayList<Row>();
        for (var original : prior.visible()) {
            if (original.kind() != Kind.hypothesis && original.kind() != Kind.inference) continue;
            var latest = current.visible().stream().filter(c -> c.id().equals(original.id())).findFirst();
            var cells = new LinkedHashMap<String,String>();
            cells.put("original",ResearchPresentation.clean(original.text(),310));
            var test = original.test();
            cells.put("scenario",test == null || test.scenario() == null ? "未指定" : switch (test.scenario()) {
                case hold -> "持有";
                case wait -> "等待";
                case noAction -> "未行动";
            });
            cells.put("test",test == null ? ResearchPresentation.clean(original.invalidation(),220) : test.rule());
            cells.put("outcome",test == null ? "需按原记录逐项复核" : evaluate(test,prior,current).description());
            cells.put("market",test == null || test.price() == null ? "未指定价格" : price(test,prior,current));
            cells.put("revision",latest.map(c -> ResearchPresentation.state(c.state())).orElse("无可核记录"));
            rows.add(new Row("original"+(prior.claims().indexOf(original)+1),cells,null,null));
        }
        return new Dataset(columns,rows);
    }

    private record Observation(String description, Boolean invalid, boolean retrospective, boolean baseline) {
        Observation(String gap) { this(gap,null,false,false); }
    }

    private static Observation evaluate(Test test, Page prior, Page current) {
        var early = fact(prior,test.metric());
        if (early == null || "price".equals(early.unit()) || !early.period().end().isBefore(test.end()))
            return new Observation("没有可比的经营基线");
        var zone = ZoneId.of(early.period().zone());
        if (current.edition().asOf().atZone(zone).toLocalDate().isBefore(test.end())) return new Observation("未到观察期");
        if (!prior.edition().asOf().isBefore(current.edition().asOf())) return new Observation("时间顺序不成立");
        var actual = fact(current,test.metric());
        if (!comparable(early,actual,test.end())) return new Observation("数据缺失或口径不可比");
        boolean retrospective = !prior.edition().capturedAt().atZone(zone).toLocalDate().isBefore(test.end())
                || !prior.edition().capturedAt().isBefore(
                actual.time().knownAt(KnowledgeView.PUBLIC).orElse(actual.time().validatedAt()));
        boolean invalid = test.invalid(actual.value());
        String result = invalid ? "触发失效条件" : "未触发失效条件";
        var description = (retrospective ? "历史重建 · " : "") + result + "（" + ResearchPresentation.clean(actual.metric(),64)
                + " " + actual.value() + " " + actual.currency() + " " + ResearchPresentation.clean(actual.unit(),32) + "）";
        return new Observation(description,invalid,retrospective,test.invalid(early.value()));
    }

    // Binary, mutually exclusive outcomes. A missing outcome is never counted as a successful prediction.
    // Preserve the exact probabilities fixed by the original edition, without fitting bins to the outcome.
    static Optional<Dataset> calibration(Page prior, Page current) {
        if (!prior.checked().unavailable().isEmpty()) return Optional.empty();
        var groups = new TreeMap<BigDecimal,List<Observation>>();
        for (var claim : prior.claims()) {
            var test = claim.test();
            if (test==null || test.invalidProbability()==null) continue;
            var p = Fact.decimal(test.invalidProbability());
            groups.computeIfAbsent(p,k -> new ArrayList<>()).add(evaluate(test,prior,current));
        }
        if (groups.isEmpty()) return Optional.empty();
        var rows = new ArrayList<Row>();
        groups.forEach((p,items) -> {
            var resolved = items.stream().filter(i -> i.invalid()!=null && !i.retrospective()).toList();
            var cells = new LinkedHashMap<String,String>();
            cells.put("probability",p.stripTrailingZeros().toPlainString());
            cells.put("coverage",resolved.size()+" / "+items.size());
            cells.put("retrospective",Long.toString(items.stream().filter(Observation::retrospective).count()));
            cells.put("unresolved",Long.toString(items.stream().filter(i -> i.invalid()==null).count()));
            var gaps = new HashMap<String,String>();
            if (resolved.isEmpty()) {
                for (String id : List.of("frequency","brier","baseline")) gaps.put(id,"无可判定的前瞻记录");
            } else {
                int hits = 0, unchangedErrors = 0;
                var loss = BigDecimal.ZERO;
                for (var observation : resolved) {
                    if (observation.invalid()) hits++;
                    if (observation.invalid()!=observation.baseline()) unchangedErrors++;
                    var error = observation.invalid() ? p.subtract(BigDecimal.ONE) : p;
                    loss = loss.add(error.pow(2,MathContext.DECIMAL128),MathContext.DECIMAL128);
                }
                cells.put("frequency",mean(BigDecimal.valueOf(hits),resolved.size()));
                cells.put("brier",mean(loss,resolved.size()));
                cells.put("baseline",mean(BigDecimal.valueOf(unchangedErrors),resolved.size()));
            }
            rows.add(new Row("p"+rows.size(),cells,gaps,Map.of()));
        });
        return Optional.of(new Dataset(List.of(column("probability","原定失效概率"),column("coverage","判定数 / 原预测数"),
                column("retrospective","历史重建"),column("unresolved","待核或缺失"),column("frequency","实际失效率"),
                column("brier","Brier 分数"),column("baseline","指标不变时的分数")),List.copyOf(rows)));
    }

    private static String mean(BigDecimal sum, int count) {
        return sum.divide(BigDecimal.valueOf(count),MathContext.DECIMAL128).setScale(6,RoundingMode.HALF_EVEN).toPlainString();
    }

    static String price(Test test, Page prior, Page current) {
        var a = fact(prior,test.price());
        var b = fact(current,test.price());
        var operating = fact(prior,test.metric());
        if (!comparable(a,b,test.end()) || !"price".equals(a.unit()) || a.subject().listingId() == null
                || operating == null || !a.subject().issuerId().equals(operating.subject().issuerId())
                || !a.period().end().isBefore(b.period().end())
                || !prior.edition().asOf().isBefore(current.edition().asOf())) return "缺少同口径报价";
        int direction = Fact.decimal(b.value()).compareTo(Fact.decimal(a.value()));
        return (direction > 0 ? "上涨" : direction == 0 ? "未变" : "下跌，静态保留现金的期末金额较高")
                + "（仅价格，未含分配、利息和税费）";
    }

    private static Fact fact(Page page, UUID claim) {
        for (var c : page.visible()) {
            if (c.id().equals(claim) && c.kind() == Kind.fact) {
                var fact = page.checked().facts().get(c.evidence().getFirst().fact());
                if (fact != null && fact.value() != null && fact.quality().flags().isEmpty()
                        && page.checked().calculable().contains(fact.rightsRef())) return fact;
            }
        }
        return null;
    }

    private static boolean comparable(Fact a, Fact b, LocalDate end) {
        return a != null && b != null && b.period().end().equals(end) && a.period().basis().equals(b.period().basis())
                && sameWindow(a.period(),b.period()) && a.metric().equals(b.metric())
                && a.market().equals(b.market()) && EvidenceComparison.comparable(a,b);
    }

    private static boolean sameWindow(Fact.Period a, Fact.Period b) {
        if (!Objects.equals(a.weeks(),b.weeks()) || !a.zone().equals(b.zone())) return false;
        if (a.start() == null || b.start() == null) return a.start() == null && b.start() == null;
        return a.start().getMonth() == b.start().getMonth() && a.end().getMonth() == b.end().getMonth()
                && Math.abs(java.time.temporal.ChronoUnit.DAYS.between(a.start(),a.end())
                - java.time.temporal.ChronoUnit.DAYS.between(b.start(),b.end())) <= 1;
    }

    private ResearchReview() {}
}
