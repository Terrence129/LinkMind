package com.linkmind.conversation.result;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class ResultPlanTest {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Projection DISPLAY = JSON.readValue(
            ResultPlanTest.class.getResourceAsStream("projection.json"), Projection.class);
    private static final String SUMMARY = """
            {"root":"a","nodes":[{"id":"a","kind":"summary","bind":"impact"}]}
            """;
    private static final String CHART = """
            {"root":"a","nodes":[{"id":"a","kind":"chart","dataset":"weights",
            "mark":"line","x":"market","y":"baseWeight"}]}
            """;

    private static String proposal() {
        var model = (ObjectNode) DISPLAY.plan().deepCopy();
        model.remove("version");
        model.remove("resultId");
        model.remove("rev");
        return model.toString();
    }

    @Test void modelOnlyChoosesStructureAndHostOwnsTheBinding() {
        var plan = DISPLAY.plan();
        assertEquals(plan, ResultPlan.bind(proposal(), DISPLAY));
        assertEquals(plan, ResultPlan.validate(plan.toString(), DISPLAY));
        assertNull(ResultPlan.bind(plan.toString(), DISPLAY));
        assertNull(ResultPlan.validate(proposal(), DISPLAY));
        var invalid = JSON.readTree(getClass().getResourceAsStream("invalid-plan.json"));
        assertNull(ResultPlan.validate(invalid.toString(), DISPLAY));
        for (String field : new String[]{"\"version\":2", "\"version\":1.0", "\"rev\":1", "\"rev\":2.0",
                "\"rev\":4294967298", "\"rev\":\"2\"", "\"resultId\":\"other\"", "\"other\":null"}) {
            var invalidBinding = (ObjectNode) plan.deepCopy();
            invalidBinding.setAll((ObjectNode) JSON.readTree("{" + field + "}"));
            assertNull(ResultPlan.validate(invalidBinding.toString(), DISPLAY), field);
        }
    }

    @Test void rawInputCannotBypassClosedSchemaOrBudgets() {
        for (String source : new String[]{null, "", "null", "[]", "{}", SUMMARY + "{}", "[".repeat(5000),
                SUMMARY.replace("\"a\"", "1"), SUMMARY.replace("\"a\"", "\"1\""),
                SUMMARY.replace("\"impact\"", "\"impact\",\"bind\":\"impact\""),
                SUMMARY.replace("\"root\"", "\"root\":\"a\",\"root\""),
                SUMMARY.replace("\"summary\"", "\"summary\",\"style\":\"url(x)\""),
                SUMMARY.replace("\"summary\"", "\"html\""), SUMMARY.replace("\"impact\"", "\"unbound\""),
                " ".repeat(32768) + SUMMARY}) {
            assertNull(ResultPlan.bind(source, DISPLAY));
        }
        assertNotNull(ResultPlan.bind(SUMMARY, DISPLAY));
        assertThrows(IllegalArgumentException.class, () -> ResultPlan.read("\"" + "字".repeat(11_000) + "\""));
        assertThrows(IllegalArgumentException.class, () -> ResultPlan.read("{\"key\":1,\"key\":1}"));
        assertThrows(IllegalArgumentException.class, () -> ResultPlan.read("null 1"));
        assertThrows(IllegalArgumentException.class, () -> ResultPlan.read("[".repeat(9) + "]".repeat(9)));
        for (String id : new String[]{"__proto__", "prototype", "constructor", "valueOf", "toString",
                "a/b", "#/a", "https://invalid.example", "<svg>", "a()", "a".repeat(65)}) {
            assertNull(ResultPlan.bind(SUMMARY.replace("\"a\"", "\"" + id + "\""), DISPLAY), id);
        }
    }

    @Test void uniqueRootOwnershipAndNoCycles() {
        String tree = """
                {"root":"a","nodes":[{"id":"a","kind":"row","children":["b","c"]},
                {"id":"b","kind":"disclosure","children":["d"]},
                {"id":"c","kind":"summary","bind":"impact"},{"id":"d","kind":"evidence","bind":"basis"}]}
                """;
        assertNotNull(ResultPlan.bind(tree, DISPLAY));
        for (String children : new String[]{"[]", "[1]", "[\"a\"]", "[\"b\"]", "[\"c\"]", "[\"missing\"]",
                "[\"d\",\"d\"]", "[\"c\",\"d\"]"}) {
            assertNull(ResultPlan.bind(tree.replace("[\"d\"]", children), DISPLAY), children);
        }
        assertNull(ResultPlan.bind(tree.replace("\"id\":\"d\"", "\"id\":\"c\""), DISPLAY));
        assertNull(ResultPlan.bind(tree.replace("\"b\",\"c\"", "\"c\""), DISPLAY));
        assertNull(ResultPlan.bind(tree.replace("basis", "other"), DISPLAY));
    }

    private static String layout(int n, boolean nested) {
        var ids = IntStream.range(1, n).mapToObj(i -> "\"n" + i + "\"").collect(Collectors.joining(","));
        var nodes = IntStream.range(0, n).mapToObj(i -> {
            var children = nested ? "\"n" + (i + 1) + "\"" : ids;
            return "{\"id\":\"n" + i + "\"," + ((nested ? i + 1 < n : i == 0)
                    ? "\"kind\":\"stack\",\"children\":[" + children + "]}"
                    : "\"kind\":\"summary\",\"bind\":\"impact\"}");
        }).collect(Collectors.joining(","));
        return "{\"root\":\"n0\",\"nodes\":[" + nodes + "]}";
    }

    @Test void depthAndNodeCountAreInclusive() {
        assertNotNull(ResultPlan.bind(layout(6, true), DISPLAY));
        assertNull(ResultPlan.bind(layout(7, true), DISPLAY));
        assertNotNull(ResultPlan.bind(layout(40, false), DISPLAY));
        assertNull(ResultPlan.bind(layout(41, false), DISPLAY));
    }

    @Test void instructionsMustBeCurrentAndExplicitlyOffered() {
        String model = proposal();
        for (String bad : new String[]{model.replace("number", "range"), model.replace("preview", "apply"),
                model.replace("hkPriceShock", "private"), model.replace("\"onInput\"", "\"value\":1,\"onInput\""),
                model.replace("\"action\":\"end\"", "\"action\":\"refresh\""),
                model.replace("\"action\":\"end\"", "\"action\":\"reveal\""),
                model.replace("baseWeight", "private"), model.replace("baseWeight", "scenarioWeight"),
                model.replace("baseWeight", "market"), model.replace("market", "unknown"),
                "{\"root\":\"x\",\"nodes\":[{\"id\":\"x\",\"kind\":\"action\",\"action\":\"end\"}]}"}) {
            assertNull(ResultPlan.bind(bad, DISPLAY), bad);
        }
        var data = JSON.valueToTree(DISPLAY);
        ((ObjectNode) data.path("link")).put("active", false);
        assertNull(ResultPlan.bind(model, JSON.treeToValue(data, Projection.class)));
        ((ObjectNode) data.path("link")).put("active", true);
        ((ObjectNode) data.path("link")).put("headRev", 3);
        assertNull(ResultPlan.bind(model, JSON.treeToValue(data, Projection.class)));
        ((ObjectNode) data.path("link")).put("headRev", 2);
        ((ObjectNode) data.path("controls").get(1)).put("enabled", false);
        assertNull(ResultPlan.bind(model, JSON.treeToValue(data, Projection.class)));
    }

    @Test void projectedControlsSupplyTheOnlyPermittedWidgetsAndCallbacks() {
        var data = JSON.valueToTree(DISPLAY);
        var control = (ObjectNode) data.at("/controls/0");
        for (String kind : new String[]{"number", "range", "dateWindow", "select"}) {
            control.put("kind", kind);
            String model = proposal().replace("number", kind);
            var projection = JSON.treeToValue(data, Projection.class);
            assertNotNull(ResultPlan.bind(model, projection));
            assertNull(ResultPlan.bind(model.replace("apply", "refresh"), projection));
            assertNull(ResultPlan.bind(model.replace("preview", "reveal"), projection));
        }
    }

    @Test void onlyVisibleCompatibleValuesCanShareAxes() {
        for (String mark : new String[]{"line", "bar", "dot", "rule"}) {
            assertNotNull(ResultPlan.bind(CHART.replace("line", mark), DISPLAY));
        }
        for (String bad : new String[]{CHART.replace("baseWeight", "hidden"), CHART.replace("line", "pie"),
                CHART.replace("line", "band"), CHART.replace("baseWeight", "market"),
                CHART.replace("weights", "missing"), CHART.replace("market", "hidden"),
                CHART.replace("\"x\"", "\"group\":\"hidden\",\"x\""),
                CHART.replace("\"x\"", "\"boundary\":\"hidden\",\"x\""),
                CHART.replace("\"x\"", "\"y2\":\"scenarioWeight\",\"x\"")}) {
            assertNull(ResultPlan.bind(bad, DISPLAY), bad);
        }
        String band = CHART.replace("\"line\"", "\"band\",\"y2\":\"scenarioWeight\"");
        assertNull(ResultPlan.bind(band, DISPLAY)); // Second row's upper bound is smaller.
        var data = JSON.valueToTree(DISPLAY);
        var weights = data.at("/datasets/weights");
        ((ObjectNode) weights.at("/rows/1/cells")).put("scenarioWeight", "0.5263");
        assertNotNull(ResultPlan.bind(band, JSON.treeToValue(data, Projection.class)));
        var upper = (ObjectNode) weights.at("/columns/2");
        upper.put("format", "decimal");
        assertNull(ResultPlan.bind(band, JSON.treeToValue(data, Projection.class)));
        upper.put("format", "percent2").put("unit", "USD");
        assertNull(ResultPlan.bind(band, JSON.treeToValue(data, Projection.class)));
        upper.put("unit", "ratio").put("basis", "gross");
        assertNull(ResultPlan.bind(band, JSON.treeToValue(data, Projection.class)));
    }

    @Test void pointAndGroupLimitsApplyAcrossThePlan() {
        var data = JSON.valueToTree(DISPLAY);
        var weights = (ObjectNode) data.at("/datasets/weights");
        var rows = weights.putArray("rows");
        String grouped = CHART.replace("\"x\"", "\"group\":\"market\",\"x\"");
        String chart = JSON.readTree(CHART).at("/nodes/0").toString();
        String pair = """
                {"root":"root","nodes":[{"id":"root","kind":"stack","children":["a","b"]},%s,%s]}
                """.formatted(chart, chart.replace("\"a\"", "\"b\""));
        for (int i = 1; i <= 2001; i++) {
            rows.addObject().put("id", "r" + i).putObject("cells").put("market", "m" + i).put("baseWeight", "0.10");
            if (i == 6 || i == 7)
                assertEquals(i == 6, ResultPlan.bind(grouped, JSON.treeToValue(data, Projection.class)) != null);
            if (i == 1000 || i == 1001)
                assertEquals(i == 1000, ResultPlan.bind(pair, JSON.treeToValue(data, Projection.class)) != null);
            if (i >= 2000)
                assertEquals(i == 2000, ResultPlan.bind(CHART, JSON.treeToValue(data, Projection.class)) != null);
        }
    }

    @Test void missingValuesLeaveGapsAndEmptyDataCannotRequestAnAction() {
        var data = JSON.valueToTree(DISPLAY);
        var weights = (ObjectNode) data.at("/datasets/weights");
        ((ObjectNode) weights.at("/rows/0/cells")).putNull("market");
        assertNull(ResultPlan.bind(CHART, JSON.treeToValue(data, Projection.class)));
        ((ObjectNode) weights.at("/rows/0/cells")).put("market","市场").putNull("baseWeight");
        assertNotNull(ResultPlan.bind(CHART, JSON.treeToValue(data, Projection.class)));
        ((ObjectNode) weights.at("/rows/1/cells")).putNull("baseWeight");
        assertNull(ResultPlan.bind(CHART, JSON.treeToValue(data, Projection.class)));
        weights.putArray("rows");
        var empty = JSON.treeToValue(data, Projection.class);
        assertNull(ResultPlan.bind("""
                {"root":"body","nodes":[{"id":"body","kind":"row","children":["a","b"]},
                {"id":"a","kind":"summary","bind":"impact"},{"id":"b","kind":"action","action":"end"}]}
                """, empty));
        assertNotNull(ResultPlan.bind(SUMMARY, empty));
    }
}
