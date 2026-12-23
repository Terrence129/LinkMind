package com.linkmind.finance.result;

import com.linkmind.Sha256;
import com.linkmind.channel.ChannelMapper;
import com.linkmind.conversation.result.ResultProvider.ReaderContext;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.finance.data.evidence.Snapshot;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.SourceRights;
import com.linkmind.finance.input.PrivateInputs;
import org.springframework.stereotype.Component;

import java.util.*;

import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** Resolve an approved destination again on each preview and each notice review. No grant is issued here. */
@Component
record CalculationSharing(ChannelMapper channel,SourceRights rights,PrivateInputs inputs,CalculationEvidence documents) {
    record Consent(String epoch,List<String> attributions) {}

    private static IllegalArgumentException denied() { return new IllegalArgumentException("sharing_unavailable"); }

    // Rights policy keys identify the exact directory version without publishing the remote identifiers.
    private String destination(String owner,UUID id) {
        var thread=channel.ownedThread(owner,id).filter(ChannelMapper.Thread::available)
                .filter(t->Set.of("direct","group").contains(t.kind())).orElseThrow(CalculationSharing::denied);
        var c=channel.forThread(owner,id).filter(ChannelMapper.Connection::enabled)
                .filter(route->route.id().equals(thread.connectionId())).orElseThrow(CalculationSharing::denied);
        channel.permissions(owner,c.id()).filter(p->p.version()==c.version() && p.canInitiate())
                .orElseThrow(CalculationSharing::denied);
        var identity=rights.json().writeValueAsString(List.of(c.id(),c.version(),c.accountId(),thread.threadId()));
        return "CHANNEL:"+thread.kind()+":"+id+":"+Sha256.hex(identity);
    }

    Consent authorize(ResultRef ref,ReaderContext reader,List<Snapshot> sources) {
        if (reader.destinationRef()==null || reader.device()!=null || sources.isEmpty() || ref.privacyRef()!=null)
            throw denied();
        boolean notice="share".equals(reader.purpose());
        if (!notice && (!"sharePreview".equals(reader.purpose()) || reader.write())) throw denied();
        var owner=ref.owner();
        var destination=destination(owner,reader.destinationRef());
        var ids=sources.stream().flatMap(s->s.rightsRef().stream()).distinct().sorted().toList();
        if (reader.write()) {
            inputs.lockForResult(owner,ref.conversationId(),ids);
            var refs=sources.stream().flatMap(s->s.members().stream()).distinct().toList();
            documents.lockDocuments(owner,rights.json().writeValueAsString(refs));
        }
        var labels=new TreeSet<String>();
        var grants=rights.db().currentBatch(owner,ids);
        if (grants.size()!=ids.size()) throw denied();
        for (var grant:grants) {
            var policy=rights.policy(grant);
            if (!policy.permits(Purpose.SHARE,destination)) throw denied();
            // A one-time preview alone never permits retention in the review queue or delivery history.
            if (notice && (!policy.permits(Purpose.RETAIN,OWNER_WEB)
                    || !policy.permits(Purpose.RETAIN_DIGEST,OWNER_WEB)
                    || !policy.permits(Purpose.RETAIN_DERIVED,destination))) throw denied();
            var label=policy.attribution();
            if (label.length()>180 || label.codePoints().anyMatch(Character::isISOControl)) throw denied();
            labels.add(label);
        }
        for (var snapshot:sources) {
            var rows=documents.resolve(rights.json(),owner,snapshot.members(),snapshot.asOf(),Purpose.SHARE,destination);
            for (var row:rows)
                if (!snapshot.rightsRef().contains(row.rightsRef()) || !row.quality().verified()
                        || !row.conflicts().isEmpty()) throw denied();
        }
        return new Consent(Sha256.hex(rights.json().writeValueAsString(List.of(destination,ids))),List.copyOf(labels));
    }
}
