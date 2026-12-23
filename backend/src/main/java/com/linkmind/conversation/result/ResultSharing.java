package com.linkmind.conversation.result;

import com.linkmind.Sha256;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.notice.NoticeSharing;
import com.linkmind.conversation.session.Session;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** A preview grants no delivery. Pin a separate result authorization for one Web proposal.
 * Every review and dispatch must match the original projection and current directory grant. */
@Component
record ResultSharing(ResultBindings results, ResultMapper mapper, OriginMapper origins,
                     ObjectMapper json) implements NoticeSharing {
    @Override public boolean permits(String owner, UUID turn, UUID operation, UUID target,
                                     String mode, String material, String composition) {
        return verify(owner,turn,operation,target,mode,material,composition,true);
    }

    /** Owner-only review may verify an existing pin. It can never create or renew one. */
    @Override public boolean visible(String owner, UUID turn, UUID operation, UUID target,
                                     String mode, String material, String composition) {
        return verify(owner,turn,operation,target,mode,material,composition,false);
    }

    private boolean verify(String owner, UUID turn, UUID operation, UUID target,
                           String mode, String material, String composition, boolean write) {
        if (!"EXACT".equals(mode) || !Session.validText(material,2000) || target==null
                || (write && !TransactionSynchronizationManager.isActualTransactionActive())) return false;
        try {
            var options = ResultPlan.read(composition);
            if (!options.isObject() || !options.propertyNames().equals(Set.of("kind","auto"))
                    || !"TEXT".equals(options.path("kind").asString(""))
                    || !options.path("auto").isBoolean() || options.get("auto").asBoolean()) return false;
            var proposal = mapper.proposal(owner,turn,operation,target,material,composition).orElse(null);
            if (proposal==null || proposal.proposed() && !write) return false;
            var conversation = proposal.conversationId();
            var origin = origins.web(owner,conversation,turn,operation).orElse(null);
            if (origin==null || !proposal.proposed() && !origin.messageId().equals(proposal.sourceMessage())) return false;
            // Quoted or forked messages, private uploads and Worker receipts cannot act as selection.
            var choice = mapper.selection(owner,conversation,origin.messageId()).orElse(null);
            if (choice==null || choice.dataset()!=null) return false;
            var binding = mapper.bindings(owner,conversation,null,choice.resultId(),null).stream()
                    .filter(b -> b.active() && b.rev()==choice.rev() && !turn.equals(b.turnId()))
                    .findFirst().orElse(null);
            var recipient = mapper.audience(owner,target).orElse(null);
            if (binding==null || recipient==null) return false;
            var share = results.share(binding,target,write);
            if (!material.equals(share.text()) || mapper.audience(owner,target).filter(recipient::equals).isEmpty())
                return false;
            var digest = Sha256.hex(json.writeValueAsString(List.of("notice",owner,conversation,turn,operation,
                    origin.messageId(),origin.messageRevision(),target,recipient,mode,material)));
            if (proposal.proposed()) mapper.pin(binding,operation,turn,digest,share.generation());
            return mapper.entry(binding,operation).filter(e -> e.turnId().equals(turn) && "succeeded".equals(e.state())
                    && e.rev()==binding.rev() && e.fingerprint().equals(digest)
                    && e.contextHash().equals(share.generation())).isPresent();
        } catch (ResponseStatusException | IllegalArgumentException denied) {
            return false;
        }
    }
}
