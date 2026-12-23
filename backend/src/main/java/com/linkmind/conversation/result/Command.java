package com.linkmind.conversation.result;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import java.util.UUID;

/** Only controls published for the current binding can supply inputs. No plans or data rows. */
public record Command(UUID commandId, int expectedRev, UUID baseRef, long privacyEpoch, String kind,
                      Map<String, String> inputs) {
    public record Preview(int expectedRev, UUID baseRef, long privacyEpoch, long requestSeq,
                          Map<String, String> inputs) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Receipt(UUID commandId, String state, Integer rev) {}
}
