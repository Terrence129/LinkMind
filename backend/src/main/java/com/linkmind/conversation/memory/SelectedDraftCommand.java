package com.linkmind.conversation.memory;

import com.linkmind.agent.ExecutionBudget;
import com.linkmind.agent.ReplyCommand;
import com.linkmind.conversation.turn.Turn.Step;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.model.ModelFailure;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Only a trusted UI selection can request this command. Model output alone cannot select a reader. */
@Component
record SelectedDraftCommand(MemoryOperations store, AudienceDraft drafts, ObjectMapper json) implements ReplyCommand {
    @Override
    public String finish(Turn work, Step step, ExecutionBudget budget) {
        if (step.definitions().stream().noneMatch(d -> d.name().equals("compose_draft"))) return "STOP";
        var selected = drafts.selection(work, step);
        if (selected.isEmpty()) return "STOP";
        var source = selected.get();
        var call = store.admitSelectedDraft(work, step, source.messageId(), source.id());
        if (call.isEmpty()) return "STOP";
        var admitted = store.beginDraft(work, step, call.get(), budget.stopped());
        if (!"DISPATCHED".equals(admitted.state())) return "DRAFT_UNAVAILABLE";
        var args = json.createObjectNode().put("audienceId", source.id().toString())
                .put("targetDate", java.time.LocalDate.now().toString());
        args.putArray("itemIds");
        ObjectNode receipt;
        try {
            receipt = drafts.execute("compose_draft", work, step, args, budget.remaining(), budget::account);
        } catch (ModelFailure failure) {
            receipt = json.createObjectNode().put("error", failure.getMessage());
        }
        receipt.put("requestedBy", "user_selection");
        var settled = store.finishDraft(work, step, call.get(), receipt);
        return "SUCCEEDED".equals(settled.state()) ? "STOP" : "DRAFT_UNAVAILABLE";
    }

}
