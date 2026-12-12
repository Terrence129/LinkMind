package com.linkmind.agent;

import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.channel.WechatTools;
import com.linkmind.conversation.LocalToolRegistry;
import com.linkmind.conversation.LocalReadTool;
import com.linkmind.conversation.WorkService;
import com.linkmind.conversation.MemoryOperations;
import com.linkmind.conversation.ConversationStore;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.MemoryTools;
import com.linkmind.conversation.WorkTools;
import com.linkmind.memory.draft.AudienceDraft;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;

@Configuration(proxyBeanMethods = false)
class RuntimeCapabilities {
    @Bean ToolCapability localTools(ConversationStore store, LocalToolRegistry tools) {
        return new ToolCapability(tools::contains,
                name -> tools.get(name) instanceof LocalReadTool ? Policy.READ : Policy.ALONE,
                (work, step, call, budget, stop) -> store.executeLocal(work, step, call.proposal(), call.raw(),
                        () -> stop == null ? budget.stopped() : stop), null);
    }

    @Bean ToolCapability passage(MemoryOperations operations) {
        return ToolCapability.local(ConversationStore.VERBATIM_TOOL::equals, name -> Policy.DIRECT, operations::deliverPassage);
    }

    @Bean ToolCapability decisions(ConversationStore store) {
        return ToolCapability.local(WechatTools.DECIDE::equals, name -> Policy.CLOSE, store::decideWechat);
    }

    @Bean ToolCapability assignments(WorkService service, WorkTools tasks) {
        return ToolCapability.local(tasks::contains, name -> tasks.closesTurn(name) ? Policy.CLOSE
                : tasks.readOnly(name) ? Policy.READ : Policy.WRITE, service::executeWorkTool);
    }

    @Bean ToolCapability draftCommands(MemoryOperations store, AudienceDraft drafts) {
        return new ToolCapability(drafts::handles, Policy.WRITE, (work,step,call,budget,stop) -> {
            String id = call.proposal().id();
            ToolProgress progress = store.beginDraft(work,step,id,stop == null ? budget.stopped() : stop);
            if (!progress.state().equals("DISPATCHED")) return progress;
            JsonNode result = drafts.execute(call.proposal().name(),work,step,call.raw(),budget.remaining(),budget::account);
            return store.finishDraft(work,step,id,result);
        });
    }

    @Bean ToolCapability forgetCommands(MemoryOperations store) {
        return new ToolCapability("memory_forget"::equals, name -> Policy.WRITE, this.memoryHandler(store),
                (work,step,calls,budget) -> store.executeForgetBatch(work,step,calls.stream()
                        .map(c -> new MemoryOperations.ForgetCall(c.proposal().id(),c.raw())).toList(),budget::stopped));
    }

    @Bean ToolCapability memoryCommands(MemoryOperations store, MemoryTools memory) {
        return new ToolCapability(name -> memory.handles(name) && !"memory_forget".equals(name),
                name -> MemoryTools.READS.contains(name) ? Policy.READ : switch (name) {
                    case "memory_import", "memory_import_stop" -> Policy.ALONE;
                    default -> Policy.WRITE;
                }, memoryHandler(store), null);
    }

    private ToolCapability.Handler memoryHandler(MemoryOperations store) {
        return (work,step,call,budget,stop) -> {
            try {
                return store.executeMemory(work,step,call.proposal().id(),call.raw(),() -> stop == null ? budget.stopped() : stop);
            } catch (org.springframework.dao.DataAccessException failure) {
                if (!MemoryTools.READS.contains(call.proposal().name())) throw failure;
                return store.failedMemoryRead(work,call.proposal().id());
            }
        };
    }

    @Bean ToolCapability sources(ConversationStore store) {
        return new ToolCapability(ConversationStore.SOURCE_TOOL::equals, Policy.PARALLEL, (work,step,call,budget,stop) -> {
            String id = call.proposal().id();
            String ref = call.raw().isObject() && call.raw().size()==1 ? call.raw().path("messageId").asString(null) : null;
            var source = store.resolveSource(step,ref);
            var dispatch = store.authorizeTool(work,step,id,source.isPresent(),stop == null ? budget.stopped() : stop);
            return dispatch.tool()==null ? dispatch.progress() : store.readSource(work,step,id,source.orElseThrow());
        });
    }
}
