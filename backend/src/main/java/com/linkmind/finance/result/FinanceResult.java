package com.linkmind.finance.result;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Shared H/R immutable business revisions, written inside V's binding transaction.
 * Persist only references and parameters with retention rights. Memory-only results never use this mapper.
 * Snapshot ids are E's frozen snapshot ids. The body is private and only read by its provider.
 */
@Mapper
public interface FinanceResult {
    record Revision(String owner, UUID resultId, int rev, String provider, UUID snapshotId,
                    String calcVersion, String payload, OffsetDateTime expiresAt) {
        @Override public String toString() { return "Revision[restricted]"; }
    }

    @Insert("""
            INSERT INTO finance_result(owner_id,result_id,revision,provider,snapshot_id,calc_version,payload,expires_at)
            VALUES(#{owner},#{resultId},#{rev},#{provider},#{snapshotId},#{calcVersion},CAST(#{payload} AS jsonb),#{expiresAt})
            """)
    void append(Revision revision);

    @Select("""
            SELECT owner_id,result_id,revision,provider,snapshot_id,calc_version,payload::text,expires_at
            FROM finance_result WHERE owner_id=#{owner} AND result_id=#{resultId} AND revision=#{rev}
                AND provider=#{provider} AND schema_version=1 AND expires_at>clock_timestamp()
            """)
    Optional<Revision> read(String owner, UUID resultId, int rev, String provider);
}
