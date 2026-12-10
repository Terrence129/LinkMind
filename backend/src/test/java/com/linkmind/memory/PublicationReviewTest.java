package com.linkmind.memory;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.assertEquals;

class PublicationReviewTest {
    private final ObjectMapper json=new ObjectMapper();
    private final PublicationReview.Claim supported=new PublicationReview.Claim("The visit is Thursday",
            List.of("The visit is Thursday"));
    private final PublicationReview.Claim missing=new PublicationReview.Claim("The visit is Friday",
            List.of("The visit is Thursday"));

    @Test void aVerdictNeedsItsOwnEvidenceAndEachIdExactlyOnce() {
        var checks=json.createObjectNode();
        var rows=checks.putArray("checks");
        var first=rows.addObject().put("id",0).put("supported",true);
        first.putArray("parts").addObject().put("detail","day").put("quote","Thursday");
        var second=rows.addObject().put("id",1).put("supported",true);
        second.putArray("parts").addObject().put("detail","day").put("quote","Friday");
        var claims=List.of(supported,missing);
        assertEquals(Set.of(supported),PublicationReview.accepted(checks,claims));
        second.put("id",0);
        assertEquals(Set.of(),PublicationReview.accepted(checks,claims));
        rows.remove(1);
        assertEquals(Set.of(),PublicationReview.accepted(checks,claims));
    }
}
