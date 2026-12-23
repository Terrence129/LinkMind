package com.linkmind.finance.research;

import com.linkmind.agent.tool.AgentTool;
import com.linkmind.agent.tool.AgentTool.*;
import com.linkmind.conversation.assistant.Origin;
import com.linkmind.conversation.result.ResultBindings;
import com.linkmind.conversation.result.ResultLink;
import com.linkmind.finance.data.evidence.*;
import com.linkmind.finance.data.source.Access;
import com.linkmind.conversation.tool.ToolExecution;
import com.linkmind.conversation.turn.Turn;
import com.linkmind.finance.research.Research.Rev;
import com.linkmind.finance.input.PrivateInputs;
import com.linkmind.model.ModelClient.Definition;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.DateTimeException;
import java.util.*;

@Component
record ResearchTools(ToolExecution execution, ResearchArchive archive, ResearchMapper db,
                     ResearchResults results, ResultBindings bindings, PrivateInputs inputs, SourceResults sources,
                     EvidenceStore evidence, ObjectMapper json) implements AgentTool.Provider {
    public List<AgentTool> tools(Scope scope) {
        if (!scope.allowed() || !scope.webOwner()) return List.of();
        var read = ResearchRequest.read(json);
        var write = ResearchRequest.write(json);
        return List.of(new AgentTool(read, Policy.READ, c -> run(c,read,false)),
                new AgentTool(write, Policy.DIRECT, c -> run(c,write,true)));
    }

    private Turn.ToolProgress run(Call call, Definition definition, boolean write) {
        var args = call.arguments();
        var dispatch = execution.authorizeTool(call.turn(),call.step(),call.id(),definition,write,
                args != null && args.isObject(),call.budget().stopped());
        if (!dispatch.acquired()) return dispatch.progress();
        Outcome status;
        JsonNode identifiers = null;
        try {
            var operation = dispatch.progress().operationId();
            var origin = archive.origin(call.turn(),operation);
            if (write) propose(call.step().audience().scope(),origin,args);
            else identifiers = find(origin,args);
            status = new Outcome("SUCCEEDED",null,null);
        } catch (IllegalArgumentException | DateTimeException | ResponseStatusException | SecurityException invalid) {
            var reason = invalid.getMessage();
            status = new Outcome("SKIPPED",reason != null && ResearchContext.REASONS.contains(reason)
                    ? reason : "RESEARCH_INVALID",null);
        }
        var settled = execution.settleTool(call.turn(),call.id(),status);
        if (identifiers == null || !"SUCCEEDED".equals(settled.state())) return settled;
        // The journal has only the status. A continuation may refer to the authorized edition by id.
        return new Turn.ToolProgress(settled.operationId(),settled.turnId(),settled.step(),settled.tool(),
                settled.state(),settled.reason(),identifiers);
    }

    private List<Fact> source(Origin origin, ResultLink.Selection selection) {
        if (selection.cellId()!=null) {
            var facts = sources.selectedFacts(origin.owner(),origin.conversationId(),origin.messageId(),selection);
            if (facts.isEmpty()) throw unavailable();
            if (facts.size()!=1) throw new IllegalArgumentException("RESEARCH_AMBIGUOUS");
            // Reconciliation can flag a conflict absent from the original document in the archive.
            var fact = facts.getFirst();
            if (!fact.conflicts().isEmpty() || fact.quality().flags().contains(Quality.Flag.CONFLICT)) throw unavailable();
            return facts;
        }
        var source = sources.selected(origin.owner(),origin.conversationId(),origin.messageId(),selection,
                new SourceResults.Page(0,60,"",""));
        var records = new ArrayList<Fact>();
        if (!source.stored().isEmpty()) {
            records.addAll(evidence.resolveAll(origin.owner(),source.stored(),source.asOf(),source.view(),
                    Access.Purpose.REPLAY,Access.OWNER_WEB));
            if (records.size()!=source.stored().size()) throw unavailable();
        }
        for (var input : source.materials()) {
            if (!inputs.read(origin.owner(),origin.conversationId(),input,null,"display").saved()) throw unavailable();
            records.addAll(inputs.facts(origin.owner(),origin.conversationId(),input,null,"display"));
        }
        if (records.isEmpty() || records.size()>4096) throw unavailable();
        return records;
    }

    private Optional<Rev> selected(Origin origin) {
        return bindings.selection(origin.owner(),origin.conversationId(),origin.messageId())
                .map(selection -> results.resolve(origin,selection).orElseThrow(ResearchTools::unavailable));
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("RESEARCH_UNAVAILABLE");
    }

    void propose(Scope scope, Origin origin, JsonNode args) {
        var turn = scope.turn();
        var id = ResearchRequest.uuid(args,"researchId");
        var choice = bindings.selection(origin.owner(),origin.conversationId(),origin.messageId());
        var selected = choice.flatMap(selection -> results.resolve(origin,selection));
        var document = choice.filter(s -> selected.isEmpty());
        if (selected.isPresent() && (!selected.get().researchId().equals(id)
                || selected.get().rev() != ResearchRequest.integer(args,"expectedHead"))) throw unavailable();
        var prior = id == null ? List.<Claim>of() : archive.open(origin,id,ResearchRequest.integer(args,"expectedHead"),null)
                .filter(page -> page.head().conversation().equals(origin.conversationId()))
                .orElseThrow(ResearchTools::unavailable).visible();
        var records = document.map(s -> source(origin,s)).orElseGet(List::of);
        var proposal = ResearchRequest.edit(args,origin,prior,() -> document.isEmpty() ? inputs.facts(scope) : records);
        var references = records.stream().map(Fact::ref).collect(java.util.stream.Collectors.toSet());
        var documents = records.stream().filter(f -> f.time().privateImport()).map(f -> f.ref().documentId())
                .collect(java.util.stream.Collectors.toSet());
        if (document.isPresent()) {
            var requested = proposal.claims().stream().filter(c -> !prior.contains(c)).flatMap(c -> c.evidence().stream())
                    .map(Claim.Evidence::fact).filter(Objects::nonNull).toList();
            if (requested.isEmpty() || !references.containsAll(requested)) throw unavailable();
        }
        var edit = new ResearchArchive.Edit(proposal.researchId(),proposal.expectedHead(),proposal.subject(),proposal.asOf(),
                proposal.view(),proposal.method(),proposal.change(),proposal.claims(),documents);
        archive.preview(turn,origin.operationId(),edit);
        var plan = ResearchRequest.optional(args,"plan");
        stage(origin, plan, () -> {
            if (document.isPresent() && !source(origin,document.get()).stream().map(Fact::ref)
                    .collect(java.util.stream.Collectors.toSet()).equals(references)) throw unavailable();
            var change = archive.append(turn,origin.operationId(),edit);
            var revision = new Rev(change.researchId(),change.rev());
            var conflict = "conflict".equals(change.state());
            return new ResearchResults.Target(revision,conflict ? edit.expectedHead() : null,
                    conflict || edit.method() == ResearchMethod.review && edit.expectedHead() > 0 ? edit.expectedHead() : null);
        });
    }

    JsonNode find(Origin origin, JsonNode args) {
        var request = ResearchRequest.lookup(args);
        var selected = selected(origin);
        var id = request.id();
        Integer rev = request.rev();
        if (selected.isPresent()) {
            if (id != null && !id.equals(selected.get().researchId()) || !request.query().isEmpty()) throw unavailable();
            id = selected.get().researchId();
            if (rev == null && request.capturedBy() == null) rev = selected.get().rev();
        }
        var envelope = json.createObjectNode();
        var refs = envelope.putArray("revisions");
        var matches = new ArrayList<ResearchArchive.Page>();
        if (id != null) {
            matches.add(archive.open(origin,id,rev,request.capturedBy()).orElseThrow(ResearchTools::unavailable));
        } else {
            var heads = db.candidates(origin.owner(),origin.conversationId(),request.query(),request.offset());
            if (heads.size() > 10 && request.offset() < 1000) envelope.put("nextOffset",request.offset()+10);
            for (var head : heads.subList(0,Math.min(10,heads.size())))
                archive.open(origin,head.id(),head.headRev(),null).ifPresent(matches::add);
        }
        if (matches.isEmpty()) throw unavailable();
        for (var page : matches) {
            if (page.visible().isEmpty()) continue;
            var row = refs.addObject().put("researchId",page.head().id().toString()).put("rev",page.edition().rev());
            row.set("claimIds",json.valueToTree(page.ids()));
        }
        if (request.display()) {
            if (matches.size() != 1 || envelope.has("nextOffset")) throw new IllegalArgumentException("RESEARCH_AMBIGUOUS");
            var revision = matches.getFirst().revision();
            if (request.reviewFrom() != null && request.reviewFrom() >= revision.rev()) throw unavailable();
            var target = new ResearchResults.Target(revision,null,request.reviewFrom());
            stage(origin,ResearchRequest.optional(args,"plan"),() -> target);
        }
        return envelope;
    }

    private void stage(Origin origin, String plan, java.util.function.Supplier<ResearchResults.Target> commit) {
        var result = UUID.randomUUID();
        bindings.stage(origin.owner(),origin.conversationId(),origin.turnId(),origin.operationId(),results.name(),result,
                null,null,() -> results.append(origin,result,commit.get(),plan));
    }
}
