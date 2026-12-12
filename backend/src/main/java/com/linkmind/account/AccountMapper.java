package com.linkmind.account;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;
import java.util.Set;
import java.util.UUID;

@Mapper
interface AccountMapper {
    record Credentials(String owner, String username, String role, long version, String hash) {
        @Override public String toString() { return "Credentials[redacted]"; }
    }
    record Member(String owner, String username, boolean enabled) {}

    @Select("""
            SELECT id::text, username, role, session_version, password_hash
            FROM user_account WHERE lower(username)=lower(#{username}) AND enabled
            """)
    Credentials find(String username);

    @Select(value = """
            INSERT INTO user_account(username, password_hash) VALUES(#{username}, #{hash})
            ON CONFLICT DO NOTHING RETURNING id::text, username, role, session_version, password_hash
            """, affectData = true)
    Credentials register(String username, String hash);

    @Select("SELECT to_regclass('user_account') IS NOT NULL")
    boolean installed();

    @Select("SELECT id::text FROM user_account WHERE enabled")
    Set<String> owners();

    @Select("SELECT EXISTS(SELECT FROM user_account WHERE id=#{owner} AND enabled)")
    boolean active(UUID owner);

    @Select("""
            SELECT EXISTS(SELECT FROM user_account WHERE id=CAST(#{owner} AS uuid) AND enabled
                AND session_version=#{version} AND role=#{role})
            """)
    boolean current(String owner, long version, String role);

    @Update("""
            UPDATE user_account SET password_hash=#{hash}, recovery_hash=NULL, session_version=session_version+1
            WHERE id=CAST(#{owner} AS uuid) AND session_version=#{version} AND enabled
            """)
    int change(String owner, long version, String hash);

    @Update("""
            UPDATE user_account SET recovery_hash=#{hash}
            WHERE id=CAST(#{owner} AS uuid) AND session_version=#{version} AND enabled
            """)
    int saveRecovery(String owner, long version, String hash);

    @Update("""
            UPDATE user_account SET password_hash=#{hash}, recovery_hash=NULL, session_version=session_version+1
            WHERE lower(username)=lower(#{username}) AND recovery_hash=#{recoveryHash} AND enabled
            """)
    int recover(String username, String recoveryHash, String hash);

    @Select("SELECT id::text, username, enabled FROM user_account WHERE role='USER' ORDER BY created_at DESC")
    List<Member> members();

    @Update("""
            UPDATE user_account SET enabled=#{enabled}, session_version=session_version+1
            WHERE id=CAST(#{owner} AS uuid) AND role='USER' AND enabled<>#{enabled}
            """)
    int setEnabled(String owner, boolean enabled);
}
