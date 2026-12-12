package com.linkmind.connector.oauth;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.Optional;

@Mapper
public interface ConnectorOAuthMapper {
    record Stored(String reference, String sealed, long version) {}

    @Delete("DELETE FROM connector_oauth WHERE status <> 'ACTIVE' AND expires_at <= now()")
    void cleanup();

    @Insert("""
            INSERT INTO connector_oauth(owner_id,reference,state_hash,status,sealed,expires_at)
            VALUES(#{owner},#{ref},#{hash},'PENDING',#{sealed},now()+interval '10 minutes')
            ON CONFLICT DO NOTHING
            """)
    int pending(@Param("owner") String owner, @Param("ref") String ref, @Param("hash") String hash,
                @Param("sealed") String sealed);

    // The one-use state is consumed before sending any authorization code to the issuer.
    @Select(value = """
            UPDATE connector_oauth SET status='EXCHANGING'
            WHERE owner_id=#{owner} AND state_hash=#{hash} AND status='PENDING' AND expires_at>now()
            RETURNING reference,sealed,version
            """, affectData = true)
    Optional<Stored> claim(@Param("owner") String owner, @Param("hash") String hash);

    @Select("SELECT reference,sealed,version FROM connector_oauth WHERE owner_id=#{owner} AND reference=#{ref} AND status='ACTIVE'")
    Optional<Stored> active(@Param("owner") String owner, @Param("ref") String ref);

    @Update("""
            UPDATE connector_oauth SET status='ACTIVE',sealed=#{sealed},version=version+1
            WHERE owner_id=#{owner} AND reference=#{ref} AND version=#{version}
              AND ((status='EXCHANGING' AND expires_at>now()) OR status='ACTIVE')
            """)
    int save(@Param("owner") String owner, @Param("ref") String ref, @Param("version") long version,
             @Param("sealed") String sealed);

    @Delete("DELETE FROM connector_oauth WHERE owner_id=#{owner} AND reference=#{ref}")
    void revoke(@Param("owner") String owner, @Param("ref") String ref);
}
