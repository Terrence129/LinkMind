package com.linkmind.conversation.result;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/** A plan may arrange the current projection. It cannot supply data, authority or a destination. */
public final class ResultPlan {
    private static final int BYTES = 32 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(8)
                    .maxNameLength(128).maxNumberLength(20).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private static final Set<String> RESERVED = Set.of("constructor", "prototype", "toString", "valueOf",
            "toLocaleString", "isPrototypeOf", "propertyIsEnumerable", "hasOwnProperty");

    static boolean localId(String value) {
        return value != null && ID.matcher(value).matches() && !RESERVED.contains(value);
    }

    static JsonNode read(String source) {
        check(source != null && source.length() <= BYTES && source.getBytes(StandardCharsets.UTF_8).length <= BYTES);
        try {
            JsonNode node = JSON.readTree(source);
            check(node != null && !node.isMissingNode());
            return node;
        } catch (JacksonException failure) {
            throw new IllegalArgumentException();
        }
    }

    /** Use the original proposal string so duplicate keys cannot disappear before validation. */
    public static JsonNode bind(String proposal, Projection projection) {
        return parse(proposal, projection, true);
    }

    /** Revalidate a stored plan after rebuilding the authorized columns and controls. */
    public static JsonNode validate(String json, Projection projection) {
        return parse(json, projection, false);
    }

    private static JsonNode parse(String source, Projection projection, boolean proposal) {
        if (source == null || projection == null || projection.schemaVersion() != 1) return null;
        try {
            if (!(read(source) instanceof ObjectNode plan)) return null;
            var link = projection.link();
            check(link != null && link.resultId() != null && !"expired".equals(link.status()));
            if (proposal) {
                only(plan, "root", "nodes");
                plan.put("version", 1).put("resultId", link.resultId().toString()).put("rev", link.rev());
            }
            only(plan, "version", "resultId", "rev", "root", "nodes");
            check(plan.path("version").isInt() && plan.path("version").intValue() == 1);
            check(plan.path("rev").isInt() && plan.path("rev").intValue() == link.rev() && link.rev() > 0);
            check(plan.path("resultId").isString() && link.resultId().toString().equals(plan.get("resultId").asString()));
            check(JSON.writeValueAsBytes(plan).length <= BYTES);
            new ResultPlan(projection).tree(plan);
            return plan;
        } catch (IllegalArgumentException | JacksonException invalid) {
            // The caller can still show the same authorized summary, table and host controls.
            return null;
        }
    }

    private final Projection projection;
    private final Map<String, JsonNode> pending = new HashMap<>();
    private final Set<String> controls = new HashSet<>();
    private int series;
    private int points;
    private boolean content;

    private ResultPlan(Projection projection) {
        this.projection = projection;
    }

    private void tree(JsonNode plan) {
        var nodes = plan.path("nodes");
        check(nodes.isArray() && nodes.size() <= 40);
        for (var node : nodes) check(pending.put(id(node.path("id")), node) == null);
        visit(id(plan.path("root")), 1);
        check(pending.isEmpty() && content);
        if (!controls.isEmpty()) check(projection.datasets().values().stream().anyMatch(d -> !d.rows().isEmpty()));
    }

    // Consuming a node on first visit excludes cycles, shared children and missing references.
    private void visit(String key, int depth) {
        var node = pending.remove(key);
        check(node != null && depth <= 6);
        String kind = id(node.path("kind"));
        switch (kind) {
            case "stack", "row", "disclosure" -> {
                only(node, "id", "kind", "children");
                var children = node.path("children");
                check(children.isArray() && !children.isEmpty());
                for (var child : children) visit(id(child), depth + 1);
            }
            case "summary" -> {
                only(node, "id", "kind", "bind");
                check(id(node.path("bind")).equals("impact") && !projection.summaryMarkdown().isBlank());
                content = true;
            }
            case "evidence" -> {
                only(node, "id", "kind", "bind");
                String item = id(node.path("bind"));
                check(projection.evidence().stream().anyMatch(e -> item.equals(e.id())));
                content = true;
            }
            case "table", "compare", "keyValue" -> {
                only(node, "id", "kind", "dataset", "label", "columns");
                var dataset = dataset(node);
                var seen = new HashSet<String>();
                seen.add(column(dataset, node.path("label")).id());
                var columns = node.path("columns");
                check(columns.isArray() && !columns.isEmpty());
                for (var field : columns) check(seen.add(column(dataset, field).id()));
                content = true;
            }
            case "chart" -> {
                chart(node);
                content = true;
            }
            case "number", "range", "select", "dateWindow" -> {
                only(node, "id", "kind", "param", "onInput", "onCommit");
                String param = id(node.path("param"));
                check(controls.add(param) && enabled(kind, param) && enabled("action", "apply"));
                check(id(node.path("onInput")).equals("preview") && id(node.path("onCommit")).equals("apply"));
            }
            case "action" -> {
                only(node, "id", "kind", "action");
                String action = id(node.path("action"));
                check(Set.of("apply", "end").contains(action) && controls.add(action) && enabled(kind, action));
            }
            default -> throw new IllegalArgumentException();
        }
    }

    private boolean enabled(String kind, String value) {
        var link = projection.link();
        return link.active() && link.rev() == link.headRev() && projection.controls().stream()
                .anyMatch(c -> c.enabled() && kind.equals(c.kind()) && value.equals(c.id()));
    }

    private Projection.Dataset dataset(JsonNode node) {
        var data = projection.datasets().get(id(node.path("dataset")));
        check(data != null && !data.rows().isEmpty());
        return data;
    }

    private static Projection.Column column(Projection.Dataset dataset, JsonNode ref) {
        String name = id(ref);
        return dataset.columns().stream().filter(c -> name.equals(c.id())).findFirst()
                .orElseThrow(IllegalArgumentException::new);
    }

    private void chart(JsonNode node) {
        only(node, "id", "kind", "dataset", "mark", "x", "y", "y2", "group", "boundary");
        String mark = id(node.path("mark"));
        check(Set.of("line", "bar", "dot", "band", "rule").contains(mark));
        var data = dataset(node);
        var x = column(data, node.path("x"));
        var y = column(data, node.path("y"));
        check(!x.equals(y) && "decimal".equals(y.kind()));
        check(mark.equals("band") == node.has("y2"));
        if (node.has("y2")) {
            var upper = column(data, node.get("y2"));
            check(!upper.equals(x) && !upper.equals(y) && y.kind().equals(upper.kind())
                    && Objects.equals(y.unit(), upper.unit()) && Objects.equals(y.format(), upper.format())
                    && Objects.equals(y.basis(), upper.basis()));
        }
        String group = dimension(data, node.get("group"));
        String boundary = dimension(data, node.get("boundary"));

        points += data.rows().size();
        check(points <= 2_000);
        var groups = new HashSet<String>();
        var phases = new HashSet<String>();
        boolean plotted = false;
        for (var row : data.rows()) {
            var cells = row.cells();
            if (group != null) groups.add(cells.get(group));
            if (boundary != null) phases.add(cells.get(boundary));
            String value = cells.get(y.id());
            check(cells.get(x.id()) != null);
            if (value == null) continue;
            if (node.has("y2")) {
                String upper = cells.get(node.get("y2").asString());
                if (upper == null) continue;
                check(new BigDecimal(value).compareTo(new BigDecimal(upper)) <= 0);
            }
            plotted = true;
        }
        series += Math.max(1, groups.size());
        check(plotted && series <= 6 && phases.size() <= 2 && !phases.contains(null) && !groups.contains(null));
    }

    private static String dimension(Projection.Dataset data, JsonNode ref) {
        if (ref == null) return null;
        var field = column(data, ref);
        check("text".equals(field.kind()));
        return field.id();
    }

    private static String id(JsonNode node) {
        check(node.isString() && localId(node.asString()));
        return node.asString();
    }

    private static void only(JsonNode node, String... keys) {
        check(node.isObject() && Set.of(keys).containsAll(node.propertyNames()));
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException();
    }
}
