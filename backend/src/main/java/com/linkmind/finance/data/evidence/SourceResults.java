package com.linkmind.finance.data.evidence;

import com.linkmind.conversation.result.*;
import com.linkmind.finance.data.instrument.Instruments.Match;
import com.linkmind.finance.data.source.*;
import com.linkmind.finance.data.source.Access.Purpose;
import com.linkmind.finance.input.PrivateInputs;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import static com.linkmind.finance.data.source.Access.OWNER_WEB;

/** Short-lived display results. V holds only the message binding. H remains the authority for any uploaded file. */
@Component
public final class SourceResults implements ResultProvider {
    private final SourceRights rights;
    private final PrivateInputs inputs;
    private final EvidenceStore store;
    private final ResultBindings bindings;
    private record Published(Receipt receipt,Map<String,FactRef> anchors) {}
    private final Map<ResultRef,Published> live=new ConcurrentHashMap<>();
    private static final Set<String> OUTPUT=Set.of("copy","print","export","speech");

    public SourceResults(SourceRights rights,PrivateInputs inputs,EvidenceStore store,ResultBindings bindings) {
        this.bindings=bindings;
        this.rights=rights;
        this.inputs=inputs;
        this.store=store;
    }

    @Override public String name() { return "financialSources"; }

    public record Page(int offset,int limit,String metric,String location,FactRef focus) {
        public Page(int offset,int limit,String metric,String location) { this(offset,limit,metric,location,null); }
        public Page {
            if (offset<0 || offset>50_000 || limit<1 || limit>60 || metric==null || metric.length()>128
                    || location==null || location.length()>160) throw new IllegalArgumentException("invalid_page");
        }
        boolean includes(Line line) {
            return (metric.isEmpty() || metric.equals(line.metric) || metric.equals(line.caption)) && (location.isEmpty() || line.locator.startsWith(location));
        }
    }

    public record Line(String subject,String metric,String period,String value,String unit,String quality,
                       String locator,String detail,String caption) {
        public Line(String subject,String metric,String period,String value,String unit,String quality,
                    String locator,String detail) {
            this(subject,metric,period,value,unit,quality,locator,detail,metric);
        }
        public Line {
            subject=clean(subject,180);
            metric=clean(metric,256);
            caption=clean(caption,256);
            period=clean(period,120);
            value=value==null?null:clean(value,180);
            unit=clean(unit,64);
            quality=clean(quality,220);
            locator=clean(locator,1024);
            detail=clean(detail,4096);
        }
        @Override public String toString() { return "[source line]"; }
    }

    public record Receipt(Instant asOf,KnowledgeView view,Instant expires,String title,String freshness,
                          Set<UUID> grants,List<Line> rows,List<UUID> materials,List<FactRef> stored,Page page) {
        public Receipt {
            grants=Set.copyOf(grants);
            rows=List.copyOf(rows);
            materials=List.copyOf(materials);
            stored=List.copyOf(stored);
            if ((!materials.isEmpty() || !stored.isEmpty()) && !rows.isEmpty() || rows.size()>4096
                    || !rows.isEmpty() && grants.isEmpty()) throw new IllegalArgumentException("invalid_result");
        }
        @Override public String toString() { return "[source receipt]"; }
        Receipt page(Page next) {
            return new Receipt(asOf,view,expires,title,freshness,grants,rows,materials,stored,next);
        }
    }

    private static final ReaderContext REVIEW=new ReaderContext("evidence",null,null,false);
    private record Selection(Receipt receipt,Visible row) {}

    private Selection resolveSelection(String owner,UUID conversation,UUID message,ResultLink.Selection selection) {
        if (selection==null || message==null || bindings.selection(owner,conversation,message).filter(selection::equals).isEmpty())
            throw denied();
        var ref=new ResultRef(owner,conversation,selection.resultId(),selection.rev(),null);
        var receipt=admit(ref,REVIEW);
        for (var id:receipt.materials) inputs.checkOrigin(owner,conversation,id,message);
        if (!receipt.grants.isEmpty() && !rights.allows(owner,receipt.grants,Purpose.REPLAY,OWNER_WEB)) throw denied();
        var cell=selection.cellId();
        if (cell==null) return new Selection(receipt,null);
        if (!"sources".equals(cell.dataset())) throw denied();
        for (var row:slice(ref,REVIEW,receipt).rows) {
            var projected=row.project();
            if (projected.id().equals(cell.row()) && projected.cells().containsKey(cell.column()))
                return new Selection(receipt,row);
        }
        throw denied();
    }

    public Receipt selected(String owner,UUID conversation,UUID message,ResultLink.Selection selection,Page page) {
        var selected=resolveSelection(owner,conversation,message,selection);
        var r=selected.receipt;
        if (selected.row==null) return r.page(page);
        var row=selected.row;
        if (page.offset()!=0 || !page.includes(row.line)) throw denied();
        return r.page(new Page(r.page.offset+row.index,1,r.page.metric,r.page.location,row.ref()));
    }

    /** For a selected cell only. An unbacked cell, an extraction candidate or an unsaved input
     * never becomes archival evidence. Preserve the original quality, including conflicts. */
    public List<Fact> selectedFacts(String owner,UUID conversation,UUID message,ResultLink.Selection selection) {
        var selected=resolveSelection(owner,conversation,message,selection);
        var row=selected.row;
        if (row==null || row.fact==null || !row.project().evidence().containsKey(selection.cellId().column())
                || row.fact.quality().presence()!=Quality.Presence.AVAILABLE) return List.of();
        var r=selected.receipt;
        var f=row.fact;
        if (!r.grants.contains(f.rightsRef())) throw denied();
        if (!r.materials.isEmpty()) {
            var id=f.ref().documentId();
            if (!r.materials.contains(id) || !inputs.read(owner,conversation,id,null,"display").saved()) return List.of();
        }
        var original=store.resolve(owner,f.ref(),r.asOf,r.view,Purpose.REPLAY,OWNER_WEB).orElseThrow(SourceResults::denied);
        if (!original.rightsRef().equals(f.rightsRef()) || original.rightsVersion()!=f.rightsVersion()) throw denied();
        return List.of(f);
    }

    public Runnable opening(ResultRef ref,Receipt receipt) {
        return ()->{
            if (!receipt.expires.isAfter(Instant.now())) throw denied();
            if (!receipt.grants.isEmpty()) inputs.lockForResult(ref.owner(),ref.conversationId(),receipt.grants);
            // Only keep opaque references. A later withdrawal must not move another fact into a selected cell.
            var anchors=receipt.materials.isEmpty()?Map.<String,FactRef>of():render(ref,REVIEW,receipt).anchors();
            var published=new Published(receipt,anchors);
            synchronized (live) {
                if (live.size()>=512 || live.values().stream().mapToLong(p->weight(p.receipt)).sum()+weight(receipt)>16_000_000L)
                    throw denied();
                if (live.putIfAbsent(ref,published)!=null) throw denied();
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status!=STATUS_COMMITTED) live.remove(ref,published);
                }
            });
        };
    }

    private static long weight(Receipt r) {
        return 128L+r.rows.stream().mapToLong(l->512L+l.locator.length()+l.detail.length()).sum();
    }

    @Scheduled(fixedDelay=30000)
    void cleanup() {
        Instant now=Instant.now();
        live.values().removeIf(p->!p.receipt.expires.isAfter(now));
    }

    private Receipt admit(ResultRef ref,ReaderContext reader) {
        var published=live.get(ref);
        if (published==null) throw denied();
        var receipt=published.receipt;
        if (!receipt.expires.isAfter(Instant.now()) || reader.destinationRef()!=null) throw denied();
        boolean exporting=OUTPUT.contains(reader.purpose());
        if (!exporting && !Set.of("display","evidence").contains(reader.purpose())) throw denied();
        if (!receipt.grants.isEmpty() && (!rights.allows(ref.owner(),receipt.grants,Purpose.DISPLAY,OWNER_WEB)
                || exporting && !rights.allows(ref.owner(),receipt.grants,Purpose.EXPORT,OWNER_WEB))) throw denied();
        for (var id:receipt.materials) {
            var m=inputs.read(ref.owner(),ref.conversationId(),id,reader.device(),exporting?"export":"display");
            if (!"filing".equals(m.kind()) || exporting && !m.exportAllowed() || !receipt.grants.contains(m.rightsRef()))
                throw denied();
        }
        if (!receipt.stored.isEmpty()) stored(ref,receipt,reader);
        return receipt;
    }

    private List<Fact> stored(ResultRef ref,Receipt receipt,ReaderContext reader) {
        var facts=store.resolveAll(ref.owner(),receipt.stored,receipt.asOf,receipt.view,
                OUTPUT.contains(reader.purpose())?Purpose.EXPORT:Purpose.DISPLAY,OWNER_WEB);
        if (facts.stream().anyMatch(f->f.time().privateImport() || !receipt.grants.contains(f.rightsRef()))) throw denied();
        var checked=EvidenceComparison.reconcile(facts);
        if (checked.size()!=receipt.stored.size()) throw denied();
        return checked;
    }

    @Override public Optional<Access> access(ResultRef ref,ReaderContext reader) {
        try {
            var receipt=admit(ref,reader);
            return Optional.of(new Access(ref.resultId(),"base",0,ref.resultId().toString(),
                    receipt.expires.atOffset(ZoneOffset.UTC),false));
        } catch (IllegalArgumentException | ResponseStatusException unavailable) {
            return Optional.empty();
        }
    }

    private record Entry(Line line,Fact fact) {}
    private record Visible(int index,Line line,Fact fact) {
        String id() { return "r"+index; }
        String evidenceId() { return "e"+index; }
        FactRef ref() { return fact==null?null:fact.ref(); }
        Projection.Row project() {
            var cells=new LinkedHashMap<>(Map.of("subject",line.subject,"field",line.caption,"period",line.period,
                    "unit",line.unit,"status",line.quality));
            if (line.value!=null) cells.put("value",line.value);
            var missing=line.value==null?Map.of("value",line.quality):Map.<String,String>of();
            var refs=line.value==null?Map.of("field",evidenceId()):Map.of("field",evidenceId(),"value",evidenceId());
            return new Projection.Row(id(),cells,missing,refs);
        }
    }

    private record Slice(List<Visible> rows,boolean more) {
        Map<String,FactRef> anchors() {
            var refs=new HashMap<String,FactRef>();
            for (var row:rows) if (row.ref()!=null) refs.put(row.id(),row.ref());
            return Map.copyOf(refs);
        }
    }

    private Slice slice(ResultRef ref,ReaderContext reader,Receipt r) {
        var page=render(ref,reader,r);
        var published=live.get(ref);
        if (published==null || published.receipt!=r ||
                !r.materials.isEmpty() && !page.anchors().equals(published.anchors)) throw denied();
        return page;
    }

    private Slice render(ResultRef ref,ReaderContext reader,Receipt r) {
        var rows=new ArrayList<Visible>();
        var page=r.page;
        int skip=page.offset;
        var purpose=OUTPUT.contains(reader.purpose())?"export":"display";
        for (int i=0;i<Math.max(1,r.materials.size());i++) {
            Stream<Entry> content;
            if (!r.materials.isEmpty()) {
                var id=r.materials.get(i);
                String label="材料 "+(i+1);
                var parsed=inputs.review(ref.owner(),ref.conversationId(),id,reader.device(),purpose);
                content=parsed.isPresent()?parsed.get().candidates().stream().map(c->new Entry(candidate(label,c),null)):
                        inputs.facts(ref.owner(),ref.conversationId(),id,reader.device(),purpose)
                                .stream().map(f->new Entry(fact(label,f),f));
            } else if (!r.stored.isEmpty()) {
                content=stored(ref,r,reader).stream().map(f->new Entry(fact(f.evidence().sourceFamily(),f),f));
            } else content=r.rows.stream().map(line->new Entry(line,null));
            for (var it=content.iterator();it.hasNext();) {
                var entry=it.next();
                if (!page.includes(entry.line)) continue;
                if (skip>0) { skip--; continue; }
                if (rows.size()==page.limit) return new Slice(rows,true);
                var row=new Visible(rows.size(),entry.line,entry.fact);
                if (page.focus!=null && !page.focus.equals(row.ref())) throw denied();
                rows.add(row);
            }
        }
        if (page.focus!=null && rows.isEmpty()) throw denied();
        return new Slice(rows,false);
    }

    @Override public Projection project(ResultRef ref,ReaderContext reader,ResultLink link) {
        var r=admit(ref,reader);
        var part=slice(ref,reader,r);
        var rows=new ArrayList<Projection.Row>();
        var evidence=new ArrayList<Projection.Evidence>();
        for (var row:part.rows) {
            rows.add(row.project());
            evidence.add(new Projection.Evidence(row.evidenceId(),row.line.locator));
        }
        var columns=List.of(column("subject","标的或材料"),column("field","字段"),column("period","期间或时点"),
                column("value","数值或原文"),column("unit","单位与币种"),column("status","核验状态"));
        String text=r.title;
        if (rows.isEmpty() && (!r.materials.isEmpty() || !r.rows.isEmpty() || !r.stored.isEmpty()))
            text+=" 当前范围没有可展示的原行，请核对页码、期间或字段。";
        if (part.more && r.page.focus==null) text+=" 本页仅列部分结果，可继续从第 "+(r.page.offset+rows.size()+1)+" 行查看。";
        var labels=r.grants.isEmpty()?List.<String>of():rights.db().currentBatch(ref.owner(),r.grants).stream()
                .map(g->clean(rights.policy(g).attribution(),256)).distinct().sorted().toList();
        var datasets=rows.isEmpty()?Map.<String,Projection.Dataset>of():Map.of("sources",new Projection.Dataset(columns,rows));
        return new Projection(1,link,ref.resultId(),r.asOf.atOffset(ZoneOffset.UTC),r.freshness,false,labels,
                text,null,datasets,List.of(),evidence,null);
    }

    @Override public Optional<Projection.Detail> evidence(ResultRef ref,ReaderContext reader,String item) {
        var r=admit(ref,reader);
        return slice(ref,reader,r).rows.stream().filter(row->row.evidenceId().equals(item))
                .map(Visible::line).map(line->new Projection.Detail(item,line.locator+"\n"+line.detail+"\n"+line.quality))
                .findFirst();
    }

    private static Projection.Column column(String id,String label) {
        return new Projection.Column(id,"text",null,"text",label,null);
    }
    private static String clean(String text,int limit) {
        if (text==null || text.isBlank()) return "未注明";
        String s=text.replaceAll("[\\p{Cc}\\p{Cf}]+"," ").replace('<','＜').replace('>','＞').strip();
        if (s.isEmpty()) return "未注明";
        return s.length()>limit?s.substring(0,limit-1)+"…":s;
    }

    private static String period(Fact.Period p) {
        return p==null?"待核对":(p.start()==null?"":p.start()+" 至 ")+p.end()+" · "+p.basis();
    }

    private static String measure(String unit,String currency) {
        return (currency==null || "N/A".equals(currency)?"":currency+" · ")+Objects.toString(unit,"待核");
    }

    private static String quality(Quality q) {
        String state=switch(q.presence()) {
            case AVAILABLE -> q.verified()?"来源列示":"待核对";
            case MISSING -> "缺失";
            case UNKNOWN -> "未知";
            case FAILED -> "读取失败";
            case DENIED -> "未获授权";
            case UNSUPPORTED -> "不支持";
        };
        if (q.flags().contains(Quality.Flag.STALE)) state+=" · 非实时";
        if (q.flags().contains(Quality.Flag.PARTIAL)) state+=" · 部分缺失";
        if (q.flags().contains(Quality.Flag.CONFLICT)) state+=" · 存在冲突";
        if (q.reason()==null) return state;
        String why=switch(q.reason()) {
            case "missing_item_time" -> "缺少该证券的成交时间";
            case "missing_group" -> "来源未返回该证券";
            case "missing_session" -> "未返回该交易时段";
            case "empty_group" -> "期间内无记录";
            case "duplicate_group","duplicate_date" -> "来源返回重复记录";
            case "trading_state_not_confirmed" -> "交易状态未确认";
            case "unknown_delay" -> "延迟未知";
            case "delayed_feed","bmp_delayed" -> "延迟行情";
            case "old_or_unconfirmed_tick" -> "成交时间过早或未确认";
            case "daily_reference_not_intraday" -> "日参考汇率";
            case "adjustment_anchor_not_confirmed" -> "复权锚点未经证实";
            case "verify_original_and_fiscal_basis" -> "需核对原报和财年口径";
            case "catalog_date_only" -> "仅有公开日期";
            case "attachment_index" -> "附件目录";
            case "supplied_table" -> "本人提供";
            case "not_reported" -> "原表未列示";
            case "conflicting_releases" -> "原件数值不一致";
            default -> q.reason();
        };
        return state+" · "+why;
    }

    private static Line candidate(String label,FilingImport.Candidate c) {
        return new Line(label,c.metric(),period(c.period()),c.raw(),measure(c.unit(),c.currency()),quality(c.quality()),
                c.locator(),Objects.toString(c.excerpt(),"")+" · 仅供核对。原列示 "+Objects.toString(c.raw(),"缺失")
                +" · 倍率 "+Objects.toString(c.scale(),"未知")+" · 方向 "+c.sign()+" · 精度 "+Objects.toString(c.decimals(),"未知")
                +" · 分类 "+Objects.toString(c.taxonomy(),"待核")+" · 维度 "+new TreeMap<>(c.dimensions()));
    }

    private static Line fact(String label,Fact f) {
        var e=f.evidence();
        return new Line(label,f.metric(),period(f.period()),f.value()==null?f.text():f.value(),measure(f.unit(),f.currency()),
                quality(f.quality()),e.locator(),Objects.toString(e.excerpt(),"")+" · 原列示 "+Objects.toString(f.raw(),"缺失")
                +" × "+f.scale()+" · "+f.sign()+" · 精度 "+Objects.toString(f.decimals(),"未知")+" · 范围 "+f.scope()
                +" · "+f.attribution()+" · "+f.taxonomy()+" "+f.taxonomyVersion()+" · "+new TreeMap<>(f.dimensions())
                +" · 来源版 "+e.sourceVersion()+" · 提取版 "+e.extractorVersion()+" · 收到 "+f.time().receivedAt()
                +" · 已确认 "+Objects.toString(f.time().confirmedAt(),"未注明"));
    }

    public static Line identity(Match m) {
        String kind=m.subject().securityId()==null?"发行人":m.subject().listingId()==null?"证券类别":"上市柜台";
        return new Line(m.label(),kind,m.validFrom()+" 至 "+Objects.toString(m.validTo(),"有效期未止"),
                Objects.toString(m.symbol(),kind),m.currency(),Objects.toString(m.assetType(),kind)+" · "+Objects.toString(m.venue(),"")
                +(m.ratio()==null?"":" · 每凭证对应 "+m.ratio()+" 股"),"身份关系与生效时间",String.join(" · ",m.locators()));
    }

    public static List<Line> observed(String label,ReadResult.Item item,List<Query.Field> fields) {
        var f=item.fields();
        if (item.time()==null) return List.of(new Line(label,"查询结果",null,null,null,quality(item.quality()),"数据缺口",item.quality().reason()));
        var detail="版本 "+item.sourceVersion()+" · 收到 "+item.time().receivedAt()+" · "+new TreeMap<>(f);
        String day=f.getOrDefault("observedAt",f.getOrDefault("end",f.getOrDefault("observedOn",f.get("filedOn"))));
        if (f.containsKey("observedAt")) {
            String session=switch(f.getOrDefault("session","")) {
                case "regular" -> "常规时段";
                case "pre" -> "盘前";
                case "post" -> "盘后";
                case "overnight" -> "夜盘";
                default -> "时段未知";
            };
            String zone=f.getOrDefault("zone","UTC");
            day=Instant.parse(day).atZone(ZoneId.of(zone)).toOffsetDateTime()+" · "+session;
        }
        if (f.containsKey("start")) day=f.get("start")+" 至 "+day;
        if (f.containsKey("form")) return List.of(new Line(label,f.getOrDefault("metric",f.get("form")),day,
                f.getOrDefault("value",f.getOrDefault("file",item.sourceVersion())),measure(f.getOrDefault("unit","申报"),f.get("currency")),
                quality(item.quality()),item.locator(),detail));
        var result=new ArrayList<Line>();
        for (var field:fields) {
            var value=f.get(field.metric());
            var unit=switch(field.unit()) {
                case "fx" -> f.get("quote")+"/"+f.get("base");
                case "money","price" -> f.get("currency");
                case "shares" -> "股";
                case "ratio" -> "小数率";
                default -> field.unit();
            };
            var caption=switch(field.metric()) {
                case "price" -> "daily".equals(f.get("session"))?"收盘价":"最新成交价";
                case "previousClose" -> "前收盘价";
                case "open" -> "开盘价";
                case "high" -> "最高价";
                case "low" -> "最低价";
                case "change" -> "涨跌额";
                case "changeRate" -> "涨跌幅（小数）";
                case "volume" -> "成交量";
                case "turnover" -> "成交额";
                case "revenue" -> "营业收入";
                case "netIncome" -> "合并净利润";
                case "parentNetIncome" -> "归母净利润";
                case "liabilities" -> "负债合计";
                case "assets" -> "资产总计";
                case "equity" -> "所有者权益合计";
                case "operatingCash" -> "经营活动现金流量净额";
                case "capitalPayments" -> "购建固定资产等支付的现金";
                case "distributionsAndInterest" -> "分配股利、利润或偿付利息支付的现金";
                case "rate" -> "日参考汇率";
                default -> field.metric();
            };
            result.add(new Line(label,field.metric(),day,value,unit,value==null?"该字段缺失":quality(item.quality()),
                    item.locator(),detail,caption));
        }
        return List.copyOf(result);
    }

    private static IllegalArgumentException denied() { return new IllegalArgumentException("source_result_unavailable"); }
}
