package com.linkmind.finance.research;

import com.linkmind.conversation.result.Projection;
import com.linkmind.conversation.result.Projection.*;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.research.Research.*;
import com.linkmind.finance.research.ResearchArchive.Page;
import tools.jackson.databind.JsonNode;

import java.time.ZoneOffset;
import java.util.*;


/** Projection-local row coordinates remain stable when a source disappears. No supplier text enters Markdown. */
final class ResearchPresentation {
    private static Column column(String name, String title) {
        return new Column(name,"text",null,"text",title,null);
    }

    private static final List<Column> COLUMNS = List.of(column("kind","类别"),column("finding","论点与依据"),
            column("state","核验状态"),column("author","来源"),column("support","支持与输入"),
            column("challenge","反证与缺口"),column("watch","替代解释与复查"),column("change","版本差异"));

    static Projection project(Page page, Page prior, ResultLink link, boolean editable, Integer conflict, Set<UUID> changed, JsonNode plan) {
        var edition = page.edition();
        boolean complete = page.checked().unavailable().isEmpty();
        var controls = new ArrayList<Control>();
        if (editable) {
            if (!page.head().saved() && complete) controls.add(Control.action("save"));
            controls.add(Control.action("deleteResearch"));
        }
        var sources = new LinkedHashSet<String>();
        var evidence = new ArrayList<Projection.Evidence>();
        var rows = new ArrayList<Row>();
        for (var claim : page.visible()) {
            int position = page.claims().indexOf(claim)+1;
            String item = "basis" + position;
            String category = position + " · " + kind(claim.kind());
            evidence.add(new Projection.Evidence(item,category + "的依据"));
            for (var source : claim.evidence())
                if (source.fact() != null) sources.add(clean(page.checked().facts().get(source.fact()).evidence().sourceFamily(),100));
            var cells = new LinkedHashMap<String,String>();
            cells.put("kind",category);
            cells.put("finding",clean(finding(page,claim),800));
            cells.put("state",state(claim.state()));
            cells.put("author",switch (claim.author()) {
                case user -> page.head().saved() ? "本人原文" : "本人原文 · 草稿";
                case assistant -> "助手拟写";
                case system -> claim.state() == State.insufficient ? "本人提交 · 未核实"
                        : claim.formula() == null ? "原件" : "程序复算";
            });
            var support = new StringJoiner("；");
            var challenge = new StringJoiner("；");
            for (var edge : claim.evidence()) {
                var text = edge.gap() != null ? "缺少 " + edge.gap() : edge.claim() != null
                        ? "见第 " + position(page,edge.claim()) + " 项" : measure(page.checked().facts().get(edge.fact()));
                (edge.role() == Role.gap || edge.role() == Role.challenge ? challenge : support).add(text);
            }
            if (support.length() > 0) cells.put("support",clean(support.toString(),380));
            if (challenge.length() > 0) cells.put("challenge",clean(challenge.toString(),380));
            var watch = new StringJoiner("；");
            if (claim.horizon() != null) watch.add(claim.horizon());
            if (!claim.alternatives().isEmpty()) watch.add("也可能是" + String.join("、",claim.alternatives()));
            if (claim.invalidation() != null) watch.add("失效条件为" + claim.invalidation());
            if (claim.test() != null) watch.add("假设检验 · " + claim.test().rule());
            if (claim.nextCheck() != null) watch.add(claim.nextCheck() + " 复查");
            if (watch.length() > 0) cells.put("watch",clean(watch.toString(),480));
            cells.put("change",edition.rev() == 1 ? "初版" : changed.contains(claim.id()) ? "论点或依据有变" : "沿用");
            var missing = new LinkedHashMap<String,String>();
            for (var column : COLUMNS) if (!cells.containsKey(column.id())) missing.put(column.id(),"未列出");
            rows.add(new Row("claim"+position,cells,missing,Map.of("finding",item)));
        }
        var summary = conflict == null ? "" : "版本冲突，修改未写入。以下标出第 " + conflict + " 版之后的变化。\n\n";
        summary += "研究" + (page.head().saved() ? "档案" : "草稿") + " · 第 " + edition.rev() + " 版";
        if (!page.current()) summary += " · 历史版本";
        if (!complete) summary += "\n\n部分依据当前不可用，关联论点已隐藏。";
        var method = ResearchMethod.valueOf(edition.method()).entry();
        var freshness = switch (edition.view()) {
            case "public" -> "公开披露";
            case "provider" -> "服务商可得";
            default -> "本机可得";
        } + " · " + method.title() + " v" + edition.methodVersion();
        var datasets = new LinkedHashMap<String,Dataset>();
        if (complete) {
            var meta = List.of(column("subject","对象"),column("change","本版说明"),column("recorded","记录时间"));
            datasets.put("edition",new Dataset(meta,List.of(new Row("current",Map.of("subject",page.head().subject(),
                    "change",edition.change(),"recorded",edition.capturedAt().toString()),null,null))));
        }
        if (prior != null) {
            var review = ResearchReview.compare(prior,page);
            summary += "\n\n原始观察取第 " + prior.edition().rev() + " 版。按原定条件复核，价格与经营结果分列。";
            if (!prior.checked().unavailable().isEmpty()) summary += "部分原始资料已不可用。";
            if (!review.rows().isEmpty()) datasets.put("review",review);
            var calibration = ResearchReview.calibration(prior,page);
            if (calibration.isPresent()) {
                summary += "\n\n仅对到期且可核的前瞻记录，比较失效概率与实际结果的平均平方误差，越低越好。"
                        + "对照组假设原指标不变。多条论点可能相关，样本量按论点计。";
                datasets.put("calibration",calibration.get());
            }
        }
        if (!rows.isEmpty()) datasets.put("claims",new Dataset(COLUMNS,List.copyOf(rows)));
        return new Projection(1,link,link.resultId(),edition.asOf().atOffset(ZoneOffset.UTC),freshness,false,
                List.copyOf(sources),summary,null,datasets,List.copyOf(controls),List.copyOf(evidence),complete ? plan : null,
                editable ? new Projection.Research(page.head().id(),page.edition().rev()) : null);
    }

    private static String finding(Page page, Claim claim) {
        if (claim.formula() != null) {
            var n = page.checked().nodes().get(claim.id());
            return n.nodeId() + " " + n.value() + " " + unit(n.currency(),n.unit());
        }
        if (claim.author() == Author.system) return measure(page.checked().facts().get(claim.evidence().getFirst().fact()));
        return claim.text();
    }

    private static int position(Page page, UUID id) {
        for (int i=0; i<page.claims().size(); i++) if (id.equals(page.claims().get(i).id())) return i+1;
        throw new IllegalArgumentException("RESEARCH_UNAVAILABLE");
    }

    static Optional<Detail> detail(Page page, String item) {
        for (var claim : page.visible()) {
            if (!("basis"+position(page,claim.id())).equals(item)) continue;
            var lines = new StringJoiner("\n");
            lines.add(kind(claim.kind()) + " · " + state(claim.state()));
            lines.add(finding(page,claim));
            if (claim.author() == Author.user) lines.add("已逐字核对原始本人消息。仅正文来自本人，复查条件由助手整理。");
            if (claim.formula() != null) {
                var node = page.checked().nodes().get(claim.id());
                lines.add("复算方法 " + node.method() + " v" + node.version() + " · " + String.join("、",node.inputs()));
            }
            for (var edge : claim.evidence()) {
                String role = switch (edge.role()) {
                    case support -> "支持";
                    case challenge -> "反驳";
                    case input -> "复算输入";
                    case gap -> "缺口";
                };
                if (edge.gap() != null) lines.add(role + " · " + edge.gap());
                if (edge.claim() != null) lines.add(role + " · 见第 " + position(page,edge.claim()) + " 项");
                if (edge.fact() == null) continue;
                var fact = page.checked().facts().get(edge.fact());
                var source = fact.evidence();
                lines.add(role + " · " + measure(fact));
                lines.add(source.sourceFamily() + " · " + source.sourceVersion() + " · " + source.locator());
                lines.add("口径 " + fact.scope() + " · " + fact.attribution() + " · " + fact.period().basis()
                        + " · " + fact.taxonomy() + " " + fact.taxonomyVersion());
                var time = fact.time();
                if (time.publishedAt() != null) lines.add("披露于 " + time.publishedAt());
                if (time.publishedOn() != null) lines.add("披露日 " + time.publishedOn() + " " + time.zone());
                if (time.sourceAvailableAt() != null) lines.add("服务商可得 " + time.sourceAvailableAt());
                lines.add("已核时间 " + time.validatedAt());
            }
            if (!claim.alternatives().isEmpty()) lines.add("替代解释 · " + String.join("、",claim.alternatives()));
            if (claim.invalidation() != null) lines.add("失效条件 · " + claim.invalidation());
            if (claim.nextCheck() != null) lines.add("复查日期 · " + claim.nextCheck());
            return Optional.of(new Detail(item,clean(lines.toString(),16000)));
        }
        return Optional.empty();
    }

    static String clean(String text, int max) {
        var out = new StringBuilder();
        int bytes = 0;
        for (int i=0; i<text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (c != '\n' && Character.isISOControl(c) || Character.getType(c) == Character.FORMAT) continue;
            bytes += c < 128 ? 1 : c < 2048 ? 2 : c < 65536 ? 3 : 4;
            if (bytes > max) {
                out.append("…");
                break;
            }
            out.appendCodePoint(c);
        }
        var cleaned = out.toString().strip();
        return cleaned.isEmpty() ? "内容不可展示" : cleaned;
    }

    private static String unit(String currency, String unit) {
        return currency == null || "N/A".equals(currency) ? unit : currency + " " + unit;
    }

    private static String measure(Fact fact) {
        var period = fact.period();
        var dates = (period.start() == null ? "" : period.start() + " 至 ") + period.end();
        var amount = fact.value() == null ? fact.text() : fact.value() + " " + unit(fact.currency(),fact.unit());
        var flags = fact.quality().flags();
        return fact.metric() + " " + amount + "（" + dates + "）" + (flags.isEmpty() ? "" : " · " + flags);
    }

    private static String kind(Kind kind) {
        return switch (kind) {
            case fact -> "原始事实";
            case statement -> "原文陈述";
            case derived -> "派生值";
            case inference -> "推断";
            case hypothesis -> "待检验假设";
            case unknown -> "未知";
        };
    }

    static String state(State state) {
        return switch (state) {
            case untested -> "未检验";
            case supported -> "有依据";
            case challenged -> "有反证";
            case refuted -> "已证伪";
            case pending -> "待复查";
            case insufficient -> "资料不足";
            case superseded -> "已替代";
        };
    }
}
