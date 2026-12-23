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
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Only a server-rendered proposal can pin delivery authority. Review and dispatch must
 * still match the original Web selection, live projection and current directory grant. */
@Component
record ResultSharing(ResultBindings results, ResultMapper mapper, OriginMapper origins,
                     ObjectMapper json) implements NoticeSharing {
    private enum Action { PREPARE, REVIEW, DISPATCH }

    private Optional<ResultMapper.Binding> selection(String owner, UUID conversation, UUID message) {
        return mapper.selection(owner,conversation,message).filter(c -> c.dataset()==null)
                .flatMap(c -> mapper.bindings(owner,conversation,null,c.resultId(),null).stream()
                        .filter(b -> b.active() && b.rev()==c.rev()).findFirst());
    }

    /** Restrict directory results without exposing any projected text or issuing a grant. */
    @Override public boolean recipient(String owner, UUID conversation, UUID message, UUID target) {
        try {
            var recipient = mapper.audience(owner,target).orElse(null);
            return recipient!=null && selection(owner,conversation,message)
                    .filter(b -> Session.validText(results.share(b,target,false).text(),2000)).isPresent()
                    && mapper.audience(owner,target).filter(recipient::equals).isPresent();
        } catch (ResponseStatusException | IllegalArgumentException denied) {
            return false;
        }
    }

    @Override public Optional<String> prepare(String owner, UUID turn, UUID operation, UUID target, String composition) {
        return Optional.ofNullable(verify(owner,turn,operation,target,"EXACT",null,composition,Action.PREPARE));
    }

    @Override public boolean permits(String owner, UUID turn, UUID operation, UUID target,
                                     String mode, String material, String composition) {
        return verify(owner,turn,operation,target,mode,material,composition,Action.DISPATCH)!=null;
    }

    @Override public boolean visible(String owner, UUID turn, UUID operation, UUID target,
                                     String mode, String material, String composition) {
        return verify(owner,turn,operation,target,mode,material,composition,Action.REVIEW)!=null;
    }

    private String verify(String owner, UUID turn, UUID operation, UUID target,
                          String mode, String material, String composition, Action action) {
        boolean prepare = action==Action.PREPARE;
        boolean write = action!=Action.REVIEW;
        if (!"EXACT".equals(mode) || target==null || (!prepare && !Session.validText(material,2000))
                || (write && !TransactionSynchronizationManager.isActualTransactionActive())) return null;
        try {
            var options = ResultPlan.read(composition);
            if (!options.isObject() || !options.propertyNames().equals(Set.of("kind","auto"))
                    || !"TEXT".equals(options.path("kind").asString(""))
                    || !options.path("auto").isBoolean() || options.get("auto").asBoolean()) return null;
            var proposal = mapper.proposal(owner,turn,operation,target,material,composition).orElse(null);
            if (proposal==null || (prepare && !proposal.proposed()) || (!write && proposal.proposed())) return null;
            var conversation = proposal.conversationId();
            var origin = origins.web(owner,conversation,turn,operation).orElse(null);
            if (origin==null || !proposal.proposed() && !origin.messageId().equals(proposal.sourceMessage())) return null;
            var binding = selection(owner,conversation,origin.messageId()).filter(b -> !turn.equals(b.turnId())).orElse(null);
            var recipient = mapper.audience(owner,target).orElse(null);
            if (binding==null || recipient==null) return null;
            var share = results.share(binding,target,write);
            if (!Session.validText(share.text(),2000) || (!prepare && !share.text().equals(material))
                    || mapper.audience(owner,target).filter(recipient::equals).isEmpty()) return null;
            var digest = Sha256.hex(json.writeValueAsString(List.of("notice",owner,conversation,turn,operation,
                    origin.messageId(),origin.messageRevision(),target,recipient,mode,share.text())));
            if (prepare) mapper.pin(binding,operation,turn,digest,share.generation());
            return mapper.entry(binding,operation).filter(e -> e.turnId().equals(turn) && "succeeded".equals(e.state())
                    && e.rev()==binding.rev() && e.fingerprint().equals(digest)
                    && e.contextHash().equals(share.generation())).map(e -> share.text()).orElse(null);
        } catch (ResponseStatusException | IllegalArgumentException denied) {
            return null;
        }
    }
}
