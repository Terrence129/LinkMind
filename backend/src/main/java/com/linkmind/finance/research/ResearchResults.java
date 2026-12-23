package com.linkmind.finance.research;

import com.linkmind.Sha256;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.result.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.research.Research.Rev;
import com.linkmind.finance.research.ResearchArchive.Page;
import com.linkmind.finance.result.FinanceResult;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static org.springframework.http.HttpStatus.*;

/** The result contains only references and a validated arrangement. Rebuild values on each authorized read. */
@Service
record ResearchResults(ResearchArchive archive, ResearchMapper db, FinanceResult stored, ObjectMapper json,
                       ResearchSharing sharing)
        implements ResultProvider {
    private static final String VERSION = "research/1";
    private static final Set<String> OUTPUT = Set.of("copy","print","export","speech");
    record Target(Rev rev, Integer conflictAfter, Integer reviewFrom) {}
    private record Binding(UUID conversation, Research.Result result, Integer conflictAfter, Integer reviewFrom, JsonNode plan) {}
    private record Read(Binding binding, Page page, Page prior, Access grant, Purpose purpose,
                        ResearchSharing.Disclosure disclosure) {}

    public String name() { return Research.Result.PROVIDER; }

    private static ResponseStatusException missing() { return new ResponseStatusException(NOT_FOUND); }

    Optional<Rev> resolve(Origin origin, ResultLink.Selection selection) {
        var ref = new ResultRef(origin.owner(),origin.conversationId(),selection.resultId(),selection.rev(),null);
        return read(ref,new ReaderContext("display",null,null,false)).map(r -> r.page().revision());
    }

    void append(Origin origin, UUID resultId, Target target, String proposal) {
        var rev = target.rev();
        var page = archive.open(origin,rev.researchId(),rev.rev(),null).orElseThrow(ResearchResults::missing);
        var prior = target.reviewFrom() == null ? null : archive.open(origin,rev.researchId(),
                target.reviewFrom(),null).orElseThrow(ResearchResults::missing);
        var result = new Research.Result(rev,page.claims().stream().map(Claim::id).toList());
        var expires = OffsetDateTime.now(ZoneOffset.UTC).plusYears(1);
        JsonNode plan = null;
        if (proposal != null) {
            // Only coordinates and allowed schema fields matter to the binder. The final link comes from V.
            var link = new ResultLink(null,null,origin.turnId(),resultId,1,1,1,"base",true,0,null,expires,expires);
            var shape = ResearchPresentation.project(page,prior,link,false,target.conflictAfter(),Set.of(),null);
            plan = ResultPlan.bind(proposal,shape);
        }
        var payload = new Binding(origin.conversationId(),result,target.conflictAfter(),target.reviewFrom(),plan);
        stored.append(new FinanceResult.Revision(origin.owner(),resultId,1,name(),null,VERSION,
                json.writeValueAsString(payload),expires));
    }

    // V persists the creation grant as the lifetime of the reference. A read lease must also end
    // with the first document or draft currently being displayed. Later reads rebuild the visible subset.
    private static OffsetDateTime limit(OffsetDateTime until, Page page) {
        if (page==null) return until;
        var expiry = until.toInstant();
        if (page.head().draftUntil()!=null && page.head().draftUntil().isBefore(expiry))
            expiry = page.head().draftUntil();
        for (var fact : page.checked().facts().values())
            if (fact.expiresAt().isBefore(expiry)) expiry = fact.expiresAt();
        return expiry.atOffset(ZoneOffset.UTC);
    }

    private Optional<Read> read(ResultRef ref, ReaderContext reader) {
        boolean delivery = reader.purpose().equals("share");
        boolean recipient = delivery || reader.purpose().equals("sharePreview");
        if (ref.privacyRef() != null || recipient != (reader.destinationRef() != null)
                || recipient && (reader.device()!=null || !delivery && reader.write())) return Optional.empty();
        var purpose = OUTPUT.contains(reader.purpose()) ? Purpose.EXPORT : Purpose.DISPLAY;
        if (!recipient && purpose == Purpose.DISPLAY && !Set.of("display","evidence","save","deleteResearch").contains(reader.purpose()))
            return Optional.empty();
        var data = stored.read(ref.owner(),ref.resultId(),ref.rev(),name()).filter(r -> VERSION.equals(r.calcVersion()));
        if (data.isEmpty()) return Optional.empty();
        var binding = json.readValue(data.get().payload(),Binding.class);
        if (!binding.conversation().equals(ref.conversationId())) return Optional.empty();
        var revision = binding.result().revision();
        if (recipient && (binding.conflictAfter()!=null || binding.reviewFrom()!=null)) return Optional.empty();
        if (reader.write()) {
            if (!TransactionSynchronizationManager.isActualTransactionActive()) return Optional.empty();
            if (recipient && db.lockSaved(ref.owner(),revision).isEmpty()) return Optional.empty();
            db.lockGrants(ref.owner(),revision);
            if (recipient) db.lockDocuments(ref.owner(),revision);
        }
        var prior = binding.reviewFrom() == null ? null : archive.page(ref.owner(),revision.researchId(),
                binding.reviewFrom(),null,purpose).orElseThrow(ResearchResults::missing);
        if (prior != null && purpose == Purpose.EXPORT && !prior.checked().unavailable().isEmpty()) return Optional.empty();
        return archive.page(ref.owner(),revision.researchId(),revision.rev(),null,purpose)
                .filter(p -> binding.result().claimIds().equals(p.claims().stream().map(Claim::id).toList()))
                .filter(p -> p.head().conversation().equals(ref.conversationId()) || p.head().saved() && !p.visible().isEmpty())
                .filter(p -> purpose != Purpose.EXPORT || p.checked().unavailable().isEmpty()).flatMap(page -> {
                    ResearchSharing.Disclosure disclosure = null;
                    var expires = data.get().expiresAt();
                    if (!reader.write() || !"display".equals(reader.purpose()))
                        expires = limit(limit(expires,page),prior);
                    if (recipient) {
                        if (!page.head().conversation().equals(ref.conversationId())) return Optional.empty();
                        disclosure = sharing.authorize(ref.owner(),reader.destinationRef(),page,delivery).orElse(null);
                        if (disclosure==null) return Optional.empty();
                        if (disclosure.expires().isBefore(expires.toInstant()))
                            expires = disclosure.expires().atOffset(ZoneOffset.UTC);
                    }
                    // Only first-party archive coordinates go into this generation, never source values or raw hashes.
                    var epoch = Sha256.hex(revision + "/" + page.head().headRev() + "/" + page.head().saved() + "/" + page.ids()
                            + "/" + (prior == null ? "" : prior.ids())
                            + "/" + (disclosure == null ? "" : disclosure.generation()));
                    var grant = new Access(ref.resultId(),"base",0,epoch,expires,false);
                    return Optional.of(new Read(binding,page,prior,grant,purpose,disclosure));
                });
    }

    public Optional<Access> access(ResultRef ref, ReaderContext reader) {
        return reader.purpose().equals("share") ? Optional.empty() : read(ref,reader).map(Read::grant);
    }

    public Optional<Access> deliveryAccess(ResultRef ref, ReaderContext reader) {
        return reader.purpose().equals("share") ? read(ref,reader).map(Read::grant) : Optional.empty();
    }

    public Projection project(ResultRef ref, ReaderContext reader, ResultLink link) {
        var view = read(ref,reader).orElseThrow(ResearchResults::missing);
        var page = view.page();
        if (view.disclosure()!=null) return view.disclosure().project(page,link);
        var conflict = view.binding().conflictAfter();
        Set<UUID> changed = conflict != null
                ? Set.copyOf(db.differences(ref.owner(),page.head().id(),conflict))
                : Set.of(json.readValue(page.edition().changed(),UUID[].class));
        var editable = page.current() && page.head().conversation().equals(ref.conversationId())
                && link.active() && view.purpose() == Purpose.DISPLAY;
        return ResearchPresentation.project(page,view.prior(),link,editable,conflict,changed,view.binding().plan());
    }

    public Optional<Projection.Detail> evidence(ResultRef ref, ReaderContext reader, String item) {
        if (reader.destinationRef()!=null) return Optional.empty();
        return read(ref,reader).flatMap(r -> ResearchPresentation.detail(r.page(),item));
    }

    public void execute(ResultRef ref, Command command, ReaderContext reader) {
        if (!reader.write() || !reader.purpose().equals(command.kind())
                || !Set.of("save","deleteResearch").contains(command.kind())
                || !command.inputs().keySet().equals(Set.of("researchId","expectedHead"))) throw missing();
        var page = read(ref,reader).orElseThrow(ResearchResults::missing).page();
        var revision = page.revision();
        if (!ref.resultId().equals(command.baseRef()) || ref.rev() != command.expectedRev()
                || !revision.researchId().toString().equals(command.inputs().get("researchId"))
                || !Integer.toString(revision.rev()).equals(command.inputs().get("expectedHead"))
                || !archive.command(ref.owner(),ref.conversationId(),revision,command.kind()))
            throw new ResponseStatusException(CONFLICT);
    }
}
