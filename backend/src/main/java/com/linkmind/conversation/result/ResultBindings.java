package com.linkmind.conversation.result;

import com.linkmind.Sha256;
import com.linkmind.conversation.assistant.OriginMapper;
import com.linkmind.conversation.result.ResultMapper.Binding;
import com.linkmind.conversation.result.ResultProvider.Access;
import com.linkmind.conversation.result.ResultProvider.ReaderContext;
import com.linkmind.conversation.result.ResultProvider.ResultRef;
import com.linkmind.conversation.turn.Turn;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static com.linkmind.conversation.result.ResultValues.current;
import static com.linkmind.conversation.result.ResultValues.require;
import static org.springframework.http.HttpStatus.*;

@Service
public final class ResultBindings {
    private final ResultMapper mapper;
    private final OriginMapper origins;
    private final ObjectProvider<ResultProvider> providers;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ExecutorService refreshes = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();

    public ResultBindings(ResultMapper mapper, OriginMapper origins, ObjectProvider<ResultProvider> providers,
                          TransactionTemplate tx, ObjectMapper json) {
        this.mapper = mapper;
        this.origins = origins;
        this.providers = providers;
        this.tx = tx;
        this.json = json;
    }

    @PreDestroy
    void close() {
        refreshes.shutdownNow();
        pending.clear();
    }

    record Session(String owner, String device, BooleanSupplier valid) {
        void verify() {
            if (!valid.getAsBoolean()) throw new ResponseStatusException(UNAUTHORIZED);
        }
    }

    private static ResponseStatusException missing() { return new ResponseStatusException(NOT_FOUND); }
    private static OffsetDateTime now() { return OffsetDateTime.now(ZoneOffset.UTC); }

    private ResultProvider provider(String name) {
        var matches = providers.stream().filter(p -> p.name().equals(name)).limit(2).toList();
        if (matches.size()!=1) throw missing();
        return matches.getFirst();
    }

    private Binding binding(String owner, UUID turn, UUID result) {
        return mapper.bindings(owner, null, turn, result, null).stream().findFirst().orElseThrow(ResultBindings::missing);
    }

    private static Access access(ResultProvider provider, ResultRef ref, ReaderContext reader) {
        var grant = ("share".equals(reader.purpose()) ? provider.deliveryAccess(ref,reader)
                : provider.access(ref,reader)).orElseThrow(ResultBindings::missing);
        if (grant.expiresAt()==null || !grant.expiresAt().isAfter(now()) || "expired".equals(grant.status()))
            throw new ResponseStatusException(GONE);
        require(grant.baseRef()!=null && Set.of("scenario","base","ended").contains(grant.status())
                && grant.privacyEpoch()>=0 && grant.privacyEpoch()<=9007199254740991L
                && grant.rightsEpoch()!=null && grant.rightsEpoch().matches("[A-Za-z0-9_-]{1,128}"));
        // The shared privacy generation lives with the private input. A historical or non-device
        // request cannot inherit a live device's temporary grant.
        if (ref.privacyRef()!=null && reader.device()==null && !grant.hidden()) throw missing();
        return grant;
    }

    private record Read(Binding binding, ResultProvider provider, ReaderContext reader,
                        ResultRef ref, Access access, ResultLink link) {}

    private Read open(Binding b, int revision, String device, String purpose, UUID destination, boolean write) {
        if (revision != b.rev() && revision != b.boundRev()) {
            // An unavailable result is indistinguishable from an unknown one even at a forged revision.
            access(provider(b.provider()),b.ref(b.rev()),new ReaderContext(purpose,destination,null,false));
            throw new ResponseStatusException(CONFLICT);
        }
        boolean active = b.active() && revision == b.rev();
        var reader = new ReaderContext(purpose, destination, active && destination==null ? device : null, write);
        var provider = provider(b.provider());
        var ref = b.ref(revision);
        var grant = access(provider,ref,reader);
        var expires = grant.expiresAt();
        if (active && b.expiresAt().isBefore(expires)) expires = b.expiresAt();
        var now = now();
        if (!expires.isAfter(now)) throw new ResponseStatusException(GONE);
        var until = now.plusSeconds(15);
        String status = revision<=b.endedThrough() && grant.status().equals("scenario") ? "ended" : grant.status();
        // A batch check must never renew a revealed projection after the login's grant has lapsed.
        var rights = ref.privacyRef()!=null && !grant.hidden()
                ? Sha256.hex("revealed/" + grant.rightsEpoch()) : grant.rightsEpoch();
        var link = new ResultLink(b.messageId(),b.messageRevision(),b.turnId(),b.resultId(),b.boundRev(),
                revision,b.headRev(),status,active,grant.privacyEpoch(),rights,expires,
                until.isBefore(expires) ? until : expires);
        return new Read(b,provider,reader,ref,grant,link);
    }

    private Projection project(Read read) {
        var raw = read.provider().project(read.ref(),read.reader(),read.link());
        return ResultValues.validate(raw,read.link(),read.access(),json);
    }

    private void recheck(Session session, Read read) {
        session.verify();
        var b = binding(session.owner(),read.link().turnId(),read.ref().resultId());
        // A concurrent revision change must not mask revocation of the original read.
        var grant = access(read.provider(),read.ref(),read.reader());
        current(b.equals(read.binding()) && read.link().validUntil().isAfter(now()) && grant.equals(read.access()));
    }

    private static String device() {
        // History and turn reloads need the same device scope as the subsequent projection read.
        String device = null;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request) {
            var login = request.getRequest().getSession(false);
            if (login!=null) device = Sha256.hex(login.getId());
        }
        return device;
    }

    public List<ResultLink> links(String owner, UUID conversation, UUID turn) {
        return visible(mapper.bindings(owner,conversation,turn,null,null),device());
    }

    /** Called with deliveries already scoped to a single authenticated workspace. A work report
     * is a reference to a selected result, never an alternative grant to its private data. */
    public Map<UUID, ResultLink> workLinks(List<UUID> deliveries) {
        if (deliveries.isEmpty()) return Map.of();
        var selected = mapper.workSelections(deliveries);
        if (selected.isEmpty()) return Map.of();
        var owner = selected.getFirst().owner();
        if (selected.stream().anyMatch(row -> !owner.equals(row.owner()))) return Map.of();
        var messages = selected.stream().map(ResultMapper.WorkSelection::message).distinct().toList();
        var bindings = mapper.bindings(owner,null,null,null,messages);
        var active = new HashMap<UUID, ResultLink>();
        for (var link : visible(bindings,device())) if (link.active()) active.put(link.resultId(), link);
        var links = new HashMap<UUID, ResultLink>();
        for (var row : selected) {
            var link = active.get(row.result());
            if (link != null && row.rev() == link.rev() && row.message().equals(link.messageId()))
                links.put(row.delivery(), link);
        }
        return links;
    }

    public List<ResultLink> active(String owner, UUID conversation) {
        return links(owner,conversation,null).stream().filter(ResultLink::active).toList();
    }

    private List<ResultLink> visible(List<Binding> bindings, String device) {
        var result = new ArrayList<ResultLink>();
        for (var binding : bindings) {
            try {
                result.add(open(binding,binding.rev(),device,"display",null,false).link());
            } catch (ResponseStatusException denied) {
                // Missing, expired or unregistered providers leave only the neutral original message.
            }
        }
        return List.copyOf(result);
    }

    List<ResultLink> check(Session s, UUID conversation, List<ResultLink.Check> items) {
        if (items.isEmpty()) return List.of();
        var ids = items.stream().map(ResultLink.Check::messageId).distinct().toList();
        var links = visible(mapper.bindings(s.owner(),conversation,null,null,ids),s.device());
        s.verify();
        // A changed revision, active flag or epoch invalidates the corresponding local projection.
        return links.stream().filter(link -> items.stream().anyMatch(item -> item.resultId().equals(link.resultId())
                && item.messageId().equals(link.messageId()) && item.messageRevision().equals(link.messageRevision()))).toList();
    }

    Projection read(Session s, UUID turn, UUID result, int revision) {
        var view = open(binding(s.owner(),turn,result),revision,s.device(),"display",null,false);
        var projection = project(view);
        recheck(s,view);
        return projection;
    }

    Projection.Detail evidence(Session s, UUID turn, UUID result, int revision, String item) {
        var view = open(binding(s.owner(),turn,result),revision,s.device(),"evidence",null,false);
        if (project(view).evidence().stream().noneMatch(e -> e.id().equals(item))) throw missing();
        var detail = view.provider().evidence(view.ref(),view.reader(),item)
                .filter(d -> item.equals(d.id())).orElseThrow(ResultBindings::missing);
        ResultValues.detail(detail);
        recheck(s,view);
        return detail;
    }

    List<Projection.Recipient> recipients(Session s, UUID turn, UUID result, int revision) {
        var display = open(binding(s.owner(),turn,result),revision,s.device(),"display",null,false);
        var recipients = new ArrayList<Projection.Recipient>();
        // Only inspect locally reachable IDs. Read a label after authorization, never load inbox content.
        for (var id : mapper.destinations(s.owner())) {
            current(display.link().validUntil().isAfter(now()));
            var reader = new ReaderContext("sharePreview",id,null,false);
            try {
                var grant = access(display.provider(),display.ref(),reader);
                if (!sameRevision(display.access(),grant)) continue;
                var target = mapper.audience(s.owner(),id).orElse(null);
                if (target!=null && grant.equals(access(display.provider(),display.ref(),reader)))
                    recipients.add(new Projection.Recipient(id,target.kind(),ResultValues.text(target.title())));
            } catch (ResponseStatusException denied) {
                if (!Set.of(NOT_FOUND,FORBIDDEN,GONE).contains(denied.getStatusCode())) throw denied;
            }
        }
        recheck(s,display);
        return List.copyOf(recipients);
    }

    private static boolean sameRevision(Access display, Access grant) {
        return display.baseRef().equals(grant.baseRef()) && display.privacyEpoch()==grant.privacyEpoch()
                && display.status().equals(grant.status());
    }

    private ResultMapper.Audience audience(Session s, Projection.Output output) {
        if (!"sharePreview".equals(output.purpose())) return null;
        return mapper.audience(s.owner(),output.destinationRef()).orElseThrow(ResultBindings::missing);
    }

    Projection.Text output(Session s, UUID turn, UUID result, Projection.Output output) {
        // Resolve the directory independently of the business permission. A route or recipient
        // change during projection invalidates the entire preview, even for the same thread UUID.
        var b = binding(s.owner(),turn,result);
        var recipient = audience(s,output);
        var display = recipient==null ? null : open(b,output.revision(),s.device(),"display",null,false);
        var view = open(b,output.revision(),s.device(),output.purpose(),output.destinationRef(),false);
        if (display!=null) current(sameRevision(display.access(),view.access()));
        current(view.access().privacyEpoch()==output.privacyEpoch());
        var text = ResultValues.render(project(view),"markdown".equals(output.format()));
        recheck(s,view);
        if (display!=null) recheck(s,display);
        if (!Objects.equals(recipient,audience(s,output))) throw missing();
        return new Projection.Text(text);
    }

    record Share(String text, String generation) {}

    Share share(Binding b, UUID target, boolean write) {
        var display = open(b,b.rev(),null,"display",null,false);
        var audience = open(b,b.rev(),null,"sharePreview",target,false);
        var grant = open(b,b.rev(),null,"share",target,write);
        var rights = grant.access();
        current(b.active() && sameRevision(display.access(),rights) && sameRevision(audience.access(),rights)
                && audience.access().hidden()==rights.hidden());
        var text = ResultValues.render(project(audience),false);
        for (var read : List.of(display,audience,grant))
            current(read.link().validUntil().isAfter(now())
                    && access(read.provider(),read.ref(),read.reader()).equals(read.access()));
        current(b.equals(binding(b.owner(),b.turnId(),b.resultId())));
        var generation = Sha256.hex(json.writeValueAsString(List.of(b.messageId(),b.messageRevision(),b.rev(),
                display.access(),audience.access(),rights)));
        return new Share(text,generation);
    }

    Projection.Preview preview(Session s, UUID turn, UUID result, Command.Preview request) {
        var binding = binding(s.owner(),turn,result);
        var view = open(binding,request.expectedRev(),s.device(),"display",null,false);
        current(view.link().active() && view.access().baseRef().equals(request.baseRef())
                && view.link().privacyEpoch()==request.privacyEpoch());
        // Calculation alone does not grant display. A display-only comparison may change the
        // visible epoch without changing the simulated base or the permitted calculation inputs.
        var reader = new ReaderContext("preview",null,s.device(),false);
        var grant = access(view.provider(),view.ref(),reader);
        current(grant.privacyEpoch()==view.access().privacyEpoch() && grant.hidden()==view.access().hidden()
                && grant.baseRef().equals(view.access().baseRef()) && grant.status().equals(view.access().status()));
        ResultValues.command(project(view),"apply",request.inputs());
        var link = view.link().limit(grant.expiresAt());
        var raw = view.provider().preview(view.ref(),request.inputs(),reader,link);
        var projection = ResultValues.validate(raw,link,grant,json);
        current(link.validUntil().isAfter(now()) && grant.equals(access(view.provider(),view.ref(),reader)));
        recheck(s,view);
        return new Projection.Preview(projection,request.requestSeq());
    }

    /** Called after P records the real Web submission in the same transaction. */
    public void select(String owner, UUID conversation, UUID userMessage, ResultLink.Selection selection) {
        if (selection == null) return;
        validateSelection(owner,conversation,selection);
        current(mapper.select(owner,conversation,userMessage,selection)==1);
    }

    private void validateSelection(String owner, UUID conversation, ResultLink.Selection selection) {
        require(selection.resultId()!=null && selection.rev()>0);
        var b = mapper.bindings(owner,conversation,null,selection.resultId(),null).stream()
                .filter(row -> row.rev()==selection.rev() || row.boundRev()==selection.rev())
                .findFirst().orElseThrow(ResultBindings::missing);
        var read = open(b,selection.rev(),null,"display",null,false);
        if (selection.cellId()!=null) ResultValues.cell(project(read),selection.cellId());
    }

    public Optional<ResultLink.Selection> selection(String owner, UUID conversation, UUID userMessage) {
        return mapper.selection(owner,conversation,userMessage).map(saved -> {
            var cell = saved.dataset()==null ? null : new ResultLink.Cell(saved.dataset(),saved.row(),saved.column());
            var selection = new ResultLink.Selection(saved.resultId(),saved.rev(),cell);
            validateSelection(owner,conversation,selection);
            return selection;
        });
    }

    private String fingerprint(UUID turn, Command command) {
        return Sha256.hex(json.writeValueAsString(List.of(turn,command.expectedRev(),command.baseRef(),
                command.privacyEpoch(),command.kind(),new TreeMap<>(command.inputs()))));
    }

    private String contextHash(Read read) {
        return Sha256.hex(json.writeValueAsString(List.of(read.binding().messageId(),read.binding().inputSequence(),
                read.access().rightsEpoch(),read.access().privacyEpoch(),read.access().baseRef(),read.ref().rev())));
    }

    private Read locked(Session s, UUID turn, UUID result, String purpose) {
        s.verify();
        var b = binding(s.owner(),turn,result);
        origins.lock(s.owner());
        // Provider resource locks precede the conversation and the result CAS.
        open(b,b.rev(),s.device(),purpose,null,true);
        mapper.lock(s.owner(),b.conversationId()).orElseThrow(ResultBindings::missing);
        var locked = binding(s.owner(),turn,result);
        return open(locked,locked.rev(),s.device(),purpose,null,true);
    }

    private void validate(Read view, Command command) {
        if (!command.kind().equals("hide")) {
            current(view.link().active() && view.ref().rev()==command.expectedRev()
                    && view.access().privacyEpoch()==command.privacyEpoch()
                    && view.access().baseRef().equals(command.baseRef()));
        }
        if (command.kind().equals("end") && !view.access().status().equals("scenario")) {
            require(command.inputs().isEmpty());
            return;
        }
        ResultValues.command(project(view),command.kind(),command.inputs());
    }

    Command.Receipt command(Session s, UUID turn, UUID result, Command command) {
        String hash = fingerprint(turn,command);
        return tx.execute(status -> {
            var view = locked(s,turn,result,command.kind());
            var b = view.binding();
            var previous = mapper.entry(b,command.commandId());
            if (previous.isPresent()) {
                var entry = previous.get();
                current(entry.turnId().equals(turn) && entry.fingerprint().equals(hash));
                if (command.kind().equals("refresh")) return recover(s,view,entry,command.commandId());
                s.verify();
                return new Command.Receipt(command.commandId(),entry.state(),entry.rev());
            }
            validate(view,command);
            mapper.register(b,command.commandId(),turn,hash,contextHash(view));
            if (command.kind().equals("refresh")) {
                TransactionSynchronizationManager.registerSynchronization(
                        new TransactionSynchronization() {
                            @Override public void afterCommit() {
                                refreshes.submit(() -> refresh(s,view,command));
                            }
                        });
                s.verify();
                return new Command.Receipt(command.commandId(),"registered",null);
            }
            var receipt = apply(view,command,b.messageId(),"registered");
            s.verify();
            return receipt;
        });
    }

    /** Authenticated POST for clients that retained only the command ID. Never registers a command. */
    Command.Receipt reconcile(Session s, UUID turn, UUID result, UUID id) {
        return tx.execute(status -> {
            var view = locked(s,turn,result,"refresh");
            var entry = mapper.entry(view.binding(),id).filter(row -> row.turnId().equals(turn))
                    .orElseThrow(ResultBindings::missing);
            return recover(s,view,entry,id);
        });
    }

    private Command.Receipt recover(Session s, Read view, ResultMapper.Entry entry, UUID id) {
        if (entry.state().equals("unknown") && entry.contextHash().equals(contextHash(view))) {
            var receipt = view.provider().confirmedRefresh(view.ref(),id,view.reader());
            if (receipt.isPresent()) {
                var command = receipt.get();
                current(id.equals(command.commandId()) && "refresh".equals(command.kind())
                        && entry.fingerprint().equals(fingerprint(entry.turnId(),command)));
                validate(view,command);
                var recovered = apply(view,command,view.binding().messageId(),"unknown");
                s.verify();
                return recovered;
            }
        }
        s.verify();
        return new Command.Receipt(id,entry.state(),entry.rev());
    }

    Command.Receipt status(Session s, UUID turn, UUID result, UUID id) {
        // Settlement moves the head and updates this receipt in one commit. Hold only the receipt
        // while checking display access so that its own commit cannot split the two binding reads.
        return tx.execute(status -> {
            var receipt = mapper.poll(s.owner(),turn,result,id).orElseThrow(ResultBindings::missing);
            var b = binding(s.owner(),turn,result);
            recheck(s,open(b,b.rev(),s.device(),"display",null,false));
            return receipt;
        });
    }

    private Command.Receipt apply(Read view, Command command, UUID message, String expectedState) {
        var b = view.binding();
        String kind = command.kind();
        boolean scenario = view.access().status().equals("scenario");
        boolean keep = kind.equals("refresh") && "keep".equals(command.inputs().get("scenarioPolicy"));
        boolean advance = switch (kind) {
            case "apply" -> true;
            case "end" -> scenario;
            case "refresh" -> !keep;
            default -> false;
        };
        if (!kind.equals("end") || scenario) view.provider().execute(view.ref(),command,view.reader());
        int revision = advance ? Math.addExact(b.rev(),1) : b.rev();
        if (advance || !message.equals(b.messageId())) {
            var next = access(view.provider(),b.ref(revision),new ReaderContext("display",null,null,false));
            if (kind.equals("apply") || kind.equals("end")) current(next.baseRef().equals(view.access().baseRef()));
            if (kind.equals("end")) current(!next.status().equals("scenario"));
            if (kind.equals("refresh") && advance)
                current("reapply".equals(command.inputs().get("scenarioPolicy")) == next.status().equals("scenario"));
            boolean end = scenario && advance && (!next.status().equals("scenario") || kind.equals("refresh"));
            current(mapper.advance(b,message,revision,next.expiresAt(),end)==1);
            if (message.equals(b.messageId())) current(mapper.display(b,revision)==1);
        }
        if (keep) {
            var after = access(view.provider(),view.ref(),new ReaderContext("display",null,null,false));
            current(after.baseRef().equals(view.access().baseRef()) && after.status().equals("scenario"));
        }
        if (kind.equals("hide")) {
            var after = access(view.provider(),view.ref(),new ReaderContext("display",null,null,false));
            current(after.hidden() && after.privacyEpoch()>view.access().privacyEpoch());
        }
        current(mapper.settle(b,command.commandId(),expectedState,"succeeded",revision)==1);
        return new Command.Receipt(command.commandId(),"succeeded",revision);
    }

    private Read refreshable(Session s, Read initial, Command command) {
        var view = locked(s,initial.link().turnId(),initial.ref().resultId(),command.kind());
        current(initial.binding().equals(view.binding()) && initial.access().equals(view.access()));
        validate(view,command);
        return view;
    }

    private void refresh(Session s, Read initial, Command command) {
        String state = "registered";
        boolean dispatched = false;
        try {
            var view = tx.execute(status -> {
                var currentView = refreshable(s,initial,command);
                current(mapper.settle(initial.binding(), command.commandId(),"registered","running",null)==1);
                return currentView;
            });
            state = "running";
            s.verify();
            dispatched = true;
            view.provider().refresh(view.ref(),command,view.reader());
            tx.executeWithoutResult(status -> {
                var latest = refreshable(s,initial,command);
                apply(latest,command,latest.binding().messageId(),"running");
                s.verify();
            });
        } catch (RuntimeException failure) {
            // A lost reply is never a license to dispatch a second upstream request.
            int code = failure instanceof ResponseStatusException error ? error.getStatusCode().value() : 0;
            String outcome = Set.of(401,403,404,409,410).contains(code) ? "superseded"
                    : dispatched && (code==0 || code>=500 || code==408) ? "unknown" : "failed";
            mapper.settle(initial.binding(),command.commandId(),state,outcome,null);
        }
    }

    private record Pending(ResultRef ref, UUID operation, String provider, Command command, Runnable append,
                           OffsetDateTime expires) {}

    /** Called only by a trusted provider during a tool execution. Only one selected proposal per turn.
     * Nothing here is replayable after a restart. An expired or interrupted proposal has no write authority. */
    public void stage(String owner, UUID conversation, UUID turn, UUID operation, String provider,
                      UUID resultId, UUID privacyRef, Command command) {
        stage(owner,conversation,turn,operation,provider,resultId,privacyRef,command,null);
    }

    /** append, if supplied, writes the initial immutable business revision in the final reply transaction. */
    public void stage(String owner, UUID conversation, UUID turn, UUID operation, String provider,
                      UUID resultId, UUID privacyRef, Command command, Runnable append) {
        origins.web(owner,conversation,turn,operation).orElseThrow(ResultBindings::missing);
        provider(provider);
        if (command != null) {
            require(append==null && operation.equals(command.commandId()) && !command.kind().equals("reveal"));
            command = new Command(command.commandId(),command.expectedRev(),command.baseRef(),command.privacyEpoch(),
                    command.kind(),Map.copyOf(command.inputs()));
        }
        var ref = new ResultRef(owner,conversation,resultId,command==null ? 1 : command.expectedRev(),privacyRef);
        var proposal = new Pending(ref,operation,provider,command,append,now().plusMinutes(15));
        var previous = pending.putIfAbsent(turn,proposal);
        if (previous!=null) {
            current(previous.operation().equals(operation) && previous.provider().equals(provider)
                    && previous.ref().equals(ref) && Objects.equals(previous.command(),command));
            return;
        }
        CompletableFuture.delayedExecutor(15,TimeUnit.MINUTES).execute(() ->
                pending.computeIfPresent(turn,(id,item) -> item.expires().isAfter(now()) ? item : null));
    }

    /** Reserve in the same order as a button command, before TurnCompletion takes the conversation lock. */
    public void lockPending(Turn work) {
        var candidate = pending.get(work.turnId());
        if (candidate == null) return;
        origins.lock(work.owner());
        if (candidate.command()!=null) {
            var request = new ReaderContext(candidate.command().kind(),null,null,true);
            provider(candidate.provider()).access(candidate.ref(),request);
        }
    }

    public void discard(UUID turn) {
        pending.remove(turn);
    }

    /** Called under the conversation lock, after STOP and the last correction check, before endTurn. */
    public void finish(Turn work, Turn.Step step, boolean currentScope) {
        var staged = pending.get(work.turnId());
        if (staged == null) return;
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override public void afterCommit() { pending.remove(work.turnId(),staged); }
                });
        var turn = work.turnId();
        var message = step.assistant().id();
        var ref = staged.ref();
        var origin = origins.web(work.owner(),work.conversationId(),turn,staged.operation());
        if (!currentScope || !ref.owner().equals(work.owner()) || !ref.conversationId().equals(work.conversationId())
                || !staged.expires().isAfter(now()) || origin.isEmpty()
                || !mapper.eligible(staged.operation(),turn,step.number(),message)) {
            mapper.summarize(message,turn,"这次结果已失效，请重新核对资料。");
            return;
        }
        var provider = provider(staged.provider());
        String summary = "结果已生成，可在下方核对数据与依据。";
        var command = staged.command();
        if (command == null) {
            if (staged.append()!=null) staged.append().run();
            var grant = access(provider,ref,new ReaderContext("display",null,null,true));
            current(mapper.create(ref,staged.provider(),message,grant.expiresAt(),staged.operation())==1);
        } else {
            var b = mapper.bindings(work.owner(),work.conversationId(),null,ref.resultId(),null).stream()
                    .filter(Binding::active).findFirst().orElseThrow(ResultBindings::missing);
            current(b.provider().equals(staged.provider()) && Objects.equals(b.privacyRef(),ref.privacyRef()));
            var view = open(b,b.rev(),null,command.kind(),null,true);
            validate(view,command);
            current(mapper.entry(b,command.commandId()).isEmpty());
            mapper.register(b,command.commandId(),turn,fingerprint(turn,command),contextHash(view));
            var receipt = apply(view,command,message,"registered");
            ref = b.ref(receipt.rev());
            summary = switch (command.kind()) {
                case "end" -> "已结束模拟，回到原基准。";
                case "apply" -> "已应用假设，可在此查看模拟结果和依据。";
                case "hide" -> "金额已隐藏。";
                default -> summary;
            };
        }
        current(mapper.summarize(message,turn,summary)==1);
        mapper.bind(ref,turn,message,Sha256.hex(summary),origin.get().messageId(),origin.get().messageRevision(),
                staged.operation());
    }
}
