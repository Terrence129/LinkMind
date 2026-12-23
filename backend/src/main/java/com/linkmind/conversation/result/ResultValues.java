package com.linkmind.conversation.result;

import com.linkmind.conversation.result.Projection.Control;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.springframework.http.HttpStatus.*;

final class ResultValues {
    private static final Pattern DECIMAL = Pattern.compile("-?(0|[1-9][0-9]{0,37})(\\.[0-9]{1,18})?");

    static void require(boolean condition) {
        if (!condition) throw new ResponseStatusException(UNPROCESSABLE_CONTENT);
    }

    static void current(boolean condition) {
        if (!condition) throw new ResponseStatusException(CONFLICT);
    }

    private static BigDecimal decimal(String value) {
        require(value != null && DECIMAL.matcher(value).matches());
        return new BigDecimal(value);
    }

    private static void input(Control control, String value) {
        require(control.enabled());
        inputValue(control,value);
    }

    private static void inputValue(Control control,String value) {
        switch (control.kind()) {
            case "number", "range" -> {
                var amount = decimal(value);
                var min = decimal(control.min());
                var max = decimal(control.max());
                var step = decimal(control.step());
                require(step.signum() > 0 && amount.compareTo(min) >= 0 && amount.compareTo(max) <= 0
                        && amount.subtract(min).remainder(step).signum() == 0);
            }
            case "select", "dateWindow" -> require(control.choices() != null && control.choices().contains(value));
            default -> require(false);
        }
    }

    static void command(Projection projection, String kind, Map<String,String> inputs) {
        require(projection.controls().stream().anyMatch(c -> c.enabled() && c.kind().equals("action") && c.id().equals(kind)));
        switch (kind) {
            case "apply" -> {
                require(!inputs.isEmpty());
                inputs.forEach((id, value) -> input(projection.controls().stream().filter(c -> c.id().equals(id))
                        .findFirst().orElseThrow(() -> new ResponseStatusException(UNPROCESSABLE_CONTENT)), value));
            }
            case "refresh" -> {
                if (projection.link().status().equals("scenario")) {
                    current(inputs.keySet().equals(Set.of("scenarioPolicy")));
                    require(Set.of("keep","end","reapply").contains(inputs.get("scenarioPolicy")));
                } else require(inputs.isEmpty());
            }
            case "save", "deleteResearch" -> {
                require(inputs.keySet().equals(Set.of("researchId", "expectedHead")));
                var archive = projection.research();
                require(archive!=null && archive.researchId().equals(ResultRequest.uuid(inputs.get("researchId"))));
                require(inputs.get("expectedHead").matches("0|[1-9][0-9]{0,9}"));
                current(Integer.toString(archive.expectedHead()).equals(inputs.get("expectedHead")));
            }
            case "end", "hide", "reveal" -> require(inputs.isEmpty());
            default -> require(false);
        }
    }

    static void cell(Projection view, ResultLink.Cell cell) {
        if (cell == null) return;
        require(ResultPlan.localId(cell.dataset()) && ResultPlan.localId(cell.row()) && ResultPlan.localId(cell.column()));
        var data = view.datasets().get(cell.dataset());
        require(data != null && data.rows().stream().anyMatch(row -> cell.row().equals(row.id())
                && row.cells().get(cell.column()) != null));
    }

    static Projection validate(Projection raw, ResultLink link, ResultProvider.Access access, ObjectMapper json) {
        require(raw.schemaVersion() == 1 && link.equals(raw.link()) && access.baseRef().equals(raw.baseRef())
                && raw.asOf() != null && raw.hidden() == access.hidden());
        text(raw.summaryMarkdown());
        text(raw.freshness());
        raw.sourceLabels().forEach(ResultValues::text);
        var evidence = new HashSet<String>();
        raw.evidence().forEach(e -> {
            require(ResultPlan.localId(e.id()) && evidence.add(e.id()));
            text(e.label());
        });
        raw.datasets().forEach((name, data) -> {
            require(ResultPlan.localId(name) && !data.columns().isEmpty());
            var columns = new HashSet<String>();
            for (var column : data.columns()) {
                require(ResultPlan.localId(column.id()) && columns.add(column.id()));
                if (column.label() != null) text(column.label());
                if (column.basis() != null) text(column.basis());
                if (column.unit() != null) text(column.unit());
                if ("decimal".equals(column.kind())) {
                    require(column.unit() != null && Set.of("decimal","percent2").contains(column.format()));
                    if (access.hidden()) require("percent2".equals(column.format()) && "ratio".equals(column.unit()));
                } else require(Set.of("text","date").contains(column.kind()) && column.kind().equals(column.format()));
            }
            if (data.currentCell()!=null) {
                var current = data.currentCell();
                cell(raw,new ResultLink.Cell(name,current.row(),current.column()));
            }
            var rows = new HashSet<String>();
            for (var row : data.rows()) {
                require(ResultPlan.localId(row.id()) && rows.add(row.id()) && columns.containsAll(row.cells().keySet()));
                if (row.missing() != null) {
                    require(columns.containsAll(row.missing().keySet()));
                    row.missing().values().forEach(ResultValues::text);
                }
                if (row.evidence() != null) require(columns.containsAll(row.evidence().keySet())
                        && evidence.containsAll(row.evidence().values()));
                for (var column : data.columns()) {
                    var value = row.cells().get(column.id());
                    require((value == null) == (row.missing() != null && row.missing().containsKey(column.id())));
                    if (value == null) continue;
                    switch (column.kind()) {
                        case "decimal" -> require(decimal(value).scale() <= (access.hidden() ? 4 : 18));
                        case "date" -> LocalDate.parse(value);
                        default -> text(value);
                    }
                }
            }
        });
        var names = new HashSet<String>();
        for (var control : raw.controls()) {
            require(ResultPlan.localId(control.id()) && names.add(control.id()));
            if (control.label() != null) text(control.label());
            if (control.reason() != null) text(control.reason());
            if (control.unit() != null) text(control.unit());
            if ("action".equals(control.kind())) {
                require(ResultRequest.COMMANDS.contains(control.id()) && control.value() == null && control.choices() == null
                        && control.min() == null && control.max() == null && control.step() == null);
            } else {
                require(!ResultRequest.COMMANDS.contains(control.id()));
                if (Set.of("number","range").contains(control.kind())) {
                    require(control.choices()==null && control.unit()!=null);
                    if (access.hidden()) require("ratio".equals(control.unit()));
                    if (control.enabled() || control.min()!=null || control.max()!=null
                            || control.step()!=null || control.value()!=null) {
                        var min = decimal(control.min());
                        var max = decimal(control.max());
                        var step = decimal(control.step());
                        require(min.compareTo(max)<0 && step.signum()>0);
                        if (access.hidden()) require(min.scale()<=4 && max.scale()<=4 && step.scale()<=4
                                && (control.value()==null || decimal(control.value()).scale()<=4));
                        if (control.value()!=null) inputValue(control,control.value());
                    }
                } else {
                    require(Set.of("select","dateWindow").contains(control.kind())
                            && control.min()==null && control.max()==null && control.step()==null);
                    if (control.enabled() || control.choices()!=null || control.value()!=null) {
                        require(control.choices()!=null && !control.choices().isEmpty()
                                && Set.copyOf(control.choices()).size()==control.choices().size());
                        control.choices().forEach(ResultValues::text);
                        if (control.value()!=null) inputValue(control,control.value());
                    }
                }
            }
        }
        // History cannot opt back in to a writable control. Rebuild the envelope, dropping any supplier copy.
        var controls = link.active() ? raw.controls() : raw.controls().stream()
                .filter(c -> c.kind().equals("action") && c.id().equals("hide")).toList();
        boolean archiveAction = controls.stream().anyMatch(c -> c.enabled()
                && ("save".equals(c.id()) || "deleteResearch".equals(c.id())));
        var research = archiveAction ? raw.research() : null;
        if (archiveAction) require(research!=null && research.researchId()!=null && research.expectedHead()>=0);
        var plan = raw.plan() == null ? null : ResultPlan.validate(json.writeValueAsString(raw.plan()), raw);
        var safe = new Projection(1, link, raw.baseRef(), raw.asOf(), raw.freshness(), raw.hidden(), raw.sourceLabels(),
                raw.summaryMarkdown(), null, raw.datasets(), controls, raw.evidence(), plan, research);
        if (json.writeValueAsBytes(safe).length <= 256 * 1024) return safe;
        require(plan != null);
        var fallback = new Projection(1, link, raw.baseRef(), raw.asOf(), raw.freshness(), raw.hidden(), raw.sourceLabels(),
                raw.summaryMarkdown(), null, raw.datasets(), controls, raw.evidence(), null, research);
        require(json.writeValueAsBytes(fallback).length <= 256 * 1024);
        return fallback;
    }

    static void detail(Projection.Detail detail) {
        int size=text(detail.text()).length();
        var breakdown=detail.breakdown();
        if (breakdown==null) return;
        require(breakdown.rows()!=null && !breakdown.rows().isEmpty() && breakdown.rows().size()<=32);
        size+=field(breakdown.title());
        for (var row:breakdown.rows()) {
            require(row!=null);
            size+=field(row.label())+field(row.text());
        }
        require(size<=16384);
    }

    private static int field(String value) {
        int length=text(value).length();
        require(length<=512);
        return length;
    }

    static String text(String value) {
        require(value != null && !value.isBlank() && value.length() <= 16384
                && value.codePoints().noneMatch(c -> Character.isISOControl(c) && c != '\n'));
        return value;
    }

    // Plain text for copy, speech and print. Markdown exports escape all punctuation, including links.
    static String render(Projection view, boolean markdown) {
        var out = new StringBuilder(view.summaryMarkdown()).append('\n').append(view.asOf())
                .append(" · ").append(view.freshness());
        if (view.hidden()) out.append(" · 金额已隐藏");
        if (!view.sourceLabels().isEmpty()) out.append(" · ").append(String.join("、", view.sourceLabels()));
        for (var data : view.datasets().values()) {
            out.append("\n\n");
            for (var c : data.columns()) {
                out.append(c.label() == null ? c.id() : c.label());
                if (c.unit() != null && !"percent2".equals(c.format())) out.append(" (").append(c.unit()).append(')');
                out.append("  ");
            }
            for (var row : data.rows()) {
                out.append('\n');
                for (var c : data.columns()) {
                    var value = row.cells().get(c.id());
                    if (value == null) value = row.missing().get(c.id());
                    else if ("percent2".equals(c.format())) value = decimal(value).movePointRight(2)
                            .setScale(2, java.math.RoundingMode.HALF_EVEN).toPlainString() + "%";
                    out.append(value).append("  ");
                }
            }
        }
        String text = out.toString().strip();
        return markdown ? text.replaceAll("(\\p{Punct})", "\\\\$1") : text;
    }
}
