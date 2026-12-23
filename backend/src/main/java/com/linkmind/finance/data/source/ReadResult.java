package com.linkmind.finance.data.source;

import com.linkmind.finance.data.instrument.Subject;
import com.linkmind.finance.data.evidence.Quality;
import java.util.*;

/** Never a generic tool receipt. Payload may contain material licensed only for in-memory use. */
public record ReadResult(UUID operationId, UUID rightsRef, long rightsVersion, String sourceFamily,
                         List<Item> items, int requests, Long costMicros, List<String> gaps) {
    public record Item(Subject subject, String sourceVersion, String locator, InformationTime time,
                       Map<String,String> fields, Quality quality) {
        public Item {
            fields = Map.copyOf(fields);
            if (subject == null || quality == null || (quality.presence() == Quality.Presence.AVAILABLE
                    ? time == null || sourceVersion == null || locator == null || fields.isEmpty() : !fields.isEmpty()))
                throw new IllegalArgumentException("invalid_source_item");
        }
        @Override public String toString() { return "Item[" + quality.presence() + "]"; }
    }
    public ReadResult {
        items = List.copyOf(items);
        gaps = List.copyOf(gaps);
        if (operationId == null || rightsRef == null || rightsVersion < 1 || sourceFamily == null
                || requests < 0 || costMicros != null && costMicros < 0 || items.isEmpty() && gaps.isEmpty())
            throw new IllegalArgumentException("invalid_read_result");
    }
}
