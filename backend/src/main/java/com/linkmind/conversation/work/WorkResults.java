package com.linkmind.conversation.work;

import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.work.WorkView.Delivery;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/** Only the latest Web report can carry the interactive result selected by the delegating user.
 * Never use a result ID supplied by a worker or copy its dataset into a work message. */
@Component
record WorkResults(ResultBindings results) {
    List<Delivery> attach(List<Delivery> deliveries) {
        var latest = new LinkedHashMap<UUID, UUID>();
        for (var row : deliveries) {
            if ("RESULT".equals(row.kind())) latest.put(row.workId(), row.id());
        }
        if (latest.isEmpty()) return deliveries;
        var links = results.workLinks(List.copyOf(latest.values()));
        if (links.isEmpty()) return deliveries;
        return deliveries.stream().map(row -> {
            var link = links.get(row.id());
            return link == null ? row : new Delivery(row.workId(),row.id(),row.version(),row.kind(),
                    row.text(),row.createdAt(),link);
        }).toList();
    }
}
