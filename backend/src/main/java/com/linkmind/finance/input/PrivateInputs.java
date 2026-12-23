package com.linkmind.finance.input;

import com.linkmind.Sha256;
import com.linkmind.account.AccountAccess;
import com.linkmind.agent.tool.AgentTool;
import com.linkmind.conversation.ConversationSchema;
import com.linkmind.finance.data.evidence.Fact;
import com.linkmind.finance.data.evidence.FilingImport;
import com.linkmind.finance.data.source.Access;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.data.source.SourceRights;
import com.linkmind.finance.input.PrivateImport.Parsed;
import com.linkmind.finance.input.PrivateInput.*;
import com.linkmind.finance.input.PrivateMapper.Context;
import com.linkmind.finance.input.PrivateMapper.Header;
import com.linkmind.finance.portfolio.Portfolio;
import com.linkmind.finance.portfolio.PortfolioExposure;
import com.linkmind.finance.portfolio.PortfolioPerformance;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static com.linkmind.finance.input.PrivateImport.JSON;

/** The sole importer of custody data. Downstream calculations receive only immutable, reauthorized records. */
@Service
public class PrivateInputs {
    public record Material(UUID privateInputRef, String kind, Portfolio portfolio, Portfolio.Market market,
                           Instant confirmedAt, Instant expiresAt, long privacyEpoch, boolean saved,
                           boolean exportAllowed, UUID rightsRef) {
        @Override public String toString() { return "Material[private]"; }
    }

    private record Temporary(Header header, UUID slot, Parsed data, PrivateFilings.Document document,
                             HttpSession session, boolean save, int bytes) {
        boolean ownGrant() { return document==null || document.source()==null; }
        @Override public String toString() { return "Temporary[private]"; }
    }
    private record Supplement(List<PortfolioPerformance.Entry> ledger, List<PortfolioExposure.Fund> funds) {}

    private record Admission(String device,String revision,Instant expiresAt) {}
    private final Map<UUID,Admission> admissions=new ConcurrentHashMap<>();
    private final Map<UUID,Temporary> memory = new ConcurrentHashMap<>();
    private final AccountAccess accounts;
    private final PrivateMapper db;
    private final SourceRights rights;
    private final ConversationSchema schema;
    private final PrivateFilings filings;
    private final TransactionTemplate tx;

    PrivateInputs(AccountAccess accounts, PrivateMapper db, SourceRights rights, ConversationSchema schema,
                  PlatformTransactionManager transactions, PrivateFilings filings) {
        this.filings=filings;
        this.accounts=accounts;
        this.db=db;
        this.rights=rights;
        this.schema=schema;
        this.tx=new TransactionTemplate(transactions);
    }

    private static Instant now() { return Instant.now().truncatedTo(ChronoUnit.MICROS); }
    static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,"私密材料不可用");
    }
    private static ResponseStatusException conflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT,"操作或材料版本已变化，请核对后重试");
    }

    private Context context(String owner, UUID conversation, boolean lock) {
        if (lock && db.lock(owner,conversation)==null) throw unavailable();
        Context result=db.context(owner,conversation);
        if (result==null) throw unavailable();
        return result;
    }

    static String device(HttpSession login) {
        if (login==null) throw unavailable();
        try { return Sha256.hex(login.getId()); }
        catch (IllegalStateException expired) { throw unavailable(); }
    }

    private HttpSession login(String owner) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes))
            throw unavailable();
        var request=attributes.getRequest();
        if (!owner.equals(accounts.requireOwner(request))) throw unavailable();
        var session=request.getSession(false);
        if (!owner.equals(accounts.owner(session))) throw unavailable();
        return session;
    }

    void preflight(String owner, UUID conversation) {
        login(owner);
        context(owner,conversation,false);
    }

    PrivateInput upload(String owner, UUID conversation, Upload request) {
        var session=login(owner);
        var received=now();
        var id=UUID.randomUUID();
        var digest=PrivateImport.fingerprint(request);
        var existing=operation(owner,conversation,request.operationId());
        if (existing!=null) {
            if (!request.operationId().equals(existing.importId()) || !digest.equals(existing.fingerprint())) throw conflict();
            return inspect(owner,conversation,existing.id());
        }
        var document=request.kind()==Kind.filing ? filings.parse(owner,request) : null;
        var parsed=document==null ? PrivateImport.positions(request,id,received) : new Parsed(null,null);
        int bytes=JSON.writeValueAsBytes(request).length;
        return tx.execute(status -> {
            var current=context(owner,conversation,true);
            var prior=operation(owner,conversation,request.operationId());
            if (prior!=null) {
                if (!request.operationId().equals(prior.importId()) || !digest.equals(prior.fingerprint())) throw conflict();
                return describe(checked(owner,conversation,prior.id(),device(session),current));
            }
            if (document!=null && document.seriesRef()!=null)
                observedGroup(owner,conversation,current.grantVersion(),document.seriesRef());
            var header=new Header(owner,id,conversation,current.grantVersion(),request.kind(),request.operationId(),
                    null,digest,null,1,1,request.purposes().contains(PrivateInput.Purpose.export),
                    parsed.market()==null ? null : parsed.market().asOf(),
                    parsed.portfolio()==null ? null : parsed.portfolio().baseCurrency(),
                    received,null,received.plus(Duration.ofMinutes(20)),null);
            remember(new Temporary(header,UUID.randomUUID(),parsed,document,session,request.retention()==Retention.saved,bytes));
            return describe(header);
        });
    }

    // All pending imports are session-local, even when persistence is requested. Enforce a global and per-owner cap.
    private synchronized void remember(Temporary value) {
        var owner=value.header.owner();
        if (memory.size()>=128 || value.bytes+memory.values().stream().mapToLong(Temporary::bytes).sum()>128L*1024*1024
                || value.bytes+memory.values().stream().filter(t -> t.header.owner().equals(owner))
                    .mapToLong(Temporary::bytes).sum()>32L*1024*1024)
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"请先释放不用的本机材料");
        replace(null,value);
    }

    private void replace(Temporary prior, Temporary value) {
        UUID id=value.header.id();
        memory.put(id,value);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status!=STATUS_COMMITTED) {
                    if (prior==null) memory.remove(id,value);
                    else memory.replace(id,value,prior);
                }
            }
        });
    }

    private void release(Temporary value) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { memory.remove(value.header.id(),value); }
        });
    }

    private Header operation(String owner, UUID conversation, UUID key) {
        var persisted=db.operation(owner,conversation,key);
        if (persisted!=null) return persisted;
        return memory.values().stream().map(Temporary::header)
                .filter(h -> h.owner().equals(owner) && h.conversationId().equals(conversation)
                        && (key.equals(h.importId()) || key.equals(h.confirmId()))).findFirst().orElse(null);
    }

    @Transactional
    public PrivateInput confirm(String owner, UUID conversation, UUID id, Confirm request) {
        var session=login(owner);
        var h=checked(owner,conversation,id,device(session),context(owner,conversation,true));
        if (request.expectedRev()!=1) throw conflict();
        var prior=operation(owner,conversation,request.operationId());
        if (prior!=null && (!prior.id().equals(id) || !request.operationId().equals(prior.confirmId()))) throw conflict();
        if (h.confirmedAt()!=null) {
            if (prior==null) throw conflict();
            return describe(h);
        }
        var pending=memory.get(id);
        if (pending==null) throw unavailable();
        var confirmed=now();
        var expires=confirmed.plus(pending.save ? Duration.ofDays(30) : Duration.ofHours(4));
        var purposes=EnumSet.of(Purpose.READ,Purpose.DISPLAY,Purpose.CALCULATE);
        if (pending.save) purposes.addAll(EnumSet.of(Purpose.RETAIN,Purpose.REPLAY,Purpose.RETAIN_IDENTIFIER,
                Purpose.RETAIN_DERIVED,Purpose.RETAIN_DIGEST));
        if (h.allowExport()) purposes.add(Purpose.EXPORT);
        UUID group=id;
        if (pending.document!=null && pending.document.observe()) {
            if (!pending.save || !pending.ownGrant() || !"json".equals(pending.document.parsed().format())) throw unavailable();
            var ref=pending.document.seriesRef();
            if (ref!=null) {
                var previous=db.header(owner,conversation,ref);
                if (previous==null || db.lockRights(owner,List.of(previous.rightsRef())).isEmpty()) throw unavailable();
                group=observedGroup(owner,conversation,h.grantVersion(),ref);
            }
            purposes.add(Purpose.OBSERVE);
        }
        UUID grant;
        long version=1;
        if (pending.ownGrant()) {
            if (pending.save) purposes.add(Purpose.RETAIN_RAW);
            var fields=pending.document==null ? Set.of(h.kind().name()) : filings.fields(pending.document,pending.save);
            grant=rights.ownedInput(owner,pending.save ? id : pending.slot,1,h.kind().name(),"local",fields,purposes,expires);
            if (pending.document!=null && pending.save) {
                var authorization=rights.db().current(owner,grant).orElseThrow(PrivateInputs::unavailable);
                expires=h.receivedAt().plusSeconds(rights.policy(authorization).cacheSeconds());
                if (!expires.isAfter(confirmed)) throw unavailable();
            }
        } else {
            var source=pending.document.source();
            grant=source.id();
            version=source.version();
            if (db.lockRights(owner,List.of(grant)).isEmpty()) throw unavailable();
            expires=filings.expiry(owner,source,h.receivedAt(),expires,pending.save,h.allowExport());
        }
        var active=new Header(owner,id,conversation,h.grantVersion(),h.kind(),h.importId(),request.operationId(),
                h.fingerprint(),grant,version,1,h.allowExport(),h.asOf(),h.baseCurrency(),h.receivedAt(),confirmed,expires,null);
        if (pending.save) {
            require(active,Purpose.RETAIN);
            db.save(active);
            if (pending.document!=null) filings.save(active,pending.document,group);
            else persist(active,pending.data);
            // Remove the pending view before releasing the conversation lock. A concurrent retry will
            // see the confirmed database header, or the restored pending input if this transaction fails.
            memory.remove(id,pending);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status!=STATUS_COMMITTED) memory.putIfAbsent(id,pending);
                }
            });
        } else {
            replace(pending,new Temporary(active,pending.slot,pending.data,pending.document,session,false,pending.bytes));
        }
        return describe(active);
    }

    private void persist(Header h, Parsed parsed) {
        var portfolio=parsed.portfolio();
        if (portfolio!=null) {
            db.savePositions(h.owner(),h.id(),JSON.writeValueAsString(portfolio.positions()));
            if (!portfolio.ledger().isEmpty() || !portfolio.funds().isEmpty())
                db.supplement(h.owner(),h.id(),JSON.writeValueAsString(portfolio.ledger()),JSON.writeValueAsString(portfolio.funds()));
        }
        var market=parsed.market();
        var observations=Stream.of(market.quotes(),market.fx(),market.actions()).flatMap(Collection::stream).toList();
        if (!observations.isEmpty()) db.saveObservations(h.owner(),h.id(),JSON.writeValueAsString(observations));
    }

    private Parsed restore(Header h) {
        require(h,Purpose.REPLAY);
        if (h.kind()==Kind.filing) return new Parsed(null,null);
        Portfolio portfolio=null;
        if (h.kind()==Kind.portfolio) {
            String extra=db.supplementJson(h.owner(),h.id());
            var supplement=extra==null ? new Supplement(List.of(),List.of()) : JSON.readValue(extra,Supplement.class);
            portfolio=new Portfolio(h.id(),h.asOf(),h.baseCurrency(),db.positions(h.owner(),h.id()),supplement.ledger,supplement.funds);
        }
        return new Parsed(portfolio,JSON.readValue(db.market(h),Portfolio.Market.class));
    }

    List<Series> observed(String owner, UUID conversation) {
        login(owner);
        return db.observed(owner,conversation,context(owner,conversation,false).grantVersion(),null);
    }

    private UUID observedGroup(String owner, UUID conversation, long grantVersion, UUID ref) {
        return db.observed(owner,conversation,grantVersion,ref).stream()
                .findFirst().orElseThrow(PrivateInputs::unavailable).groupRef();
    }

    PrivateInput inspect(String owner, UUID conversation, UUID id) {
        return describe(checked(owner,conversation,id,device(login(owner)),context(owner,conversation,false)));
    }

    private PrivateInput describe(Header h) {
        var state=h.revokedAt()!=null ? State.revoked : h.confirmedAt()!=null ? State.confirmed : State.pending;
        String notice=switch (h.kind()) {
            case portfolio -> "请核对原件中的证券、托管行、数量单位、现金与负债、报价币种、公司行动和时点。";
            case quote -> "请核对证券、原币、每单位乘数和未复权价格的观察时点。";
            case fx -> "请核对汇率方向，每一单位来源币兑换的目标币数量和时点。";
            case action -> "请核对生效时点、每旧股分配和拆合比例。";
            case filing -> "请核对原件、报告范围、期间和使用许可。";
        };
        if (state!=State.pending) return new PrivateInput(h.id(),1,h.kind(),state,h.expiresAt(),List.of());
        var checks=new ArrayList<String>();
        checks.add(notice);
        var pending=memory.get(h.id());
        if (pending!=null && pending.document()!=null)
            checks.add(pending.ownGrant() ? "仅确认自己制作的表格，所填数字将标记为未经核实。"
                    : "已提取原件候选，缺少已核定的主体或报表口径，不能参与计算。");
        if (pending!=null && !pending.ownGrant()) {
            if (pending.save) checks.add("仅在许可期限内保存提取候选和核对摘录，不保存原文件或整页文本。");
            if (h.allowExport()) checks.add("允许本人导出获准的候选结果。");
        }
        if (pending!=null && pending.document()!=null && pending.document().observe()) {
            checks.add(pending.document().seriesRef()==null ? "作为新的一组本人表格保存。"
                    : "请确认这份表格与所选旧表属于同一主体。");
            checks.add("授权本机在保存期内观察这份表格的变化。观察任务需另行确认，删除表格将撤销资料授权。");
        }
        if (pending!=null && pending.data.market()!=null) {
            var market=pending.data.market();
            checks.add("快照时点 "+market.asOf()+"。");
            if (h.baseCurrency()!=null) checks.add("报告币种 "+h.baseCurrency()+"，证券数量以单份为单位。");
            market.fx().stream().limit(6).forEach(fx -> checks.add("汇率方向 "+fx.from()+" → "+fx.to()+"。"));
        }
        checks.add("仅确认本人有权处理的材料。隐藏金额，不会发给模型。");
        return new PrivateInput(h.id(),1,h.kind(),state,h.expiresAt(),List.copyOf(checks));
    }

    private void require(Header h, Purpose purpose) {
        if (!rights.permits(h.owner(),h.rightsRef(),h.rightsVersion(),h.kind().name(),purpose,Access.OWNER_WEB))
            throw unavailable();
    }

    private Header checked(String owner, UUID conversation, UUID id, String device, Context current) {
        var temp=memory.get(id);
        var h=temp==null ? db.header(owner,conversation,id) : temp.header;
        if (h==null || !owner.equals(h.owner()) || !conversation.equals(h.conversationId())
                || h.grantVersion()!=current.grantVersion() || h.revokedAt()!=null || !h.expiresAt().isAfter(now()))
            throw unavailable();
        if (temp!=null && (device!=null && !device.equals(device(temp.session))
                || !owner.equals(accounts.owner(temp.session))
                || current.clearedAt()!=null && !current.clearedAt().isBefore(h.receivedAt()))) throw unavailable();
        if (h.confirmedAt()!=null) require(h,Purpose.DISPLAY);
        return h;
    }

    // SessionService has already written the Web message or the edited plain text in this transaction.
    private void admit(String owner, UUID conversation, UUID message, boolean plain, Instant expiry) {
        var previous=admissions.get(message);
        if (previous==null && admissions.size()>=4096) return;
        String revision=db.webRevision(owner,conversation,message);
        if (revision==null || previous!=null && (!plain || previous.revision.equals(revision))) return;
        if (plain && db.protectedMessage(message)) return;
        var next=new Admission(device(login(owner)),revision,expiry);
        boolean changed=previous==null ? admissions.putIfAbsent(message,next)==null : admissions.replace(message,previous,next);
        if (!changed) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status==STATUS_COMMITTED) return;
                if (previous==null) admissions.remove(message,next);
                else admissions.replace(message,next,previous);
            }
        });
    }

    @Transactional(propagation=Propagation.MANDATORY)
    public void bind(String owner, UUID conversationId, UUID messageId, List<UUID> refs) {
        if (!memory.isEmpty()) {
            // A later natural-language command runs without the HTTP request. Only a genuine message
            // admitted on this login can keep using a temporary input. No signature or cookie is persisted.
            var expiry=memory.values().stream().map(Temporary::header)
                    .filter(h -> h.confirmedAt()!=null && h.revokedAt()==null
                            && owner.equals(h.owner()) && conversationId.equals(h.conversationId()))
                    .map(Header::expiresAt).max(Instant::compareTo);
            expiry.ifPresent(until -> admit(owner,conversationId,messageId,refs==null || refs.isEmpty(),until));
        }
        if (refs==null || refs.isEmpty()) return;
        if (refs.size()>12 || refs.stream().anyMatch(Objects::isNull) || new HashSet<>(refs).size()!=refs.size())
            throw PrivateImport.invalid();
        var device=device(login(owner));
        var current=context(owner,conversationId,true);
        for (int i=0; i<refs.size(); i++) {
            var id=refs.get(i);
            var h=checked(owner,conversationId,id,device,current);
            if (h.confirmedAt()==null) throw unavailable();
            require(h,Purpose.CALCULATE);
            var temp=memory.get(id);
            if (db.bind(owner,conversationId,messageId,i,temp==null ? id : temp.slot,temp==null ? id : null)!=1)
                throw unavailable();
        }
    }

    public void checkOrigin(String owner, UUID conversationId, UUID ref, UUID messageId) {
        var current=context(owner,conversationId,false);
        if (!memory.containsKey(ref)) {
            checked(owner,conversationId,ref,null,current);
            return;
        }
        var admission=admissions.get(messageId);
        if (admission==null || !admission.expiresAt.isAfter(now())
                || !admission.revision.equals(db.webRevision(owner,conversationId,messageId))) throw unavailable();
        checked(owner,conversationId,ref,admission.device,current);
    }

    /** Only the current Web turn can discover new inputs. A fork, another turn, or a channel cannot inherit them. */
    public List<Material> bound(AgentTool.Scope scope) {
        if (!scope.allowed() || !scope.webOwner()) return List.of();
        var owner=scope.owner();
        var conversation=scope.conversationId();
        var slots=db.slots(owner,conversation,scope.turn().turnId());
        if (slots.isEmpty()) return List.of();
        var current=context(owner,conversation,false);
        if (current.grantVersion()!=scope.grantVersion() || !accounts.active(owner)) throw unavailable();
        return slots.stream().map(slot -> {
            var id=slot.inputId()!=null ? slot.inputId() : memory.values().stream()
                    .filter(temp -> temp.slot.equals(slot.id())).map(temp -> temp.header.id()).findFirst().orElseThrow(PrivateInputs::unavailable);
            return material(checked(owner,conversation,id,null,current),Purpose.CALCULATE);
        }).toList();
    }

    /** Serialize a result write with confirmation, hiding and revocation. Re-read the actual material
     * and recheck purpose after obtaining the locks. No upstream work while holding these locks. */
    @Transactional(propagation=Propagation.MANDATORY)
    public void lockForResult(String owner, UUID conversationId, Collection<UUID> grants) {
        context(owner,conversationId,true);
        var ids=grants.stream().distinct().sorted().toList();
        if (ids.isEmpty() || db.lockRights(owner,ids).size()!=ids.size()) throw unavailable();
    }

    /** Only the trusted result provider supplies this context. A browser always has to match the login too. */
    public Material read(String owner, UUID conversationId, UUID ref, String device, String purpose) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes) {
            var current=device(login(owner));
            if (device!=null && !device.equals(current)) throw unavailable();
            device=current;
        } else if (!accounts.active(owner)) throw unavailable();
        var h=checked(owner,conversationId,ref,device,context(owner,conversationId,false));
        var temp=memory.get(ref);
        if (!db.bound(owner,conversationId,temp==null ? ref : temp.slot)) throw unavailable();
        return material(h,switch (purpose) {
            case "display" -> Purpose.DISPLAY;
            case "calculate" -> Purpose.CALCULATE;
            case "export" -> Purpose.EXPORT;
            default -> throw unavailable();
        });
    }

    /** Without a custody account key a later confirmation in the same conversation invalidates refresh
     * of the old holdings. An unrelated login must never discover another session's temporary version. */
    public boolean newerPortfolio(String owner, UUID conversationId, UUID ref, String device) {
        var base=read(owner,conversationId,ref,device,"calculate");
        if (base.portfolio()==null) throw unavailable();
        var current=context(owner,conversationId,false);
        if (db.newerPortfolio(owner,conversationId,current.grantVersion(),base.confirmedAt())) return true;
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes) device=device(login(owner));
        var original=memory.get(ref);
        if (device==null && original!=null) device=device(original.session);
        if (device==null) return false;
        for (var candidate:memory.values()) {
            var h=candidate.header;
            if (!owner.equals(h.owner()) || !conversationId.equals(h.conversationId()) || h.kind()!=Kind.portfolio
                    || h.confirmedAt()==null || !h.confirmedAt().isAfter(base.confirmedAt()) || h.revokedAt()!=null) continue;
            try {
                require(checked(owner,conversationId,h.id(),device,current),Purpose.CALCULATE);
                return true;
            } catch (ResponseStatusException inaccessible) {
                // Another login, a withdrawal or an expired input cannot affect this view.
            }
        }
        return false;
    }

    /** For E's owner-only review projection. Never return candidates as accounting facts. */
    public Optional<FilingImport.Parsed> review(String owner, UUID conversationId, UUID ref, String device, String purpose) {
        var material=read(owner,conversationId,ref,device,purpose);
        if (!"filing".equals(material.kind())) throw unavailable();
        var temp=memory.get(ref);
        if (material.saved()) {
            var header=db.header(owner,conversationId,ref);
            if (header==null) throw unavailable();
            return filings.review(header,null,"export".equals(purpose));
        }
        if (temp==null || temp.document==null || temp.header.revokedAt()!=null) throw unavailable();
        return filings.review(temp.header,temp.document,"export".equals(purpose));
    }

    /** Never hand a model raw facts, ids or locations. The calculator checks E quality independently. */
    public List<Fact> facts(AgentTool.Scope scope) {
        return bound(scope).stream().filter(m -> "filing".equals(m.kind()))
                .flatMap(m -> facts(scope.owner(),scope.conversationId(),m.privateInputRef(),null,"calculate").stream())
                .toList();
    }

    public List<Fact> facts(String owner, UUID conversationId, UUID ref, String device, String purpose) {
        var material=read(owner,conversationId,ref,device,purpose);
        if (!"filing".equals(material.kind())) throw unavailable();
        if (material.saved()) return filings.saved(owner,ref,Purpose.valueOf(purpose.toUpperCase(Locale.ROOT)));
        var temp=memory.get(ref);
        if (temp==null || temp.document==null || temp.header.revokedAt()!=null) throw unavailable();
        return filings.temporary(temp.header,temp.document);
    }

    private Material material(Header h, Purpose purpose) {
        if (h.confirmedAt()==null) throw unavailable();
        require(h,Purpose.CALCULATE);
        if (purpose==Purpose.EXPORT) {
            if (!h.allowExport()) throw unavailable();
            require(h,Purpose.EXPORT);
        }
        var temporary=memory.get(h.id());
        var data=temporary==null ? restore(h) : temporary.data;
        return new Material(h.id(),h.kind().name(),data.portfolio(),data.market(),h.confirmedAt(),h.expiresAt(),
                h.privacyEpoch(),temporary==null,h.allowExport(),h.rightsRef());
    }

    @Transactional
    public long hide(String owner, UUID conversationId, UUID ref, String device) {
        var current=context(owner,conversationId,true);
        var h=checked(owner,conversationId,ref,device,current);
        var temp=memory.get(ref);
        if (h.kind()!=Kind.portfolio || h.confirmedAt()==null || !db.bound(owner,conversationId,temp==null ? ref : temp.slot))
            throw unavailable();
        if (temp==null) {
            var epoch=db.hide(owner,ref);
            if (epoch==null) throw unavailable();
            return epoch;
        }
        var hidden=new Header(owner,ref,conversationId,h.grantVersion(),h.kind(),h.importId(),h.confirmId(),h.fingerprint(),
                h.rightsRef(),h.rightsVersion(),h.privacyEpoch()+1,h.allowExport(),h.asOf(),h.baseCurrency(),
                h.receivedAt(),h.confirmedAt(),h.expiresAt(),null);
        replace(temp,new Temporary(hidden,temp.slot,temp.data,temp.document,temp.session,false,temp.bytes));
        return hidden.privacyEpoch();
    }

    @Transactional
    public PrivateInput revoke(String owner, UUID conversation, UUID ref) {
        var device=device(login(owner));
        if (db.lock(owner,conversation)==null) throw unavailable();
        var temp=memory.get(ref);
        var h=temp==null ? db.header(owner,conversation,ref) : temp.header;
        if (h==null || !owner.equals(h.owner()) || !conversation.equals(h.conversationId())
                || temp!=null && !device.equals(device(temp.session))) throw unavailable();
        if (temp==null) {
            forget(h);
            db.purgeResults(owner);
        }
        else if (h.revokedAt()==null) {
            if (h.rightsRef()!=null && temp.ownGrant()) rights.revoke(owner,h.rightsRef(),h.rightsVersion());
            // Keep only operation keys until expiry so a late upload retry cannot revive cancelled input.
            var tombstone=new Header(owner,ref,conversation,h.grantVersion(),h.kind(),h.importId(),h.confirmId(),
                    null,null,h.rightsVersion(),h.privacyEpoch()+1,false,null,null,h.receivedAt(),
                    h.confirmedAt(),h.expiresAt(),now());
            replace(temp,new Temporary(tombstone,temp.slot,null,null,temp.session,false,0));
        }
        return new PrivateInput(ref,1,h.kind(),State.revoked,h.expiresAt(),List.of());
    }

    private void forget(Header h) {
        if (db.revoke(h.owner(),h.id())==0) return;
        if (db.ownerGrant(h)) rights.revoke(h.owner(),h.rightsRef(),h.rightsVersion());
        db.forgetPositions(h.owner(),h.id());
        db.forgetSupplement(h.owner(),h.id());
        db.forgetMarket(h.owner(),h.id());
    }

    @Scheduled(fixedDelay=60000)
    public void expire() {
        if (!schema.isReady()) return;
        // A transaction interceptor would open the connection before the readiness check.
        try {
            tx.executeWithoutResult(status -> expireReady());
        } catch (CannotCreateTransactionException unavailable) {
            // A later outage is reported by /api/health. Retry the untouched batch on the next tick.
            System.getLogger(PrivateInputs.class.getName()).log(System.Logger.Level.WARNING,
                    "Could not start private input cleanup transaction. Will retry at the next interval.");
        }
    }

    private void expireReady() {
        var cutoff=now();
        admissions.values().removeIf(a -> !a.expiresAt.isAfter(cutoff));
        for (var temp:memory.values()) {
            var h=temp.header;
            boolean invalid=!h.expiresAt().isAfter(now());
            try { temp.session.getCreationTime(); }
            catch (IllegalStateException expired) { invalid=true; }
            if (invalid) {
                if (h.rightsRef()!=null && temp.ownGrant()) rights.revoke(h.owner(),h.rightsRef(),h.rightsVersion());
                release(temp);
            }
        }
        db.expired().forEach(this::forget);
        db.purgeResults(null);
    }
}
