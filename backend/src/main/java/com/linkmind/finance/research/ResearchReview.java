package com.linkmind.finance.research;

import com.linkmind.conversation.result.Projection.*;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.source.KnowledgeView;
import com.linkmind.finance.research.Research.*;
import com.linkmind.finance.research.ResearchArchive.Page;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static com.linkmind.finance.research.Claim.check;

/** Compare complete original cohorts. Neither a later price nor a rewritten threshold can determine an earlier test. */
final class ResearchReview {
    enum Decision { hold, wait, noAction }
    enum Relation { below, atMost, above, atLeast }
    record Test(UUID metric, Relation invalidIf, String threshold, LocalDate end, UUID price, Decision scenario) {
        Test {
            check(metric != null && invalidIf != null && end != null && !metric.equals(price));
            Fact.decimal(threshold);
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
            return end + " 指标 " + sign + " " + threshold + " 则失效";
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
            cells.put("outcome",test == null ? "需按原记录逐项复核" : evaluate(test,prior,current));
            cells.put("market",test == null || test.price() == null ? "未指定价格" : price(test,prior,current));
            cells.put("revision",latest.map(c -> ResearchPresentation.state(c.state())).orElse("无可核记录"));
            rows.add(new Row("original"+(prior.claims().indexOf(original)+1),cells,null,null));
        }
        return new Dataset(columns,rows);
    }

    static String evaluate(Test test, Page prior, Page current) {
        var early = fact(prior,test.metric());
        if (early == null || "price".equals(early.unit()) || !early.period().end().isBefore(test.end()))
            return "没有可比的经营基线";
        var zone = ZoneId.of(early.period().zone());
        if (current.edition().asOf().atZone(zone).toLocalDate().isBefore(test.end())) return "未到观察期";
        if (!prior.edition().asOf().isBefore(current.edition().asOf())) return "时间顺序不成立";
        var actual = fact(current,test.metric());
        if (!comparable(early,actual,test.end())) return "数据缺失或口径不可比";
        boolean retrospective = !prior.edition().capturedAt().isBefore(
                actual.time().knownAt(KnowledgeView.PUBLIC).orElse(actual.time().validatedAt()));
        String result = test.invalid(actual.value()) ? "触发失效条件" : "未触发失效条件";
        return (retrospective ? "历史重建 · " : "") + result + "（" + ResearchPresentation.clean(actual.metric(),64)
                + " " + actual.value() + " " + actual.currency() + " " + ResearchPresentation.clean(actual.unit(),32) + "）";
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
                && a.subject().issuerId().equals(b.subject().issuerId())
                && Objects.equals(a.subject().securityId(),b.subject().securityId())
                && Objects.equals(a.subject().listingId(),b.subject().listingId())
                && Objects.equals(a.subject().counter(),b.subject().counter()) && a.market().equals(b.market())
                && a.unit().equals(b.unit()) && a.currency().equals(b.currency()) && a.scope().equals(b.scope())
                && a.attribution().equals(b.attribution()) && a.dimensions().equals(b.dimensions())
                && a.taxonomy().equals(b.taxonomy()) && a.taxonomyVersion().equals(b.taxonomyVersion())
                && a.comparabilityId() != null && a.comparabilityId().equals(b.comparabilityId());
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
