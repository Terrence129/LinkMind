package com.linkmind.channel.im.agents;

import org.apache.ibatis.annotations.*;
import java.util.List;
import java.util.UUID;

@Mapper
interface AgentWorkMapper {
    record Choice(UUID id,String title,long version) {}
    record Event(UUID subscription,UUID id,UUID task,UUID owner,UUID peer,UUID work,long version,long workVersion,String state) {}

    // Use exactly the same eligibility at list, binding and dequeue. A fixed
    // reminder cannot acquire a worker by receiving an IM status update.
    String ELIGIBLE="""
        FROM work_authorized w WHERE w.owner_id=#{owner}::text
          AND w.destination_kind='OWNER_WEB' AND w.scope_grant_id IS NULL AND w.state='WAITING' AND w.question IS NULL
          AND NOT EXISTS(SELECT FROM finance_followup f WHERE f.work_id=w.id AND f.owner_id=w.owner_id)
          AND NOT EXISTS(SELECT FROM work_schedule s WHERE s.work_id=w.id AND s.fixed_text IS NOT NULL)
          AND work_sources_current(w.id)
        """;

    @Select("SELECT w.id,work_safe_title(w.accepted_operation,w.title) AS title,w.version " + ELIGIBLE
            + " ORDER BY w.updated_at DESC,w.id LIMIT 100")
    List<Choice> choices(UUID owner);

    @Select("SELECT EXISTS(SELECT " + ELIGIBLE + " AND w.id=#{work} AND w.version=#{version})")
    boolean eligible(UUID owner,UUID work,long version);

    @Select("SELECT w.id " + ELIGIBLE + """
          AND EXISTS(SELECT FROM im_work_current s WHERE s.owner=#{owner} AND s.task_id=#{task}
                     AND s.event_id IS NULL AND s.work_id=w.id AND w.version=s.work_version)
        """)
    UUID selected(UUID owner,UUID task);

    @Select("SELECT selection_version FROM im_task_access WHERE owner=#{owner} AND task_id=#{task}")
    long selectionVersion(UUID owner,UUID task);

    @Update("""
        UPDATE im_delegation_member SET selection_version=selection_version+1
        WHERE owner=#{owner} AND task_id=#{task} AND selection_version=#{version}
        """)
    int advance(UUID owner,UUID task,long version);

    @Update("""
        UPDATE im_work_subscription SET stopped_at=clock_timestamp()
        WHERE owner=#{owner} AND task_id=#{task} AND event_id IS NULL AND stopped_at IS NULL
        """)
    void stop(UUID owner,UUID task);

    @Insert("""
        INSERT INTO im_work_subscription(owner,task_id,after_version,grant_version,peer_grant_version,work_id,work_version)
        VALUES(#{owner},#{task},#{version},#{mine},#{peer},#{work},#{workVersion})
        """)
    void subscribe(UUID owner,UUID task,long version,long mine,long peer,UUID work,long workVersion);

    // Only the latest revision is actionable, even if this process was down across several changes.
    @Select("""
        SELECT s.id,e.id AS event,s.task_id,s.owner,CASE WHEN d.initiator=s.owner THEN d.peer ELSE d.initiator END,
               s.work_id,e.version,s.work_version,e.state
        FROM im_work_subscription s JOIN im_delegation d ON d.id=s.task_id
        JOIN im_room r ON r.id=d.room_id
        JOIN im_agent_grant a ON a.room_id=d.room_id AND a.owner=d.initiator
        JOIN im_agent_grant b ON b.room_id=d.room_id AND b.owner=d.peer
        JOIN im_delegation_event e ON e.task_id=d.id AND e.version=d.version
        WHERE s.stopped_at IS NULL AND s.event_id IS NULL AND d.version>s.after_version
          AND d.state IN ('INPUT_REQUIRED','COMPLETED','FAILED','REJECTED','EXPIRED','CANCELED')
        ORDER BY e.at,s.id LIMIT 1 FOR UPDATE OF r,d,a,b,s SKIP LOCKED
        """)
    Event take();

    @Update("""
        UPDATE im_work_subscription s SET event_id=#{id} WHERE s.id=#{subscription} AND s.event_id IS NULL
        AND EXISTS(SELECT FROM im_work_current x WHERE x.id=s.id AND x.task_version=#{version})
        """)
    int deliver(Event event);

    // The worker already owns conversation locks. Never wait for a task held by
    // a room transaction which may in turn need those conversation locks.
    @Select("""
        SELECT NOT EXISTS(
            SELECT FROM delegated_work_input i WHERE i.turn_id=#{turn} AND i.source='a2a'
            AND NOT EXISTS (
                SELECT FROM im_work_subscription s JOIN im_delegation_event e ON e.id=s.event_id
                JOIN im_delegation d ON d.id=s.task_id AND d.id=e.task_id
                JOIN im_agent_grant a ON a.room_id=d.room_id AND a.owner=d.initiator
                JOIN im_agent_grant b ON b.room_id=d.room_id AND b.owner=d.peer
                WHERE s.work_id=i.work_id AND e.id::text=i.source_id AND s.owner::text=#{owner}
                  AND im_try_lock_pair(d.initiator,d.peer)
                FOR SHARE OF d,a,b,s SKIP LOCKED))
        """)
    boolean reserveInput(UUID turn,String owner);

    @Select("""
        SELECT NOT EXISTS(
            SELECT FROM delegated_work_input i WHERE i.turn_id=#{turn} AND i.source='a2a'
            AND NOT EXISTS (
                SELECT FROM im_work_current s JOIN im_delegation_event e ON e.id=s.event_id
                WHERE s.work_id=i.work_id AND e.id::text=i.source_id AND s.task_id=e.task_id AND s.task_version=e.version
                  AND s.owner::text=#{owner}))
        """)
    boolean current(UUID turn,String owner);
}
