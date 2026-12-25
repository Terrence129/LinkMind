package com.linkmind.finance.data.source;

import org.apache.ibatis.annotations.*;
import java.time.Instant;
import java.util.*;

@Mapper
public interface RightsMapper {
    record Grant(String owner, UUID id, long version, String family, String protocol, String market, String dataset,
                 String region, String policyVersion, UUID connectionId, Long connectionVersion,
                 Instant validFrom, Instant expiresAt, String policy) {}

    @Select("""
            SELECT EXISTS(SELECT FROM finance_instrument_version v JOIN finance_current_rights r
              ON r.owner_id=v.owner_id AND r.id=v.rights_ref WHERE v.owner_id=#{owner})
            """)
    boolean hasIdentities(String owner);

    String CURRENT = """
            SELECT owner_id, id, rights_version, source_family, protocol, market, dataset, region, policy_version,
                   connection_id, connection_version, valid_from, expires_at, policy::text
            FROM finance_current_rights WHERE owner_id=#{owner}
            """;

    @Select(CURRENT + " AND id=#{id}")
    Optional<Grant> current(String owner, UUID id);

    @Select("<script>" + CURRENT + """
             AND id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    List<Grant> currentBatch(String owner, Collection<UUID> ids);

    @Select(CURRENT + " AND market=#{market} AND dataset=#{dataset} ORDER BY id LIMIT 64")
    List<Grant> sources(String owner, String market, String dataset);

    @Select(CURRENT + """
             AND dataset='filing' AND protocol='LOCAL' AND source_family<>'owner'
             AND policy#>>'{permissions,READ,OWNER_WEB}'='ALLOW'
             AND policy#>>'{permissions,CALCULATE,OWNER_WEB}'='ALLOW'
             AND policy#>>'{permissions,DISPLAY,OWNER_WEB}'='ALLOW'
             AND jsonb_exists(policy->'fields','filing')
             ORDER BY id LIMIT 65
            """)
    List<Grant> filingSources(String owner);

    @Select(CURRENT + " AND policy_version LIKE 'offer/%' ORDER BY valid_from")
    List<Grant> activeOffers(String owner);

    @Select("SELECT true FROM pg_advisory_xact_lock(hashtextextended(#{owner},128))")
    boolean lock(String owner);

    @Update("""
            UPDATE finance_rights SET revoked_at=clock_timestamp()
            WHERE policy_version LIKE 'offer/%' AND revoked_at IS NULL
              AND NOT EXISTS(SELECT FROM jsonb_array_elements_text(#{versions}::jsonb) AS t(version)
                             WHERE version=policy_version)
            """)
    int retire(String versions);

    @Update("""
            UPDATE finance_rights SET revoked_at=clock_timestamp()
            WHERE policy_version LIKE 'offer/%' AND revoked_at IS NULL AND expires_at<=clock_timestamp()
            """)
    int expireOffers();

    @Insert("""
            INSERT INTO finance_rights(owner_id,id,rights_version,source_family,protocol,market,dataset,region,
                policy_version,connection_id,connection_version,valid_from,expires_at,policy)
            VALUES(#{owner},#{id},#{version},#{family},#{protocol},#{market},#{dataset},#{region},
                #{policyVersion},#{connectionId},#{connectionVersion},#{validFrom},#{expiresAt},#{policy}::jsonb)
            """)
    void insert(Grant grant);

    @Update("""
            UPDATE finance_rights SET revoked_at=clock_timestamp()
            WHERE owner_id=#{owner} AND id=#{id} AND rights_version=#{version} AND revoked_at IS NULL
            """)
    int revoke(String owner, UUID id, long version);
}
