package com.linkmind.finance.data.source;

import com.linkmind.finance.data.instrument.Subject;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

/** Canonical key includes the requested units, trading session and adjustment anchor. */
public record Query(List<Subject> subjects, List<Field> fields, PeriodRange period,
                    Instant asOf, KnowledgeView view, Freshness freshness, Adjustment adjustment) {
    public record Field(String metric, String version, String unit, String currency, String session) {
        public Field {
            for (String s : List.of(metric, version, unit, currency, session))
                if (s.isBlank() || s.length() > 96) throw new IllegalArgumentException("invalid_field");
        }
    }
    public record PeriodRange(LocalDate from, LocalDate end) {
        public PeriodRange {
            if (from.isAfter(end)) throw new IllegalArgumentException("invalid_period");
        }
    }
    public enum Freshness { HISTORICAL, LATEST, REALTIME, REFRESH }
    public enum Method { NONE, FORWARD, BACKWARD, TOTAL_RETURN }
    public record Adjustment(Method method, LocalDate anchor) {
        public Adjustment {
            if (method == null || (method == Method.NONE) != (anchor == null))
                throw new IllegalArgumentException("invalid_anchor");
        }
    }
    public Query {
        subjects = List.copyOf(subjects);
        fields = List.copyOf(fields);
        if (subjects.isEmpty() || subjects.size() > 500 || fields.isEmpty() || fields.size() > 64
                || new HashSet<>(subjects).size() != subjects.size() || new HashSet<>(fields).size() != fields.size()
                || asOf == null || period == null || view == null || freshness == null || adjustment == null
                || adjustment.anchor != null && adjustment.anchor.isAfter(period.end))
            throw new IllegalArgumentException("invalid_query");
    }
}
