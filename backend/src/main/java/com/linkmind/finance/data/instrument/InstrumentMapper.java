package com.linkmind.finance.data.instrument;

import org.apache.ibatis.annotations.*;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;

@Mapper
public interface InstrumentMapper {
    @Insert("""
            INSERT INTO finance_instrument(owner_id,id,kind) VALUES(#{owner},#{id},#{kind})
            ON CONFLICT(owner_id,id) DO NOTHING
            """)
    void ensure(String owner,UUID id,String kind);

    @Select("SELECT kind FROM finance_instrument WHERE owner_id=#{owner} AND id=#{id}")
    String kind(String owner, UUID id);

    @Insert("""
            INSERT INTO finance_instrument_version(owner_id,instrument_id,namespace,external_id,label,asset_type,
                market,venue,counter,currency,valid_from,valid_to,information_time,source_version,locator,rights_ref)
            VALUES(#{owner},#{v.id},#{v.namespace},#{v.externalId},#{v.label},#{v.assetType},#{v.market},#{v.venue},
                #{v.counter},#{v.currency},#{v.from},#{v.to},#{time}::jsonb,#{v.sourceVersion},#{v.locator},#{v.rightsRef})
            """)
    void version(String owner, Instruments.Identity v, String time);

    @Insert("""
            INSERT INTO finance_relation(owner_id,from_id,to_id,kind,ratio,valid_from,valid_to,information_time,
                source_version,locator,rights_ref)
            VALUES(#{owner},#{r.fromId},#{r.toId},#{r.kind},#{r.ratio},#{r.from},#{r.to},#{time}::jsonb,
                #{r.sourceVersion},#{r.locator},#{r.rightsRef})
            """)
    void relation(String owner, Instruments.Relation r, String time);

    @Select("""
            SELECT DISTINCT external_id,information_time::text FROM finance_instrument_version v
            JOIN finance_current_rights p ON (p.owner_id,p.id)=(v.owner_id,v.rights_ref)
            WHERE v.owner_id=#{owner} AND instrument_id=#{issuer} AND namespace='CIK'
              AND valid_from<=#{day} AND (valid_to IS NULL OR valid_to>#{day})
              AND jsonb_exists(p.policy->'fields','identity')
              AND p.policy#>>'{permissions,SEND_IDENTIFIER,sec}'='ALLOW'
            """)
    List<Cik> cik(String owner, UUID issuer, LocalDate day);
    record Cik(String id, String time) {}

    record Row(UUID issuer, UUID security, UUID listing, String symbol, String label, String assetType,
               String market, String venue, String counter, String currency, LocalDate start, LocalDate end,
               UUID underlying, BigDecimal ratio, String sources, String issuerName, String securityName) {}

    // Match any level, but reconstruct the lineage from dated relationships, never from matching symbols.
    @Select("""
            WITH v AS (
                SELECT v.* FROM finance_instrument_version v JOIN finance_current_rights p
                  ON (p.owner_id,p.id)=(v.owner_id,v.rights_ref)
                WHERE v.owner_id=#{owner} AND v.valid_from<=#{day} AND (v.valid_to IS NULL OR v.valid_to>#{day})
                  AND p.policy->'permissions'->#{purpose}->>#{destination}='ALLOW'
            ), r AS (
                SELECT r.* FROM finance_relation r JOIN finance_current_rights p
                  ON (p.owner_id,p.id)=(r.owner_id,r.rights_ref)
                WHERE r.owner_id=#{owner} AND r.valid_from<=#{day} AND (r.valid_to IS NULL OR r.valid_to>#{day})
                  AND p.policy->'permissions'->#{purpose}->>#{destination}='ALLOW'
            )
            SELECT i.instrument_id, s.instrument_id, l.instrument_id, l.external_id, l.label, s.asset_type,
                l.market, l.venue, l.counter, l.currency,
                greatest(i.valid_from,s.valid_from,l.valid_from,a.valid_from,b.valid_from,d.valid_from),
                least(i.valid_to,s.valid_to,l.valid_to,a.valid_to,b.valid_to,d.valid_to),
                d.to_id,d.ratio,
                jsonb_build_array(
                  jsonb_build_array(i.information_time,i.locator,i.rights_ref,i.source_version),
                  jsonb_build_array(a.information_time,a.locator,a.rights_ref,a.source_version),
                  jsonb_build_array(s.information_time,s.locator,s.rights_ref,s.source_version),
                  jsonb_build_array(b.information_time,b.locator,b.rights_ref,b.source_version),
                  jsonb_build_array(l.information_time,l.locator,l.rights_ref,l.source_version),
                  jsonb_build_array(d.information_time,d.locator,d.rights_ref,d.source_version))::text,i.label,s.label
            FROM v l JOIN r b ON b.from_id=l.instrument_id AND b.kind='LISTS'
              JOIN v s ON s.instrument_id=b.to_id JOIN r a ON a.from_id=s.instrument_id AND a.kind='CLASS_OF'
              JOIN v i ON i.instrument_id=a.to_id
              LEFT JOIN r d ON d.from_id=s.instrument_id AND d.kind='REPRESENTS'
            WHERE (#{market}='' OR l.market=#{market} OR l.venue=#{market})
              AND (#{query} IN (upper(i.external_id),upper(i.label),upper(s.external_id),upper(s.label),
                   upper(l.external_id),upper(l.label),l.instrument_id::text)
                   OR (l.market='HK' AND #{query} ~ '^[0-9]+$' AND ltrim(#{query},'0')=ltrim(l.external_id,'0')))
            ORDER BY l.instrument_id,l.source_version,s.source_version LIMIT 129
            """)
    List<Row> lookup(String owner, String query, String market, LocalDate day, String purpose, String destination);
}
