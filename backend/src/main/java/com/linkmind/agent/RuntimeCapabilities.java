package com.linkmind.agent;

import com.linkmind.agent.ToolDispatcher.Policy;
import com.linkmind.channel.WechatTools;
import com.linkmind.conversation.AgentProfile;
import com.linkmind.conversation.LocalReadRegistry;
import com.linkmind.conversation.ConversationStore;
import com.linkmind.conversation.ConversationStore.ToolProgress;
import com.linkmind.conversation.MemoryTools;
import com.linkmind.conversation.WorkTools;
import com.linkmind.memory.draft.AudienceDraft;
import com.linkmind.conversation.NoticeTools;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.JsonNode;

@Configuration(proxyBeanMethods = false)
class RuntimeCapabilities {
    @Bean ToolCapability localQueries(ConversationStore store, LocalReadRegistry reads) {
        return new ToolCapability(reads::contains, Policy.READ, (work,step,call,budget,stop) ->
                store.executeRead(work,step,call.proposal().id(),call.raw(),() -> stop == null ? budget.stopped() : stop));
    }

    @Bean ToolCapability profile(ConversationStore store) {
        return new ToolCapability(AgentProfile.TOOL_NAME::equals, Policy.READ, (work,step,call,budget,stop) ->
                store.readAgentProfile(work,step,call.proposal().id(),call.raw(),() -> stop == null ? budget.stopped() : stop));
    }

    @Bean ToolCapability passage(ConversationStore store) {
        return new ToolCapability(ConversationStore.VERBATIM_TOOL::equals, Policy.DIRECT, (work,step,call,budget,stop) ->
                store.deliverPassage(work,step,call.proposal().id(),call.raw(),() -> stop == null ? budget.stopped() : stop));
    }

    @Bean ToolCapability notices(ConversationStore store) {
        return new ToolCapability(NoticeTools.PROPOSE::equals, Policy.ALONE, (work,step,call,budget,stop) ->
                store.proposeNotice(work,step,call.proposal().id(),call.raw(),() -> stop == null ? budget.stopped() : stop));
    }

    @Bean ToolCapability decisions(ConversationStore store) {
        return new ToolCapability(WechatTools.DECIDE::equals, Policy.CLOSE, (work,step,call,budget,stop) ->
                store.decideWechat(work,step,call.proposal().id(),call.raw(),stop == null ? budget.stopped() : stop));
    }

    @Bean ToolCapability assignments(ConversationStore store, WorkTools tasks) {
        return new ToolCapability(tasks::contains, name -> tasks.closesTurn(name) ? Policy.CLOSE
                : tasks.readOnly(name) ? Policy.READ : Policy.WRITE, (work,step,call,budget,stop) ->
                store.executeWorkTool(work,step,call.proposal().id(),call.raw(),stop == null ? budget.stopped() : stop), null);
    }

    @Bean ToolCapability draftCommands(ConversationStore store, AudienceDraft drafts) {
        return new ToolCapability(drafts::handles, Policy.WRITE, (work,step,call,budget,stop) -> {
            String id = call.proposal().id();
            ToolProgress progress = store.beginDraft(work,step,id,stop == null ? budget.stopped() : stop);
            if (!progress.state().equals("DISPATCHED")) return progress;
            JsonNode result = drafts.execute(call.proposal().name(),work,step,call.raw(),budget.remaining(),budget::account);
            return store.finishDraft(work,step,id,result);
        });
    }

    @Bean ToolCapability forgetCommands(ConversationStore store) {
        return new ToolCapability("memory_forget"::equals, name -> Policy.WRITE, this.memoryHandler(store),
                (work,step,calls,budget) -> store.executeForgetBatch(work,step,calls.stream()
                        .map(c -> new ConversationStore.ForgetCall(c.proposal().id(),c.raw())).toList(),budget::stopped));
    }

    @Bean ToolCapability memoryCommands(ConversationStore store, MemoryTools memory) {
        return new ToolCapability(name -> memory.handles(name) && !"memory_forget".equals(name),
                name -> MemoryTools.READS.contains(name) ? Policy.READ : switch (name) {
                    case "memory_import", "memory_import_stop" -> Policy.ALONE;
                    default -> Policy.WRITE;
                }, memoryHandler(store), null);
    }

    private ToolCapability.Handler memoryHandler(ConversationStore store) {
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
