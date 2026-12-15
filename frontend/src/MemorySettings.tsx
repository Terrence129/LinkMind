import {ChannelAvatar} from './ChannelAvatar';
import {Icon} from './WorkspaceControls';
import {lazy, Suspense, useContext, useRef, useState} from 'react';
import {errorMessage, post} from './api';
import {PollingEnabled, usePolling} from './usePolling';

const basis = {note: '笔记', direct: '直接陈述', reported: '转述', observed: '观察', inferred: '推测'};
type Fact = {
    itemId: string; revision: number; statement: string; occurredAt?:string; conflictsWith?: string[];
    entities?: {via?:'subject'|'participant'|'speaker'|'evidence'; id:string; name:string; role:string; kind?:string; kinds?:string[]; basis:keyof typeof basis; episodeId?:string}[];
    collaboration?: {basis: keyof typeof basis; speaker?: string; assistantSpeaker?:boolean; application?:string;
        additionalEvidence?: {speaker: string; quote: string}[]};
};
type Experience = {experience?:string; occurredAt:string; quote:string; sourceId:string; application?:string; speaker?:string; ownerSpeaker?:boolean; assistantSpeaker?:boolean};
type Overview = {
    profiles?: {id:string; name:string; kinds?:string[]; aliases?:string[]; size:number; episodes:number;
        accounts:{application:string; name:string; id:string}[]}[];
    topics: {id:string; title:string; size:number; related:string[]}[];
    experiences?: Experience[];
    moreExperiences?: boolean;
    background: Fact[];
    revisions: (Fact & {topicId?: string; topic?: string; quote?: string})[];
    nextAfterItemId?: string; nextDirectory?: string;
};

const Markdown = lazy(() => import('react-markdown'));

// Only our template supplies markup. Quotes and names are untrusted text.
function readingPage(page: Overview, entity: string) {
    const text = (value: string) => value.trim().replaceAll(/\s+/g, ' ').replaceAll(/[!-/:-@[-`{-~]/g, '\\$&');
    const lines: string[] = [];
    const profile = page.profiles?.find(p=>p.id===entity);
    lines.push('### 当前认识');
    for (const fact of page.revisions) {
        const subject = fact.entities?.find(e=>e.id===entity);
        const label = fact.collaboration?.basis ?? subject?.basis ?? fact.entities?.[0]?.basis ?? 'note';
        const author = fact.collaboration?.speaker;
        lines.push('**' + basis[label] + (author ? ' · ' + text(author) : '') + (subject?.role ? ' · '+text(subject.role) : '') +
            (fact.conflictsWith?.length ? ' · 待核实' : '') + '**　' + text(fact.statement));
        const parties = fact.entities?.filter(e=>e.id!==entity && e.via!=='speaker' && e.via!=='evidence');
        if (profile && parties?.length)
            lines.push(parties.map(e=>text(e.name+(e.role?' · '+e.role:''))).join('、'));
        if (fact.quote) lines.push('> ' + text(fact.quote));
        for (const extra of fact.collaboration?.additionalEvidence ?? [])
            lines.push('> ' + text(extra.speaker + ' · ' + extra.quote));
    }
    if (page.experiences?.length) lines.push('### 共同经历');
    for (const e of page.experiences ?? []) {
        const author = e.assistantSpeaker ? '助手' : e.ownerSpeaker ? '本人' : e.speaker || '本人提供的资料';
        lines.push('**' + text(new Date(e.occurredAt).toLocaleString() + ' · ' + author) + '**　' + text(e.experience || e.quote));
        if (e.experience) lines.push('> ' + text(e.quote));
    }
    return lines.join('\n\n');
}

function MemoryRow({f,entity,inTopic,openTopic}: {
    f:Overview['revisions'][number]; entity:string; inTopic:boolean; openTopic:(id:string,person?:string)=>void;
}) {
    const subject=f.entities?.find(e=>e.id===entity);
    const label=f.collaboration?.basis ?? subject?.basis ?? f.entities?.[0]?.basis ?? 'note';
    const links=f.entities?.filter(e=>e.id!==entity && e.via!=='evidence' && e.via!=='speaker');
    const sources=f.entities?.filter(e=>e.id!==entity && (e.via==='evidence' || e.via==='speaker'));
    return <div className="settings-row memory-fact">
        <div className="settings-label">
            <div className="memory-meta">
                {!inTopic && (f.topicId ? <button className="memory-topic" onClick={()=>openTopic(f.topicId ?? '')}>{f.topic || '查看主题'}</button> : <span>未归类</span>)}
                {f.occurredAt && <time dateTime={f.occurredAt}>{new Date(f.occurredAt).toLocaleDateString('zh-CN')}</time>}
                {f.collaboration?.assistantSpeaker && <span>助手发言</span>}
                {subject?.role && <span>{subject.role}</span>}
                {(label==='inferred' || label==='reported') && <span>{basis[label]}</span>}
                {!!f.conflictsWith?.length && <strong>说法不一，待核实</strong>}
            </div>
            {f.statement}
            {!!links?.length && <div className="memory-links">
                {links
                    .map((e,i)=><button key={e.id+i} className="memory-tag" title={e.role} onClick={()=>openTopic('',e.id)}>{e.name}{entity && e.role && ` · ${e.role}`}</button>)}
            </div>}
            {f.quote && <details>
                <summary>查看依据</summary>
                <small>{[f.collaboration?.application && platformName(f.collaboration.application),f.collaboration?.speaker,
                    basis[label]].filter(Boolean).join(' · ')}</small>
                {!!sources?.length && <div className="memory-links">{sources.map((e,i)=>
                    <button key={e.id+i} onClick={()=>openTopic('',e.id)}>{e.name} · {e.role}</button>)}</div>}
                <blockquote>{f.quote}</blockquote>
                {f.collaboration?.additionalEvidence?.map((e,i)=><blockquote key={i}>{e.speaker} · {e.quote}</blockquote>)}
                {f.entities?.map((e,i)=><small key={e.id+i}>{e.name}{e.role && ' · '+e.role}</small>)}
            </details>}
        </div>
    </div>;
}

export function MemorySettings() {
    const [cursors, setCursors] = useState<string[]>([]);
    const [entity,setEntity] = useState('');
    const [subject,setSubject] = useState('');
    const [offset,setOffset] = useState(0);
    const [reading,setReading] = useState(false);
    const [directory,setDirectory] = useState<string[]>([]);
    const [filter,setFilter] = useState('');
    const [search,setSearch] = useState('');
    const [view,setView] = useState<'全部记忆' | '档案与主题' | '管理'>('全部记忆');
    const polling=useContext(PollingEnabled);
    const top = useRef<HTMLDivElement>(null);
    const detail = !!(entity || subject);
    const browsing = view==='档案与主题' && !detail;
    const after = cursors.at(-1);
    const params = new URLSearchParams();
    if (after) params.set('after',after);
    if (browsing && directory.length) params.set('cursor',directory.at(-1)!);
    if (browsing && filter) params.set('filter',filter);
    if (entity) params.set('entity',entity);
    if (subject) params.set('topic',subject);
    if (offset) params.set('offset',String(offset));
    const {data: page, error, refresh} = usePolling<Overview>('/memory/overview?' + params,view!=='管理');
    const profile=page?.profiles?.find(p=>p.id===entity);
    const selected=page?.topics.find(t=>t.id===subject);
    const title=profile?.name || selected?.title;
    function returnToTop() {
        top.current?.closest('.settings-page')?.scrollTo(0,0);
        top.current?.focus({preventScroll:true});
    }
    function openTopic(id:string,person='') {
        setEntity(person); setSubject(id); setCursors([]); setOffset(0); setReading(false);
        returnToTop();
    }
    const next = page?.nextAfterItemId;
    return <div className="memory-overview" ref={top} tabIndex={-1}>
        <div className="settings-segments" role="group" aria-label="记忆视图">
            {(['全部记忆','档案与主题','管理'] as const).map(name=>
                <button key={name} className="settings-segment" aria-pressed={view===name}
                    onClick={()=>{setView(name);openTopic('');}}>{name}</button>)}
        </div>
        <div className="memory-controls" hidden={view!=='管理'}>
            <PollingEnabled.Provider value={polling && view==='管理'}>
                <OrganizationSettings onChange={refresh}/>
                <IdentitySettings onChange={refresh}/>
                <ExplorationSettings/>
            </PollingEnabled.Provider>
        </div>
        {view!=='管理' && <>
        {detail && <div className="memory-tools">
            <button className="memory-action" onClick={()=>openTopic('')}><Icon name="back"/>返回{view}</button>
            {title && <button className="settings-button" aria-pressed={reading} onClick={()=>setReading(!reading)}>
                <Icon name="book"/>{reading ? '返回列表' : '连续阅读本页'}
            </button>}
        </div>}
        {browsing && <form className="memory-directory" onSubmit={e=>{
            e.preventDefault(); setFilter(search.trim()); setDirectory([]);
        }}>
            <footer>
                <label><Icon name="search"/><input type="search" value={search} onChange={e=>setSearch(e.target.value)}
                    placeholder="按名称或记忆内容查找" aria-label="搜索档案与主题" maxLength={160}/></label>
                <button className="settings-button ink" type="submit">查找</button>
                {filter && <button type="button" onClick={()=>{setSearch('');setFilter('');setDirectory([]);}}>清除</button>}
            </footer>
        </form>}
        {error ? <p role="alert">{error} <button className="settings-button" onClick={refresh}>重试</button></p>
        : !page ? <p role="status">正在读取记忆…</p> : browsing ? <>
            {filter && <p role="status">与「{filter}」相关的档案和主题</p>}
            {!!page.profiles?.length && <>
                <h3>对象档案</h3>
                <div className="settings-card">
                    {page.profiles.map(p=><button key={p.id} className="settings-row memory-link" onClick={()=>openTopic('',p.id)}>
                        <Icon name="archive"/><span className="settings-label"><strong>{p.name}</strong>
                            <small>{p.accounts.length ? p.accounts.map(a=>[platformName(a.application),a.name!==p.name && a.name,a.id].filter(Boolean).join(' · ')).join('、')
                                : p.kinds?.join(' · ')}</small>
                        </span><Icon name="chevron"/>
                    </button>)}
                </div>
            </>}
            {!!page.topics.length && <>
                <h3>主题</h3>
                <div className="settings-card">
                    {page.topics.map(t=><button key={t.id} className="settings-row memory-link" onClick={()=>openTopic(t.id)}>
                        <Icon name="book"/><span className="settings-label">{t.title}</span><Icon name="chevron"/>
                    </button>)}
                </div>
            </>}
            {!page.profiles?.length && !page.topics.length && <p className="settings-empty">{filter?'没有匹配的档案或主题':'这组记忆还没有档案或主题'}</p>}
            {(directory.length>0 || page.nextDirectory) && <>
                <p>目录按记忆分组，同一档案可能在多组出现。打开即可查看完整档案。</p>
                <footer>
                    <button disabled={!directory.length} type="button" onClick={()=>{setDirectory(directory.slice(0,-1));returnToTop();}}>上一组</button>
                    <button disabled={!page.nextDirectory} type="button" onClick={()=>{setDirectory([...directory,page.nextDirectory!]);returnToTop();}}>下一组</button>
                </footer>
            </>}
        </> : <>
        {!detail && !after && !!page.background.length && <details className="settings-disclosure">
            <summary><Icon name="person"/>基本认识 · {page.background.length}</summary>
            <div className="memory-body">
                <p>本人私聊默认带上这些背景。群聊和对外草稿另按授权取用。</p>
                {page.background.map(f=><p key={f.itemId}>{f.statement}</p>)}
            </div>
        </details>}
        {detail && !title && <p role="status">这份资料已变更或失效，请返回重新选择。</p>}
        {profile && <div className="memory-profile">
            <h3>{profile.name}</h3>
            <p>{profile.size} 条认识 · {profile.episodes} 段经历</p>
            {!!profile.aliases?.length && <p>其他提法 · {profile.aliases.join('、')}</p>}
            {!!profile.kinds?.length && <p>分类 · {profile.kinds.join(' · ')}</p>}
            {profile.accounts.map(a=><p key={a.application+a.id}>{platformName(a.application)} · {a.name} · {a.id}</p>)}
        </div>}
        {selected && <>
            <h3>{selected.title}</h3>
            {!!selected.related.length && <footer>{page.topics.filter(t=>selected.related.includes(t.id)).map(t=>
                <button className="settings-button" key={t.id} onClick={()=>openTopic(t.id)}>相关 · {t.title}</button>)}</footer>}
        </>}
        {!detail && <div className="memory-tools"><h3>长期记忆</h3>
            <button className="memory-action" onClick={refresh}><Icon name="rewind"/>刷新</button></div>}
        {reading && title ? <article className="memory-reading">
            <Suspense fallback="正在排版…">
                <Markdown skipHtml allowedElements={['h2','h3','strong','blockquote','p']}>{readingPage(page,entity)}</Markdown>
            </Suspense>
        </article> : page.revisions.length ? <div className="settings-card">
            {page.revisions.map(f=><MemoryRow key={f.itemId} f={f} entity={entity} inTopic={!!subject} openTopic={openTopic}/>)}
        </div> : <p className="settings-empty">当前没有更多有效记忆</p>}
        <footer>
            {after && <button onClick={()=>{setCursors(cursors.slice(0,-1));returnToTop();}}>上一页</button>}
            {next && <button onClick={()=>{setCursors([...cursors,next]);returnToTop();}}>下一页</button>}
        </footer>
        {detail && <>
            {!(reading && title) && <>
            <h3>共同经历与依据</h3>
            <p>按时间倒序，显示仍有依据的原话。助手的说法与本人陈述分开标注。</p>
            <div className="settings-card">
                {page.experiences?.map((event,i)=><div key={event.sourceId+i} className="settings-row">
                    <div className="settings-label">
                        <small>{new Date(event.occurredAt).toLocaleString()} · {event.assistantSpeaker?'助手':event.ownerSpeaker?'本人':event.speaker || '本人提供的资料'}
                            {event.application && ' · '+platformName(event.application)}</small>
                        {event.experience ? <>{event.experience}<details><summary>查看原话</summary>{event.quote}</details></> : event.quote}
                    </div>
                </div>)}
                {!page.experiences?.length && <p className="settings-empty">暂无可用原话</p>}
            </div>
            </>}
            <footer>
                {offset>0 && <button onClick={()=>setOffset(offset-50)}>较新经历</button>}
                {page.moreExperiences && <button onClick={()=>setOffset(offset+50)}>更早经历</button>}
            </footer>
        </>}
        </>}
        </>}
    </div>;
}

type Organization = {
    enabled:boolean;
    coverage:{total:number; organized:number; reviewed:number; pending:number; failed:number};
    routes:{turn:string; provider:string; model:string}[];
    plan?:{provider:string; model:string; daily:number; remaining:number};
};

function OrganizationSettings({onChange}:{onChange:()=>void}) {
    const [open,setOpen]=useState(false);
    const [busy,setBusy]=useState(false);
    const [failure,setFailure]=useState('');
    const path='/memory/organization';
    const {data,error,refresh}=usePolling<Organization>(path,open);
    async function change(form?:FormData) {
        setBusy(true);
        setFailure('');
        try {
            if (form) await post(path,{turn:form.get('turn'),daily:Number(form.get('daily')),total:Number(form.get('total'))});
            else await post(path+'/pause',{});
            refresh();
        } catch (e) { setFailure(errorMessage(e)); }
        finally { setBusy(false); }
    }
    const stats=data?.coverage;
    return <details className="settings-disclosure" onToggle={e=>setOpen(e.currentTarget.open)}>
        <summary><Icon name="activity"/>整理进度与历史复查</summary>
        <div className="memory-body">
        {open && !data && !error && <p role="status">正在读取整理进度…</p>}
        {stats && <div role="status">
            <h4>当前有效 {stats.total} 条</h4>
            <label>已归入主题 <span>{stats.organized} / {stats.total}</span>
                <progress max={stats.total || 1} value={stats.organized}/></label>
            <label>已分析对象 <span>{stats.reviewed} / {stats.total}</span>
                <progress max={stats.total || 1} value={stats.reviewed}/></label>
            <p>待处理 {stats.pending} 条 · 失败 {stats.failed} 条</p>
            <p>分析过的记忆不一定需要建档。待处理只统计已排队的任务。</p>
        </div>}
        {data && !data.enabled && <p>后台整理已关闭。</p>}
        {data?.plan && <p>{data.plan.provider} · {data.plan.model} 每天最多 {data.plan.daily} 条，剩余 {data.plan.remaining} 条。</p>}
        {data?.enabled && !data.plan?.remaining && (data.routes.length ?
            <form className="memory-review" onSubmit={e=>{e.preventDefault();void change(new FormData(e.currentTarget));}}>
                <p>开启后，每天将尚未分析对象或满 30 天的记忆及相关内容交给所选模型复查，可能产生费用。总条数用完自动停止。条数与调用次数可能不同。</p>
                <label>复查模型<select required name="turn" defaultValue="">
                    <option value="" disabled>选择用过的模型</option>
                    {data.routes.map(r=><option key={r.turn} value={r.turn}>{r.provider} · {r.model}</option>)}
                </select></label>
                <label>每日上限<input type="number" required name="daily" min="1" max="20" defaultValue="5"/></label>
                <label>本次总条数<input type="number" required name="total" min="1" max="10000" defaultValue="30"/></label>
                <button className="settings-button" disabled={busy}>开启历史复查</button>
            </form> : <p>完成一次普通聊天后即可选择复查模型。</p>)}
        {!!data?.plan?.remaining && <><p>停止后不再安排新任务，已排队的任务仍会完成。</p>
            <button className="settings-button" disabled={busy} onClick={()=>change()}>停止安排复查</button></>}
        {(error || failure) && <p role="alert">{failure || error}</p>}
        <footer><button className="settings-button" onClick={()=>{refresh();onChange();}}>刷新进度和资料</button></footer>
        </div>
    </details>;
}

type Directory = {accounts: Actor[]; groups: {id:string; title:string; application:string; unavailable:boolean}[]};
type Actor = {id?: string; contact?: {thread:string; account:string}; friend: boolean; threadOnly: boolean; groups: {id:string; title:string}[]; application: string; name: string; matter: string; account: string; confirmedName?: string; basis?: string; linkedName?: string};

const actorKey = (a: Actor) => a.id || [a.application,a.contact?.thread,a.account].join(':');
const platformName = (app: string) => app === 'wechat' ? '微信' : app === 'douyin' ? '抖音' : app;
const displayName = (a: Actor) => a.name && a.name !== a.account ? a.name : a.confirmedName || '暂未获取昵称';

function IdentitySettings({onChange}: {onChange: () => void}) {
    const [open, setOpen] = useState(false);
    const [selected, select] = useState<Actor[]>([]);
    const [name, setName] = useState('');
    const [search, setSearch] = useState('');
    const [platform, setPlatform] = useState('');
    const [group, setGroup] = useState('');
    const [limit, setLimit] = useState(30);
    const [saving, setSaving] = useState(false);
    const [failure, setFailure] = useState('');
    const path = '/memory/identities';
    const {data, error, refresh} = usePolling<Directory>(path + '/directory', open);
    const all = data?.accounts ?? [];
    const accounts = all.filter(a => !platform || a.application === platform);
    const rooms = (data?.groups ?? []).filter(g=>!platform || g.application===platform)
        .sort((a,b)=>a.title.localeCompare(b.title,'zh'));
    const counts = new Map<string,number>();
    for (const a of accounts) for (const g of a.groups) counts.set(g.id,(counts.get(g.id) ?? 0)+1);
    const unavailable = rooms.filter(r=>r.unavailable && (!group || group===r.id));
    const query = search.trim().toLowerCase();
    const matches = accounts.filter(a => (!group || (group === 'friends' ? a.friend : group === 'linked'
        ? a.confirmedName || a.linkedName : a.groups.some(g => g.id === group)))
        && [a.name,a.account,a.confirmedName,a.linkedName,a.matter,...a.groups.map(g => g.title)]
            .some(v => v?.toLowerCase().includes(query)))
        .sort((a,b) => Number(!!b.id)-Number(!!a.id) || displayName(a).localeCompare(displayName(b),'zh'));
    function filter(app:string, category='') {
        if (platform!==app) setSearch('');
        setPlatform(app);
        setGroup(category);
        setLimit(30);
    }

    async function save(actor?: Actor) {
        if (actor && !window.confirm('解除 '+displayName(actor)+'（'+actor.account+'）的关联？原始记录会保留。')) return;
        setSaving(true);
        setFailure('');
        try {
            if (actor) await post(path + '/' + actor.id + '/unlink');
            else await post(path, {first: selected[0].id, second: selected[1].id,
                firstContact:selected[0].contact, secondContact:selected[1].contact, name: name.trim()});
            select([]);
            setName('');
            refresh();
            onChange();
        } catch (failure) {
            setFailure(errorMessage(failure));
        } finally {
            setSaving(false);
        }
    }

    return <details className="settings-disclosure" onToggle={event => setOpen(event.currentTarget.open)}>
        <summary><Icon name="group"/>核对跨平台身份</summary>
        <div className="memory-body">
        <section className="identity-picker" aria-label="跨平台账号">
            <p>先选一个账号，再切换平台选择同一个人。关联不会改变分享权限。</p>
            <div className="identity-platforms" role="group" aria-label="平台">
                {['','wechat','douyin'].map(app => <button key={app} aria-pressed={platform===app}
                    onClick={() => filter(app)}>{platformName(app) || '全部'} {data && <span>{all.filter(a=>!app || a.application===app).length}</span>}</button>)}
            </div>
            <div className="identity-filters">
                <select aria-label="按好友或群聊筛选" value={group} onChange={e=>filter(platform,e.target.value)}>
                    <option value="">全部账号</option>
                    <option value="friends">我的好友</option>
                    <option value="linked">已关联</option>
                    <optgroup label="群聊">
                        {rooms.map(r=><option key={r.id} value={r.id}>{r.title}（{r.unavailable?'暂不可用':counts.get(r.id) ?? 0}）</option>)}
                    </optgroup>
                </select>
                <input type="search" aria-label="查找账号" placeholder="搜索昵称、ID 或群名" value={search}
                    onChange={e=>{setSearch(e.target.value);setLimit(30);}}/>
            </div>
            {platform==='douyin' && rooms.length>0 && <div className="identity-rooms" role="group" aria-label="抖音群聊">
                {rooms.map(r=><button key={r.id} aria-pressed={group===r.id}
                    onClick={()=>{setSearch('');filter(platform,group===r.id?'':r.id);}}>
                    {r.title} · {r.unavailable?'暂不可用':counts.get(r.id) ?? 0}
                </button>)}
            </div>}
            {selected.length>0 && <div className="identity-selection">
                <strong>已选 {selected.length}/2</strong>
                {selected.map(a=><button key={actorKey(a)} disabled={saving} onClick={()=>select(selected.filter(x=>actorKey(x)!==actorKey(a)))}
                    aria-label={'移除 '+displayName(a)}>{platformName(a.application)} · {displayName(a)} · {a.account} ×</button>)}
                {selected.length===2 && <>
                    <input aria-label="统一称呼" placeholder="统一称呼" maxLength={256} value={name} onChange={e=>setName(e.target.value)}/>
                    <button className="settings-button ink" disabled={!name.trim() || saving} onClick={()=>save()}>确认是同一个人</button>
                </>}
            </div>}
            {open && !data && !error && <p role="status">正在读取好友和群成员…</p>}
            {data && <div className="identity-count"><span role="status">{matches.length} 个账号 · {rooms.length} 个群聊</span>
                <button onClick={refresh}>刷新列表</button></div>}
            {unavailable.length>0 && <p role="status">{unavailable.map(g=>g.title).join('、')} 暂时无法获取群成员，请稍后刷新列表。</p>}
            {data && !matches.length && !unavailable.length && <p>{search || group ? '没有匹配的账号。' : '暂无'+platformName(platform)+'账号，请在 Channel 检查登录和好友同步。'}
                {(search || group) && <button onClick={()=>{filter(platform);setSearch('');}}>清除筛选</button>}</p>}
            {!!matches.length && <div className="settings-card">
                {matches.slice(0,limit).map(a=>{
                    const checked=selected.some(x=>actorKey(x)===actorKey(a));
                    const title=displayName(a);
                    return <div className="identity-row" key={actorKey(a)} data-checked={checked}>
                        <label>
                            <ChannelAvatar faces={[{name:title==='暂未获取昵称'?'':title}]}/>
                            <span className="identity-info">
                                <strong>{title}</strong> <small>{platformName(a.application)}</small>
                                <small className="identity-id">{a.threadOnly?'会话 ID':a.application==='douyin'?'UID':'ID'} · {a.account}</small>
                                <small>{[a.friend?'好友':'',...a.groups.map(g=>g.title)].filter(Boolean).join(' · ') || a.matter}</small>
                                {a.confirmedName && <small>已确认 · {a.confirmedName}</small>}
                                {a.linkedName && <small>{a.basis==='owner'?'你介绍过':'双方自述相互印证'} · {a.linkedName}</small>}
                            </span>
                            {a.id || a.contact ? <input type="checkbox" checked={checked} disabled={saving || (!checked && selected.length===2)}
                                onChange={()=>select(checked?selected.filter(x=>actorKey(x)!==actorKey(a)):[...selected,a])}/> : <small>等待同步 UID</small>}
                        </label>
                        {(a.confirmedName || a.linkedName) && <button disabled={saving} onClick={()=>save(a)}>解除关联</button>}
                    </div>;
                })}
            </div>}
            {matches.length>limit && <button onClick={()=>setLimit(limit+30)}>加载更多（还剩 {matches.length-limit}）</button>}
            {error && <button onClick={refresh}>重新加载</button>}
        </section>
        {(failure || error) && <p role="alert">{failure || error}</p>}
        </div>
    </details>;
}

type Preference = {
    revision: number; mode: 'ASK' | 'INTERACTION' | 'IDLE'; independent?: boolean | null;
    dailyLimit: number; dailyUsd: number; learnSnapshots: boolean;
};
type Exploration = {
    preference: Preference;
    usage: {attempts: number; used: number; saved: number; status?: string; lastAt?: string};
};

const progress: Record<string,string> = {
    RESERVED: '已预留费用', PROFILE: '查看过资料', POSTS: '查看过朋友圈', SKIP: '这次无需查看',
    UNAVAILABLE: '暂时无法读取', UNPRICED: '模型价格未知，已暂停', UNKNOWN_COST: '用量未知，保留预留额',
    BUDGET: '费用不足以预留下一次调用', LIMIT: '已达今日上限',
    WAITING: '等待合适的机会', CANCELLED: '已停止'
};

function ExplorationSettings() {
    const path = '/memory/exploration';
    const [open, setOpen] = useState(false);
    const {data, setData, error, refresh} = usePolling<Exploration>(path, open, 15000);
    const [draft, setDraft] = useState<Preference>();
    const [failure, setFailure] = useState('');
    const [saving, setSaving] = useState(false);
    const p = draft ?? data?.preference;
    const usage = data?.usage;
    const stale = draft && data && draft.revision !== data.preference.revision;

    async function save(value: Preference) {
        setSaving(true);
        setFailure('');
        try {
            setData(await post<Exploration>(path, value));
            setDraft(undefined);
        } catch (e) {
            setFailure(errorMessage(e));
            refresh();
        } finally {
            setSaving(false);
        }
    }

    return <details className="settings-disclosure" onToggle={e => setOpen(e.currentTarget.open)}>
        <summary><Icon name="sliders"/>主动探索与预算</summary>
        <div className="memory-body">
        <p>在好友会话配置里同时允许查看资料和从私聊中学习，助手才能在后台查看并记住可见内容。平台可能保留访问记录。不会主动发消息。</p>
        {p && usage && <form onSubmit={e => {e.preventDefault(); void save(p);}}>
            <div className="settings-card">
                <label className="settings-row">何时了解近况
                    <select value={p.mode} disabled={saving} onChange={e => setDraft({...p, mode: e.target.value as Preference['mode']})}>
                        <option value="ASK">只在我问时</option>
                        <option value="INTERACTION">有新交流时</option>
                        <option value="IDLE">有新交流或空闲时</option>
                    </select>
                </label>
                <label className="settings-row">
                    <span className="settings-label">整理新查看的资料和动态
                        <small>仅处理已允许学习的好友。新快照交给后台判断是否长期保留，模型费用另计，不含在探索预算内。关闭后停止新增整理任务。</small>
                    </span>
                    <input type="checkbox" checked={!!p.learnSnapshots} disabled={saving}
                        onChange={e=>setDraft({...p,learnSnapshots:e.target.checked})}/>
                </label>
                {p.mode === 'IDLE' && <div className="settings-row">
                    <div className="settings-label">空闲时，也可以探索与你暂时无关的兴趣吗？
                        <small>仍限获准的好友和预算。未答复时只关注与你有关的事。</small>
                    </div>
                    <select disabled={saving} aria-label="独立兴趣" value={String(p.independent ?? '')}
                        onChange={e => setDraft({...p, independent: e.target.value === '' ? null : e.target.value === 'true'})}>
                        <option value="">以后再说</option><option value="true">允许</option><option value="false">不允许</option>
                    </select>
                </div>}
                {p.mode !== 'ASK' && <>
                    <label className="settings-row">每日最多判断几次
                        <input required type="number" min="1" max="24" value={p.dailyLimit || ''} disabled={saving}
                            onChange={e => setDraft({...p,dailyLimit:Number(e.target.value)})}/>
                    </label>
                    <label className="settings-row">每日探索预算（美元）
                        <input required type="number" min="0.0001" max="10" step="0.0001" value={p.dailyUsd || ''} disabled={saving}
                            onChange={e => setDraft({...p,dailyUsd:Number(e.target.value)})}/>
                    </label>
                </>}
            </div>
            <p>今日判断 {usage.attempts} 次，保存 {usage.saved} 条来源。估算含预留 ${usage.used.toFixed(6)}，UTC 零点重置。
                {usage.status && progress[usage.status]}{usage.lastAt && ' · '+new Date(usage.lastAt).toLocaleString()}</p>
            <p>仅计算后台探索判断。按渠道模型最大输入和 512 个输出 token 预留，收到用量后结算。聊天和常规记忆整理另计。</p>
            <div className="settings-actions">
                <button className="settings-button" type="submit" disabled={saving || !draft || !!stale}>保存</button>
                {draft && <button className="settings-button" type="button" disabled={saving} onClick={() => {setDraft(undefined);setFailure('');refresh();}}>放弃修改</button>}
                {data && data.preference.mode !== 'ASK' && <button className="settings-button" type="button" disabled={saving}
                    onClick={() => save({...data.preference,mode:'ASK'})}>暂停后台探索</button>}
            </div>
            {stale && <p role="alert">其他窗口已更新偏好，请放弃修改后重新核对。</p>}
        </form>}
        {(failure || error) && <p role="alert">{failure || error}</p>}
        </div>
    </details>;
}
