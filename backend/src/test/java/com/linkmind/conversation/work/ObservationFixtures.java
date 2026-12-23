package com.linkmind.conversation.work;

import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.SourceRights.Decision;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;

final class ObservationFixtures {
    static final Set<Purpose> IMPORT = EnumSet.of(Purpose.READ, Purpose.RETAIN, Purpose.RETAIN_RAW,
            Purpose.RETAIN_DERIVED, Purpose.RETAIN_IDENTIFIER, Purpose.RETAIN_DIGEST, Purpose.DISPLAY,
            Purpose.OBSERVE, Purpose.CALCULATE, Purpose.REPLAY);
    private static final ObjectMapper JSON = new ObjectMapper();

    private ObservationFixtures() {}

    static JsonNode spec(String target) {
        return JSON.valueToTree(new ObservationSpec(target, ObservationSpec.Operator.CHANGE,null,1,
                ObservationSpec.Cadence.DAILY,"10:00","UTC",OffsetDateTime.now(ZoneOffset.UTC).plusDays(3),null,null));
    }

    static Fact publish(EvidenceStore store, String owner) {
        var now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var through = now.plus(Duration.ofDays(7));
        var rights = UUID.randomUUID();
        var uses = new EnumMap<Purpose,Map<String,Decision>>(Purpose.class);
        for (var purpose : IMPORT) uses.put(purpose,Map.of(OWNER_WEB,Decision.ALLOW));
        uses.put(Purpose.MODEL,Map.of("fixture/fixture",Decision.ALLOW));
        var policy = new SourceRights.Policy(Set.of("earnings"),uses,"synthetic","fixture",0L,
                "fixture",1,1,1,0,Duration.ofDays(8).toSeconds());
        store.rights().db().insert(new RightsMapper.Grant(owner,rights,1,"fixture","REST","fixture","filing",
                "local","fixture-1",null,null,now,through,JSON.writeValueAsString(policy)));
        var time = new InformationTime(now,null,"UTC",now,now,now,false,null);
        var node = JSON.valueToTree(ObservationSpecTest.fact(1,"31")).asObject();
        node.set("time",JSON.valueToTree(time));
        node.set("ref",JSON.valueToTree(new FactRef(UUID.randomUUID(),1,"earnings","1")));
        node.put("rightsRef",rights.toString()).put("expiresAt",through.toString());
        var fact = JSON.treeToValue(node, Fact.class);
        store.record(owner,List.of(fact));
        return fact;
    }
}
