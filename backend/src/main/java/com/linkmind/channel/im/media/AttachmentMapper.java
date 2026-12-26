package com.linkmind.channel.im.media;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.UUID;

@Mapper
interface AttachmentMapper {
    String INFO = "SELECT f.id::text, f.name, f.mime, f.bytes, f.thumbnail IS NOT NULL AS thumbnail FROM im_attachment f ";
    String VISIBLE = """
        EXISTS (SELECT FROM im_message_media a
                JOIN im_message m ON m.id=a.message_id
                JOIN im_member p ON p.room_id=m.room_id
                WHERE a.attachment_id=f.id AND p.owner=#{owner}
                AND m.seq>=p.first_seq AND m.recalled_at IS NULL
        """;

    // Consume once under the sending transaction. im_first_attachment marks it bound on publication.
    // Lock exclusively so two rooms cannot both publish the same staged upload.
    @Select(INFO + """
        WHERE f.id=#{id} AND f.owner=#{owner} AND NOT f.bound AND f.generated=#{generated}
          AND f.staged_room IS NOT DISTINCT FROM #{room}::uuid AND f.staged_epoch IS NOT DISTINCT FROM #{epoch}::bigint
          AND f.created_at>clock_timestamp()-interval '1 day'
        FOR UPDATE
        """)
    ImMedia.Descriptor owned(UUID owner, UUID id, UUID room, Long epoch, boolean generated);

    @Select(INFO + """
        WHERE f.id=#{id} AND (
          (f.owner=#{owner} AND f.created_at>now()-interval '1 day'
            AND NOT f.bound AND (f.generated OR EXISTS (
                SELECT FROM im_member m JOIN im_room r ON r.id=m.room_id WHERE m.owner=f.owner
                  AND r.id=f.staged_room AND r.membership_epoch=f.staged_epoch)))
            OR
        """ + VISIBLE + "))")
    ImMedia.Descriptor visible(UUID owner, UUID id);

    @Select(INFO + "WHERE f.id=#{id} AND " + VISIBLE + "AND m.id=#{message})")
    ImMedia.Descriptor attached(UUID owner, UUID message, UUID id);

    @Select("<script>" + INFO + """
        WHERE f.id IN
        <foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>
        </script>
        """)
    List<ImMedia.Descriptor> describe(List<UUID> ids);

    record Chunk(byte[] data) {}

    @Select("SELECT data FROM im_attachment_part WHERE id=#{id} AND part=#{part}")
    Chunk part(UUID id, int part);

    @Select("SELECT thumbnail FROM im_attachment WHERE id=#{id}")
    Chunk thumbnail(UUID id);

    @Insert("""
        INSERT INTO im_attachment(id,owner,name,mime,bytes,thumbnail,staged_room,staged_epoch,generated)
        VALUES (#{id},#{owner},#{name},#{mime},#{bytes},#{thumb},#{room},#{epoch},#{generated})
        """)
    void save(UUID id, UUID owner, String name, String mime, long bytes, byte[] thumb, UUID room, Long epoch, boolean generated);

    @Insert("INSERT INTO im_attachment_part(id,part,data) VALUES (#{id},#{part},#{data})")
    void append(UUID id, int part, byte[] data);

    @Delete("""
        DELETE FROM im_attachment WHERE id IN (
          SELECT f.id FROM im_attachment f WHERE created_at < now()-interval '1 day'
            AND NOT f.bound
          ORDER BY created_at LIMIT 8 FOR UPDATE SKIP LOCKED
        )
        """)
    int discardAbandoned();
}
