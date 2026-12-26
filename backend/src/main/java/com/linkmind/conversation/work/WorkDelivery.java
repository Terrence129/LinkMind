package com.linkmind.conversation.work;

import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.turn.Turn;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Component;
import org.springframework.context.ApplicationEventPublisher;

import java.time.*;
import java.util.Optional;
import java.util.UUID;

/** Runs in the owner/worker transaction. Muting never puts rendered, possibly stale text in an outbox. */
@Component
public record WorkDelivery(WorkDeliveryMapper db, WorkMapper works, ChannelMapper channel, ApplicationEventPublisher events) {
    public boolean quiet(UUID work) {
        return db.window(work).map(Window::recheck).isPresent();
    }

    boolean currentAlarm(UUID alarm) {
        return db.currentAlarm(alarm);
    }

    boolean publish(WorkAccess.Item item, Turn worker, UUID operation, String text) {
        if (item.recurring()) {
            var wake = db.window(item.id()).map(Window::recheck);
            if (wake.isPresent()) {
                if (db.recheck(operation, item.id(), wake.get())>0)
                    events.publishEvent(new WorkWakeups.Deadline(wake.get()));
                return false;
            }
        }
        if (db.reported(item.id(),worker.turnId(),text)) return false;
        works.publish(operation,item.id(),item.version()+1,"RESULT",text);
        if (!item.ownerWeb()) channel.queueWorkNotice(operation,worker.turnId());
        return true;
    }

    /** The dispatch transaction already holds the account's route and origin locks. */
    public boolean repeatedEffect(UUID notice) {
        return db.repeatedEffect(notice);
    }

    record Window(String start, String end, String zone, OffsetDateTime now) {
        OffsetDateTime recheck() {
            var local = now.atZoneSameInstant(ZoneId.of(zone));
            var from = LocalTime.parse(start);
            var to = LocalTime.parse(end);
            // A quiet interval is continuous in real time, including both copies of a repeated hour.
            boolean overnight = from.isAfter(to);
            for (int n = overnight ? -1 : 0; n <= 0; n++) {
                var day = local.toLocalDate().plusDays(n);
                var begins = boundary(day.atTime(from),local.getZone(),false);
                var ends = boundary(day.plusDays(overnight ? 1 : 0).atTime(to),local.getZone(),true);
                if (!now.isBefore(begins) && now.isBefore(ends)) return ends;
            }
            return null;
        }

        private static OffsetDateTime boundary(LocalDateTime time, ZoneId zone, boolean end) {
            var offsets = zone.getRules().getValidOffsets(time);
            if (offsets.isEmpty()) return zone.getRules().getTransition(time).getInstant().atZone(zone).toOffsetDateTime();
            return time.atOffset(end ? offsets.getLast() : offsets.getFirst());
        }
    }
}

@Mapper
interface WorkDeliveryMapper {
    @Select("""
        SELECT p.quiet_start,p.quiet_end,s.zone,now()
        FROM work_trigger_policy p JOIN work_schedule s USING(work_id)
        WHERE p.work_id=#{work} AND p.quiet_start IS NOT NULL
        """)
    Optional<WorkDelivery.Window> window(UUID work);

    // Coalesce repeated muted checks. Keep the independently authorized follow-up deadline.
    @Insert("""
        INSERT INTO work_alarm(id,work_id,due_at,reason,recheck_revision)
        SELECT #{id},s.work_id,#{due},'Quiet time ended. Recheck the current request and sources. Only report still-relevant changes.',s.revision
        FROM work_schedule s JOIN work_trigger_policy p USING(work_id)
        WHERE s.work_id=#{work} AND (p.expires_at IS NULL OR p.expires_at>#{due})
        ON CONFLICT DO NOTHING
        """)
    int recheck(UUID id, UUID work, OffsetDateTime due);

    @Select("""
        SELECT EXISTS (SELECT FROM work_alarm a LEFT JOIN work_schedule s ON s.work_id=a.work_id
            WHERE a.id=#{alarm} AND (a.recheck_revision IS NULL OR
                (s.revision=a.recheck_revision AND work_sources_current(a.work_id))))
        """)
    boolean currentAlarm(UUID alarm);

    // The MAIN lock serializes work reports for the same owner. Never merge private and channel audiences.
    @Select("""
        SELECT EXISTS(
            SELECT FROM delegated_work_input i
            JOIN delegated_work_input prior ON prior.source='channel' AND prior.source_id=i.source_id
            JOIN delegated_work w ON w.id=i.work_id
            JOIN delegated_work other ON other.id=prior.work_id AND w.owner_id=other.owner_id
            JOIN conversation_tool_call op ON op.turn_id=prior.turn_id AND op.state='SUCCEEDED'
            JOIN delegated_work_message d ON d.id=op.operation_id AND d.work_id=other.id AND d.kind='RESULT'
            WHERE i.work_id=#{work} AND i.turn_id=#{turn} AND i.source='channel' AND d.text=#{text}
              AND ((w.destination_kind='OWNER_WEB' AND other.destination_kind='OWNER_WEB'
                    AND w.origin_conversation_id=other.origin_conversation_id)
                OR EXISTS(SELECT FROM channel_work_destination dst JOIN channel_work_notice n
                    ON n.connection_id=dst.connection_id AND n.thread_id=dst.thread_id
                    WHERE dst.work_id=w.id AND n.work_message_id=d.id AND n.state IN ('QUEUED','DISPATCHED','UNKNOWN','ACCEPTED'))))
        """)
    boolean reported(UUID work, UUID turn, String text);

    // The same incoming event can advance independent goals. Only suppress the same concrete outbound action.
    @Select("""
        SELECT EXISTS(
            SELECT FROM conversation_notice n
            JOIN delegated_work_input i ON i.source='channel' AND i.work_id=n.work_id AND i.turn_id=n.source_turn
            JOIN delegated_work_input j ON j.source='channel' AND j.source_id=i.source_id
            JOIN conversation_notice sent ON sent.work_id=j.work_id AND sent.source_turn=j.turn_id
            WHERE n.id=#{notice} AND sent.id<>n.id AND sent.owner_id=n.owner_id
              AND sent.connection_id=n.connection_id AND sent.account_id=n.account_id AND sent.target=n.target
              AND sent.material=n.material AND sent.state IN ('DISPATCHED','ACCEPTED','UNKNOWN')
              AND (sent.composition-'auto'-'reportToOrigin'-'preview'-'evidence'-'voiceCheckUntil')
                    =(n.composition-'auto'-'reportToOrigin'-'preview'-'evidence'-'voiceCheckUntil'))
        """)
    boolean repeatedEffect(UUID notice);
}
