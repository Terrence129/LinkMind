package com.linkmind.conversation.result;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL;

/** Display-only values. IDs inside a dataset, plan or evidence list are projection-local. */
@JsonInclude(NON_NULL)
public record Projection(int schemaVersion, ResultLink link, UUID baseRef, OffsetDateTime asOf, String freshness,
                         boolean hidden, List<String> sourceLabels, String summaryMarkdown, String copyText,
                         Map<String, Dataset> datasets, List<Control> controls, List<Evidence> evidence,
                         JsonNode plan, Research research) {
    public Projection(int schemaVersion, ResultLink link, UUID baseRef, OffsetDateTime asOf, String freshness,
                      boolean hidden, List<String> sourceLabels, String summaryMarkdown, String copyText,
                      Map<String, Dataset> datasets, List<Control> controls, List<Evidence> evidence, JsonNode plan) {
        this(schemaVersion,link,baseRef,asOf,freshness,hidden,sourceLabels,summaryMarkdown,copyText,
                datasets,controls,evidence,plan,null);
    }

    /** An active research view can act only on its own currently authorized archive revision. */
    public record Research(UUID researchId, int expectedHead) {}
    /** Local IDs in this dataset and revision only, never indices or display labels. */
    public record CurrentCell(String row, String column) {}
    @JsonInclude(NON_NULL)
    public record Dataset(List<Column> columns, List<Row> rows, CurrentCell currentCell) {
        public Dataset(List<Column> columns, List<Row> rows) {
            this(columns,rows,null);
        }
    }
    @JsonInclude(NON_NULL)
    public record Column(String id, String kind, String unit, String format, String label, String basis) {}
    @JsonInclude(NON_NULL)
    public record Row(String id, Map<String, String> cells, Map<String, String> missing, Map<String, String> evidence) {}
    @JsonInclude(NON_NULL)
    public record Control(String id, String kind, String label, String unit, String value, String min, String max,
                          String step, List<String> choices, boolean enabled, String reason) {
        public static Control action(String id) {
            return new Control(id, "action", null, null, null, null, null, null, null, true, null);
        }
    }
    public record Evidence(String id, String label) {}
    public record DetailRow(String label, String text) {}
    public record Breakdown(String title, List<DetailRow> rows) {}
    @JsonInclude(NON_NULL)
    public record Detail(String id, String text, Breakdown breakdown) {
        public Detail(String id, String text) { this(id,text,null); }
    }
    public record Recipient(UUID id, String kind, String title) {}
    public record Output(int revision, long privacyEpoch, String purpose, String format, UUID destinationRef) {}
    public record Text(String copyText) {}
    public record Preview(Projection projection, long requestSeq) {}
}
