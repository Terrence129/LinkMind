package com.linkmind.channel;

import org.apache.ibatis.annotations.*;

import java.util.List;
import java.util.UUID;

@Mapper
public interface VoiceParts {
    record Part(UUID operation,int part,UUID connection,String thread,String voice,String mode,String hash,
                String source,String digest,String body,String state,String job,String evidence) {}

    @Insert("""
        INSERT INTO channel_voice_part(operation_id,part,connection_id,thread_id,voice,mode,content_hash,source_id,
                                       audio_hash,body) VALUES(#{operation},#{part},#{connection},#{thread},#{voice},
                                       #{mode},#{hash},#{source},#{digest},#{body})
        """)
    void add(Part part);

    @Select("""
        SELECT operation_id,part,connection_id,thread_id,voice,mode,content_hash,source_id,audio_hash,body,state,job_id,evidence::text
        FROM channel_voice_part WHERE operation_id=#{operation} ORDER BY part
        """)
    List<Part> list(UUID operation);

    @Update("""
        UPDATE channel_voice_part SET state='DISPATCHED',started_at=now() WHERE operation_id=#{operation}
        AND part=#{part} AND state='READY'
        """)
    int claim(UUID operation,int part);

    @Update("""
        UPDATE channel_voice_part SET state=CASE WHEN #{state}='DISPATCHED'
            AND started_at<now()-interval '2 minutes' THEN 'UNKNOWN' ELSE #{state} END,
            job_id=coalesce(job_id,#{job}),
            evidence=CASE WHEN (evidence->>'verified')::int > coalesce((CAST(#{evidence} AS jsonb)->>'verified')::int,0)
                THEN evidence ELSE coalesce(CAST(#{evidence} AS jsonb),evidence) END
        WHERE operation_id=#{operation} AND part=#{part} AND state IN ('DISPATCHED','UNKNOWN')
          AND (job_id IS NULL OR CAST(#{job} AS text) IS NULL OR job_id=#{job})
        """)
    int receipt(UUID operation,int part,String state,String job,String evidence);

    @Update("UPDATE channel_voice_part SET state='CANCELLED' WHERE operation_id=#{operation} AND part=#{part} AND state='READY'")
    int cancel(UUID operation, int part);

    @Update("UPDATE channel_voice_part SET state='CANCELLED' WHERE operation_id=#{operation} AND state='READY'")
    void stop(UUID operation);

    @Select("SELECT source_turn_id FROM channel_work_notice WHERE id=#{id}")
    UUID origin(UUID id);
}
