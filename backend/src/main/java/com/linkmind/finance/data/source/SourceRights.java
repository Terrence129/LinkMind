package com.linkmind.finance.data.source;

import com.linkmind.finance.data.source.Access.*;
import com.linkmind.finance.data.source.RightsMapper.Grant;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;

/** Rights are loaded from server state on every use. No client or tool accepts a Policy or an Access. */
@Component
public record SourceRights(RightsMapper db, ObjectMapper json) {
    public enum Decision { ALLOW, DENY, UNKNOWN }

    public record Policy(Set<String> fields, Map<Purpose,Map<String,Decision>> permissions,
                         String basis, String attribution, Long unitCostMicros, String quotaDomain,
                         int perSecond, int parallel, int daily, int delaySeconds, long cacheSeconds) {
        public Policy {
            fields = Set.copyOf(fields);
            var copy = new EnumMap<Purpose,Map<String,Decision>>(Purpose.class);
            permissions.forEach((k,v) -> copy.put(k, Map.copyOf(v)));
            permissions = Map.copyOf(copy);
            if (fields.isEmpty() || fields.stream().anyMatch(String::isBlank) || basis == null || basis.isBlank()
                    || attribution == null || attribution.isBlank() || unitCostMicros != null && unitCostMicros < 0
                    || perSecond < 0 || parallel < 0 || daily < 0 || delaySeconds < -1 || cacheSeconds < 0)
                throw new IllegalArgumentException("invalid_policy");
        }
        public Decision decide(Purpose purpose, String destination) {
            if (purpose == null || destination == null || destination.isBlank()) return Decision.UNKNOWN;
            return permissions.getOrDefault(purpose,Map.of()).getOrDefault(destination,Decision.UNKNOWN);
        }
        public boolean permits(Purpose purpose, String destination) {
            return decide(purpose, destination) == Decision.ALLOW;
        }
    }

    public Policy policy(Grant grant) { return json.readValue(grant.policy(), Policy.class); }

    public boolean allows(String owner, Collection<UUID> rightsRefs, Purpose purpose, String destination) {
        if (owner == null || rightsRefs == null || rightsRefs.isEmpty() || rightsRefs.size() > 4096) return false;
        var ids = Set.copyOf(rightsRefs);
        var current = db.currentBatch(owner,ids);
        return current.size() == ids.size() && current.stream().allMatch(g -> policy(g).permits(purpose,destination));
    }

    public boolean permits(String owner, UUID ref, long version, String field, Purpose purpose, String destination) {
        return db.current(owner,ref).filter(g -> g.version() == version).map(this::policy)
                .filter(p -> p.fields().contains(field) && p.permits(purpose,destination)).isPresent();
    }

    /** Used only for material created by the owner. Provider files require a separately reviewed grant. */
    public UUID ownedInput(String owner, UUID inputId, long version, String dataset, String market, Set<String> fields,
                           Set<Purpose> approved, Instant expiresAt) {
        if (owner == null || owner.isBlank() || inputId == null || version < 1 || !expiresAt.isAfter(Instant.now())
                || !Set.of("portfolio","quote","action","fx","filing","identity").contains(dataset))
            throw new IllegalArgumentException("invalid_input_grant");
        var permissions = new EnumMap<Purpose,Map<String,Decision>>(Purpose.class);
        for (var purpose : approved) {
            if (Set.of(Purpose.SHARE, Purpose.MODEL, Purpose.SEND_IDENTIFIER).contains(purpose))
                throw new IllegalArgumentException("local_input_only");
            permissions.put(purpose,Map.of(Access.OWNER_WEB,Decision.ALLOW));
        }
        var now = Instant.now();
        var policy = new Policy(fields, permissions, "input:" + inputId, "本人提供", 0L, null,
                0,0,0,-1,approved.contains(Purpose.RETAIN) ? Math.max(0,expiresAt.getEpochSecond()-now.getEpochSecond()) : 0);
        var id = UUID.randomUUID();
        db.insert(new Grant(owner,id,version,"owner",Protocol.LOCAL.name(),market,dataset,"local","owner/1",
                null,null,now,expiresAt,json.writeValueAsString(policy)));
        return id;
    }

    public boolean revoke(String owner, UUID ref, long version) { return db.revoke(owner,ref,version) == 1; }

    public Optional<Grant> current(Access a, Collection<String> fields) {
        if (fields.isEmpty()) return Optional.empty();
        return db.current(a.owner(), a.rightsRef()).filter(g -> g.version() == a.rightsVersion()
                && g.protocol().equals(a.protocol().name()) && g.family().equals(a.sourceFamily())
                && g.dataset().equals(a.dataset()) && g.market().equals(a.market()) && g.region().equals(a.region())
                && !g.expiresAt().isBefore(a.expiresAt()) && a.expiresAt().isAfter(Instant.now()))
                .filter(g -> {
                    var p = policy(g);
                    return p.fields().containsAll(fields) && p.permits(Purpose.READ,Access.OWNER_WEB)
                            && p.permits(a.purpose(),a.destination());
                });
    }
}
