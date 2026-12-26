package com.linkmind.channel.im.agents;

import org.apache.ibatis.annotations.*;

import java.time.Instant;
import java.util.*;

import static com.linkmind.channel.im.agents.Delegation.*;

@Mapper
interface DelegationMapper {
    record Stored(UUID id,UUID episode,UUID room,UUID initiator,UUID peer,String goal,String scope,
                  State state,long version,String progress,String result,Instant start,Instant end,
                  boolean a,boolean b,Instant expires,Instant updated,String hash,String action,
                  long mine,long other) {
        Task view() {
            List<UUID> confirmed=new ArrayList<>();
            if (a) confirmed.add(initiator);
            if (b) confirmed.add(peer);
            // Historic event digests still refer to the original stored wording.
            String description=switch(action) {
                case "SUBMIT" -> "等待受邀方接受";
                case "REJECT" -> "受邀方已拒绝协作";
                case "ACCEPT" -> state==State.WORKING ? "受邀方已接受协作，等待方案" : progress;
                default -> progress;
            };
            return new Task(id,episode,room,initiator,peer,goal,scope,state,version,description,result,
                    start,end,List.copyOf(confirmed),expires,updated,action,other>0,mine,other);
        }
    }

    String SELECT="""
        SELECT id,episode,room_id,initiator,peer,goal,scope,state,version,progress,result,start_at,end_at,
            initiator_confirmed,peer_confirmed,expires_at,updated_at,request_hash,action,
            mine.grant_version,coalesce(im_effective_grant(mine.owner,other.owner,other.grant_version),0)
        FROM im_delegation d JOIN im_task_access mine ON mine.task_id=d.id AND mine.owner=#{owner}
        LEFT JOIN im_task_access other ON other.task_id=d.id AND other.owner<>mine.owner
            AND NOT im_pair_blocked(mine.owner,other.owner)
        WHERE d.room_id=#{room} AND #{owner} IN (d.initiator,d.peer)
        """;

    @Select(SELECT+" AND d.id=#{id} FOR UPDATE OF d")
    Stored lock(UUID owner,UUID room,UUID id);

    @Select(SELECT+" ORDER BY state IN ('SUBMITTED','WORKING','INPUT_REQUIRED') DESC, updated_at DESC LIMIT 100")
    List<Stored> tasks(UUID owner,UUID room);

    @Select(SELECT+"""
        AND other.owner IS NOT NULL
          AND EXISTS (SELECT FROM im_agent_grant p WHERE p.room_id=d.room_id AND p.owner=other.owner AND p.mode='ACTIVE')
          AND updated_at >= (SELECT granted_at FROM im_agent_grant WHERE room_id=#{room} AND owner=#{owner} AND mode='ACTIVE')
        ORDER BY updated_at DESC LIMIT 12
        """)
    List<Stored> forAgent(UUID owner,UUID room);

    @Select("""
        SELECT row_to_json(e)::text FROM im_delegation_event e JOIN im_delegation t ON t.id=e.task_id
        JOIN im_task_access mine ON mine.task_id=t.id AND mine.owner=#{owner}
        WHERE e.task_id=#{id} AND t.room_id=#{room} AND #{owner} IN (t.initiator,t.peer) AND e.version>#{after}
        ORDER BY e.version LIMIT 100
        """)
    List<String> events(UUID owner,UUID room,UUID id,long after);

    @Insert("""
        INSERT INTO im_delegation(id,room_id,initiator,peer,request_hash,goal,scope,version,state,progress,
            start_at,end_at,expires_at,actor,action)
        VALUES(#{c.id},#{room},#{owner},#{c.peer},#{hash},#{c.goal},#{c.scope},1,'SUBMITTED','等待受邀方接受',
            #{c.startAt},#{c.endAt},#{c.expiresAt},#{owner},'SUBMIT') ON CONFLICT(id) DO NOTHING
        """)
    int submit(UUID owner,UUID room,Create c,String hash);

    @Update("""
        UPDATE im_delegation SET version=version+1, state=#{t.state}, progress=#{t.progress}, result=#{t.result},
            start_at=#{t.startAt},end_at=#{t.endAt},initiator_confirmed=#{a},peer_confirmed=#{b},
            episode=CASE WHEN state='COMPLETED' THEN gen_random_uuid() ELSE episode END,
            updated_at=clock_timestamp(),actor=#{owner},action=#{action}
        WHERE id=#{task.id} AND version=#{task.version} AND #{owner} IN (initiator,peer)
          AND (expires_at>clock_timestamp() OR (state='COMPLETED' AND #{action}='CANCEL'))
          AND (state='COMPLETED' OR start_at IS NULL OR start_at>clock_timestamp())
          AND (#{t.startAt}::timestamptz IS NULL OR #{t.startAt}>clock_timestamp())
        """)
    int apply(UUID owner,Task task,Action action,Transition t,boolean a,boolean b);

    @Insert("""
        INSERT INTO im_free_window(task_id,owner,minutes,windows)
        VALUES(#{id},#{owner},#{minutes},#{windows}::jsonb) ON CONFLICT(task_id,owner)
        DO UPDATE SET minutes=excluded.minutes,windows=excluded.windows
        """)
    void window(UUID id,UUID owner,int minutes,String windows);

    @Delete("DELETE FROM im_free_window WHERE task_id=#{id}")
    void forgetWindows(UUID id);

    @Select("SELECT jsonb_build_object('minutes',minutes,'windows',windows)::text FROM im_free_window WHERE task_id=#{id} AND owner=#{owner}")
    String windowFor(UUID id,UUID owner);

    // Mark expired before projection too. No dependence on scheduler timing for acceptance or permission.
    @Update("""
        WITH expired AS (
            SELECT id FROM im_delegation WHERE state IN ('SUBMITTED','WORKING','INPUT_REQUIRED')
              AND least(expires_at,start_at)<=statement_timestamp()
              AND (#{room}::uuid IS NULL OR room_id=#{room})
            ORDER BY expires_at LIMIT 200 FOR UPDATE SKIP LOCKED
        )
        UPDATE im_delegation SET state='EXPIRED',version=version+1,action='EXPIRED',actor=NULL,
            progress='提议已过期',result=NULL,initiator_confirmed=false,peer_confirmed=false,updated_at=clock_timestamp()
        WHERE id IN (SELECT id FROM expired)
        """)
    int expire(UUID room);

    @Select("SELECT clock_timestamp()")
    Instant now();
}
