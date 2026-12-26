package com.linkmind.channel.im;

import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.List;

@Mapper
public interface ImMapper {
    @Select("SELECT card::text FROM im_person WHERE owner=#{owner}::uuid AND enabled")
    String person(String owner);

    @Select("""
        SELECT p.card::text FROM im_person p WHERE p.enabled AND lower(p.username)=lower(#{q})
          AND p.owner<>#{owner}::uuid AND NOT EXISTS (
            SELECT FROM im_contact c WHERE c.owner=p.owner AND c.peer=#{owner}::uuid AND c.blocked)
        """)
    List<String> find(String owner, String q);

    @Insert("""
        INSERT INTO im_profile(owner,kind,name,bio,avatar) VALUES(#{owner}::uuid,#{kind},#{name},#{bio},#{avatar})
        ON CONFLICT(owner,kind) DO UPDATE SET name=excluded.name,bio=excluded.bio,avatar=excluded.avatar
        """)
    void profile(String owner, String kind, String name, String bio, String avatar);

    @Select("""
        SELECT count(pg_notify('linkmind_im',audience.owner::text)) FROM (
            SELECT #{owner}::uuid AS owner
            UNION SELECT owner FROM im_contact WHERE peer=#{owner}::uuid AND status<>'NONE'
            UNION SELECT p.owner FROM im_member m JOIN im_member p USING(room_id) WHERE m.owner=#{owner}::uuid
        ) audience
        """)
    int profileChanged(String owner);

    record ContactRow(String person, String status, String note, String greeting, boolean blocked) {}
    @Select("""
        SELECT p.card::text,c.status,c.note,c.greeting,c.blocked FROM im_contact c JOIN im_person p ON p.owner=c.peer
        WHERE c.owner=#{owner}::uuid AND (c.status<>'NONE' OR c.blocked) ORDER BY c.updated_at DESC
        """)
    List<ContactRow> contacts(String owner);

    // One lock for both endpoints, including concurrent creation when no contact rows exist yet.
    @Select("SELECT true FROM pg_advisory_xact_lock(hashtextextended(#{pair},170))")
    boolean lockPair(String pair);

    record Edge(String status, boolean blocked) {}
    @Select("SELECT status,blocked FROM im_contact WHERE owner=#{owner}::uuid AND peer=#{peer}::uuid")
    Edge edge(String owner, String peer);

    @Insert("""
        INSERT INTO im_contact(owner,peer,status,greeting,blocked) VALUES(#{owner}::uuid,#{peer}::uuid,#{status},#{greeting},#{blocked})
        ON CONFLICT(owner,peer) DO UPDATE SET status=excluded.status,greeting=excluded.greeting,blocked=excluded.blocked,
          note=CASE WHEN excluded.status='NONE' THEN '' ELSE im_contact.note END,updated_at=clock_timestamp()
        """)
    void edgeState(String owner, String peer, String status, String greeting, boolean blocked);

    @Update("UPDATE im_contact SET note=#{note} WHERE owner=#{owner}::uuid AND peer=#{peer}::uuid AND status='FRIEND'")
    int note(String owner, String peer, String note);

    @Select("SELECT count(pg_notify('linkmind_im',#{owner}))")
    int changed(String owner);

    @Select("SELECT count(pg_notify('linkmind_im',owner::text)) FROM im_member WHERE room_id=#{id}::uuid")
    int roomChanged(String id);

    @Select("SELECT id::text FROM im_room WHERE direct_key=#{pair} FOR UPDATE")
    String direct(String pair);

    @Select(value="""
        INSERT INTO im_room(kind,direct_key,title,invite_policy)
        VALUES(#{kind},#{pair},#{title},#{policy}) RETURNING id::text
        """, affectData=true)
    String create(String kind, String pair, String title, String policy);

    @Select("""
        SELECT r.id::text FROM im_room r WHERE r.id=#{id}::uuid
          AND EXISTS(SELECT FROM im_member m WHERE m.room_id=r.id AND m.owner=#{owner}::uuid)
        FOR UPDATE OF r
        """)
    String lock(String owner, String id);

    String ALLOWED = """
        (r.kind='GROUP' OR EXISTS(
            SELECT FROM im_member other JOIN user_account u ON u.id=other.owner AND u.enabled
            JOIN im_contact c ON c.owner=m.owner AND c.peer=other.owner
            JOIN im_contact b ON b.owner=other.owner AND b.peer=m.owner
            WHERE other.room_id=r.id AND other.owner<>m.owner AND c.status='FRIEND' AND b.status='FRIEND'
        ))
        """;
    @Select("SELECT m.role,r.membership_epoch,m.first_seq,r.latest_seq,r.kind, " + """
        m.draft<>'' AND m.draft_epoch IS DISTINCT FROM r.membership_epoch AS draft_requires_review
        FROM im_room r JOIN im_member m ON m.room_id=r.id JOIN user_account u ON u.id=m.owner AND u.enabled
        WHERE r.id=#{id}::uuid AND m.owner=#{owner}::uuid AND (NOT #{writing} OR
        """ + ALLOWED + ")")
    ImService.RoomAccess access(String owner, String id, boolean writing);

    record AddressGrant(long version, long audienceRevision) {}
    @Select("""
        SELECT im_effective_grant(#{sender}::uuid,g.owner,g.version),im_audience_revision(g.room_id,g.owner)
        FROM im_agent_grant g JOIN im_member m USING(room_id,owner)
          JOIN user_account u ON u.id=g.owner AND u.enabled
          WHERE g.room_id=#{room}::uuid AND g.owner=#{owner}::uuid AND g.mode='ACTIVE'
            AND (NOT #{media} OR g.media)
            AND NOT EXISTS (SELECT FROM im_member p WHERE p.room_id=g.room_id AND im_pair_blocked(g.owner,p.owner))
          FOR SHARE OF g
        """)
    AddressGrant activeGrant(String room, String owner, String sender, boolean media);

    @Select("""
        SELECT bool_and(im_try_lock_pair(#{agent}::uuid,owner))
        FROM im_member WHERE room_id=#{room}::uuid
        """)
    boolean lockAudience(String room, String agent);

    record RoomRow(String id, String kind, String peer, String title, String announcement, String policy,
                   String role, int count, long latest, long read, long unread, boolean pinned,
                   boolean muted, String draft, long version, Instant updated, long epoch, boolean canSend,
                   long membershipVersion, long settingsVersion, Long draftEpoch) {}
    @Select("""
        SELECT r.id::text,r.kind,
          (SELECT p.card::text FROM im_member o JOIN im_person p ON p.owner=o.owner
           WHERE r.kind='DIRECT' AND o.room_id=r.id AND o.owner<>m.owner LIMIT 1) AS peer,
          r.title,r.announcement,r.invite_policy,m.role,
          (SELECT count(*) FROM im_member members WHERE members.room_id=r.id) AS members,
          r.latest_seq,m.read_seq,
          CASE WHEN r.latest_seq=m.read_seq THEN 0 ELSE
            (SELECT count(*) FROM im_message x WHERE x.room_id=r.id AND x.seq>m.read_seq AND x.recalled_at IS NULL
                AND x.kind<>'SYSTEM' AND (x.owner<>m.owner OR x.sender_kind='AGENT')) END AS unread,
          m.pinned,m.muted,m.draft,m.draft_version,r.updated_at,r.membership_epoch,
        """ + ALLOWED + """
          AS can_send, m.first_seq AS membership_version, r.settings_version, m.draft_epoch
          FROM im_room r JOIN im_member m ON m.room_id=r.id
          WHERE m.owner=#{owner}::uuid AND (#{id}::uuid IS NULL OR r.id=#{id}::uuid)
          ORDER BY m.pinned DESC,r.updated_at DESC,r.id
        """)
    List<RoomRow> rooms(String owner, String id);

    record MemberRow(String person, String role) {}
    @Select("""
        SELECT p.card::text,m.role FROM im_member m JOIN im_person p ON p.owner=m.owner
        WHERE m.room_id=#{id}::uuid AND EXISTS (
            SELECT FROM im_member x WHERE x.room_id=m.room_id AND x.owner=#{owner}::uuid)
        ORDER BY CASE m.role WHEN 'OWNER' THEN 0 WHEN 'ADMIN' THEN 1 ELSE 2 END,p.username
        """)
    List<MemberRow> members(String owner, String id);

    @Select("""
        SELECT count(*) FROM (
            SELECT c.peer FROM im_contact c JOIN user_account u ON u.id=c.peer AND u.enabled
            WHERE c.owner=#{owner}::uuid AND c.status='FRIEND' AND c.peer=ANY(string_to_array(#{ids},',')::uuid[])
            ORDER BY c.peer FOR SHARE OF c,u
        ) friends
        """)
    int friends(String owner, String ids);

    // Leave/removal and invitation each append a system message under the room lock.
    // Therefore first_seq strictly advances on rejoin and identifies this membership.
    @Insert("""
        INSERT INTO im_member(room_id,owner,role,first_seq,read_seq)
        SELECT r.id,p.owner,#{role},r.latest_seq+1,r.latest_seq FROM im_room r,
          unnest(string_to_array(#{ids},',')::uuid[]) AS p(owner) WHERE r.id=#{id}::uuid
        ON CONFLICT(room_id,owner) DO NOTHING
        """)
    int join(String id, String ids, String role);

    @Select("SELECT invite_policy FROM im_room WHERE id=#{id}::uuid")
    String policy(String id);

    @Select("SELECT count(*) FROM im_member WHERE room_id=#{id}::uuid")
    int size(String id);

    @Select("SELECT role FROM im_member WHERE room_id=#{id}::uuid AND owner=#{peer}::uuid")
    String role(String id, String peer);

    @Update("UPDATE im_member SET role=#{role} WHERE room_id=#{id}::uuid AND owner=#{peer}::uuid")
    void setRole(String id, String peer, String role);

    @Delete("DELETE FROM im_member WHERE room_id=#{id}::uuid AND (#{peer}::uuid IS NULL OR owner=#{peer}::uuid)")
    void leave(String id, String peer);

    @Update("""
        UPDATE im_room SET title=coalesce(#{title},title),announcement=coalesce(#{announcement},announcement),
          membership_epoch=membership_epoch+(coalesce(#{policy},invite_policy)<>invite_policy)::int,
          invite_policy=coalesce(#{policy},invite_policy),settings_version=settings_version+1,
          updated_at=clock_timestamp() WHERE id=#{id}::uuid AND settings_version=#{settingsVersion}
        """)
    int edit(String id, String title, String announcement, String policy, long settingsVersion);

    @Update("UPDATE im_room SET membership_epoch=membership_epoch+1 WHERE id=#{id}::uuid")
    void bumpEpoch(String id);

    @Select(value="""
        UPDATE im_member m SET pinned=coalesce(#{p.pinned},pinned), muted=coalesce(#{p.muted},muted),
          read_seq=greatest(read_seq,least(coalesce(#{p.readSeq},read_seq),r.latest_seq)),
          draft=coalesce(#{p.draft},draft), draft_version=draft_version+(#{p.draft}::text IS NOT NULL)::int,
          draft_epoch=CASE WHEN #{p.draft}::text IS NULL THEN draft_epoch
                           WHEN #{p.draft}='' THEN NULL ELSE #{p.draftEpoch} END
        FROM im_room r WHERE m.room_id=r.id AND m.owner=#{owner}::uuid AND r.id=#{id}::uuid
          AND m.first_seq=#{p.membershipVersion}
          AND (#{p.draft}::text IS NULL OR (m.draft_version=#{p.draftVersion} AND (
            #{p.draft}='' OR
            CASE WHEN #{p.confirmAudience} THEN #{p.draftEpoch}=r.membership_epoch
                 WHEN #{p.draftEpoch}::bigint IS NULL OR #{p.draftEpoch} BETWEEN 1 AND r.membership_epoch-1 THEN true
                 ELSE #{p.draftEpoch}=r.membership_epoch AND (m.draft='' OR m.draft_epoch=r.membership_epoch) END)))
        RETURNING m.draft_version,m.draft_epoch
        """, affectData=true)
    ImService.DraftReceipt preferences(String owner, String id, ImService.Preferences p);
}
