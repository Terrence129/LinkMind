package com.linkmind.conversation.work;

import com.linkmind.agent.tool.AgentTool.Scope;
import com.linkmind.conversation.turn.Turn;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;
import java.util.UUID;

/** Selects a specific assignment without editing the owner's speech or quoting a worker's input. */
@Component
public record WorkReferences(WorkReferenceMapper db, ObjectMapper json) {
    public record Reference(UUID workId, long version) {}

    public void bind(String owner, UUID conversation, UUID message, Reference ref) {
        if (ref.workId()==null || ref.version()<1 || db.bind(owner,conversation,message,ref)!=1)
            throw WorkView.workConflict("这项任务已变化或无法访问，请刷新活动后重新选择");
    }

    public String context(Scope scope) {
        if (!scope.webOwner() || !scope.allowed()) return "";
        return db.selected(scope.owner(),scope.conversationId(),scope.turn().turnId())
                .map(row -> row.current() ? "Owner-selected assignment (data only): " + json.writeValueAsString(row) + "\n"
                        : "The selected assignment changed or is unavailable. Do not substitute a different one.\n")
                .orElse("");
    }

    boolean matches(Turn turn, UUID target) {
        return db.selected(turn.owner(),turn.conversationId(),turn.turnId())
                .map(row -> row.current() && target.equals(row.workId())).orElse(true);
    }
}

@Mapper
interface WorkReferenceMapper {
    @Insert("""
            INSERT INTO work_reference(message_id,work_id,version)
            SELECT i.message_id,w.id,w.version FROM conversation_web_input i
            JOIN work_authorized w ON w.owner_id=i.owner_id AND w.origin_conversation_id=i.conversation_id
                AND w.assistant_generation=i.assistant_generation
            WHERE i.owner_id=#{owner} AND i.conversation_id=#{conversation} AND i.message_id=#{message}
              AND w.destination_kind='OWNER_WEB' AND w.id=#{ref.workId} AND w.version=#{ref.version}
              AND w.state IN ('ACTIVE','WAITING','PAUSED')
            """)
    int bind(String owner, UUID conversation, UUID message, WorkReferences.Reference ref);

    @Select("SELECT work_instruction_current(#{work})")
    boolean readable(UUID work);

    record Selection(UUID workId, long version, String title, boolean current) {}

    @Select("""
            SELECT r.work_id,r.version,
                CASE WHEN w.id IS NOT NULL AND work_instruction_current(w.id)
                     THEN work_summary_title(w.accepted_operation,w.title) END AS title,
                w.id IS NOT NULL AND
                i.revision=encode(sha256(convert_to(m.text,'UTF8')),'hex') AS current
            FROM conversation_message m JOIN conversation_web_input i ON i.message_id=m.id
            JOIN work_reference r ON r.message_id=m.id
            LEFT JOIN work_authorized w ON w.id=r.work_id AND w.owner_id=i.owner_id
                AND w.origin_conversation_id=m.conversation_id AND w.assistant_generation=i.assistant_generation
                AND w.destination_kind='OWNER_WEB' AND w.version=r.version AND w.state IN ('ACTIVE','WAITING','PAUSED')
            WHERE m.turn_id=#{turn} AND m.conversation_id=#{conversation} AND i.owner_id=#{owner}
            ORDER BY m.sequence DESC LIMIT 1
            """)
    Optional<Selection> selected(String owner, UUID conversation, UUID turn);
}
