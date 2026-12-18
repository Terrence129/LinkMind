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
type Account = {actorId?:string; application:string; name?:string; id:string};
type Profile = {id:string; name:string; kind?:string; kinds?:string[]; aliases?:string[]; size?:number; episodes?:number;
    basis?:'confirmed'|'owner'|'reciprocal'; accounts:Account[]};
type Platforms = Record<string,{label:string; idType:string}>;
type Overview = {
    platforms?: Platforms;
    profiles?: Profile[];
    topics: {id:string; title:string; size:number; related:string[]}[];
    experiences?: Experience[];
    moreExperiences?: boolean;
    background: Fact[];
    voice?: {itemId:string; revision:number; statement:string; approved:boolean}[];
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

function MemoryRow({f,entity,inTopic,openTopic,platformName}: {
    platformName:(app:string)=>string;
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

function VoiceNotes({notes,onChange}:{notes:NonNullable<Overview['voice']>;onChange:()=>void}) {
    const [error,setError]=useState('');
    async function approve(n:NonNullable<Overview['voice']>[number],approved:boolean) {
        setError('');
        try { await post(`/memory/voice/${n.itemId}/${n.revision}`,{approved}); }
        catch (e) { setError(errorMessage(e)); }
        onChange();
    }
    return <details className="settings-disclosure" open>
        <summary><Icon name="person"/>说话习惯 · {notes.length}</summary>
        <div className="memory-body">
            <p>助手在你自己的聊天里按这些习惯说话。勾选后，代你和别人聊天时也会用上。要修改或忘掉，直接在私聊里说。</p>
            {notes.map(n=><label key={n.itemId} className="settings-row">
                <input type="checkbox" checked={n.approved} onChange={e=>approve(n,e.target.checked)}/>
                <span className="settings-label">{n.statement}</span>
            </label>)}
            {error && <p role="alert">{error}</p>}
        </div>
    </details>;
}

const memoryViews = [
    ['记忆','book'], ['档案','archive'], ['身份','group'], ['设置','sliders'],
] as const;
type View = typeof memoryViews[number][0];

function channelLabels(platforms:Platforms={}) {
    const platformName=(app:string)=>platforms[app]?.label || app;
    const idLabel=(app:string)=>platforms[app]?.idType || 'ID';
    const accountLabel=(a:Account)=>[platformName(a.application),a.name && a.name!==a.id && a.name,
        idLabel(a.application)+' '+a.id].filter(Boolean).join(' · ');
    const profileSummary=(p:Profile)=>p.accounts.length ? p.accounts.map(accountLabel).join('、') : p.aliases?.join('、');
    return {platformName,idLabel,accountLabel,profileSummary};
}

function linkReason(p:Profile) {
    if (p.basis==='confirmed') return '你已确认';
    if (p.basis==='owner') return '你曾介绍';
    if (p.basis==='reciprocal') return '双方自述相互印证';
    return '';
}

function Accounts({profile,onChange,accountLabel}:{profile:Profile;onChange?:()=>void;accountLabel:(a:Account)=>string}) {
    const [busy,setBusy]=useState(false);
    const [error,setError]=useState('');
    async function detach(a:Account) {
        if (!a.actorId || !window.confirm('解除「'+profile.name+'」与 '+accountLabel(a)+' 的关联？原始记录会保留。')) return;
        setBusy(true);
        setError('');
        try {
            await post('/memory/identities/'+a.actorId+'/unlink');
            onChange?.();
        } catch(failure) {
            setError(errorMessage(failure));
        } finally {
            setBusy(false);
        }
    }
    return <>
        {profile.accounts.map(a=><div className="memory-account" key={a.actorId || a.application+a.id}>
            <span>{accountLabel(a)}</span>
            {onChange && a.actorId && <button className="memory-action" disabled={busy} onClick={()=>detach(a)}
                aria-label={'解除关联 '+accountLabel(a)}>解除关联</button>}
        </div>)}
        {error && <p role="alert">{error}</p>}
    </>;
}

function Identities({open,focus}:{open:(person:string)=>void;focus:string}) {
    const [search,setSearch]=useState('');
    const [notice,setNotice]=useState('');
    const [directoryVersion,resetDirectory]=useState(0);
    const {data,error,refresh}=usePolling<{profiles:Profile[];platforms?:Platforms}>('/memory/overview?view=identities');
    const {accountLabel}=channelLabels(data?.platforms);
    const query=search.trim().toLowerCase();
    const people=data?.profiles.filter(p=>[p.name,...p.accounts.map(accountLabel)]
        .some(value=>value.toLowerCase().includes(query)));
    const featured=people?.find(p=>p.id===focus);
    return <>
        <div className="memory-tools">
            <h3>已关联的人{people && <span> {people.length}</span>}</h3>
            <button className="memory-action" onClick={refresh}><Icon name="rewind"/>刷新</button>
        </div>
        <p>同一个人的账号一起显示。关联仅用于回忆，不改变各会话的分享权限。</p>
        <IdentitySettings platforms={data?.platforms} key={directoryVersion} onChange={()=>{setNotice('关联已更新');refresh();}}/>
        {notice && <p role="status">{notice}</p>}
        {!!data?.profiles.length && <div className="memory-directory">
            <label><Icon name="search"/><input aria-label="查找关联身份" type="search" placeholder="搜索称呼、昵称或账号 ID"
                value={search} onChange={e=>setSearch(e.target.value)}/></label>
        </div>}
        {error ? <p role="alert">{error} <button onClick={refresh}>重试</button></p>
            : !people ? <p role="status">正在读取关联身份…</p>
            : !people.length ? <p className="settings-empty">{query?'没有匹配的身份':'还没有关联身份。选择两个账号就能建立同一份档案。'}</p>
            : <div className="settings-card memory-people">
                {(featured ? [featured,...people.filter(p=>p!==featured)] : people).map(p=>
                    <section key={p.id}>
                        <button className="memory-person" onClick={()=>open(p.id)}>
                            <ChannelAvatar faces={[{name:p.name}]}/>
                            <strong>{p.name}</strong><span>{linkReason(p)}</span><Icon name="chevron"/>
                        </button>
                        <Accounts accountLabel={accountLabel} profile={p} onChange={()=>{
                            resetDirectory(v=>v+1);
                            setNotice('已解除关联，原始记录已保留');
                            refresh();
                        }}/>
                    </section>)}
            </div>}
    </>;
}

export function MemorySettings() {
    const [cursors, setCursors] = useState<string[]>([]);
    const [entity,setEntity] = useState('');
    const [subject,setSubject] = useState('');
    const [offset,setOffset] = useState(0);
    const [reading,setReading] = useState(false);
    const [directory,setDirectory] = useState<Overview[]>([]);
    const [filter,setFilter] = useState('');
    const [search,setSearch] = useState('');
    const [view,setView] = useState<View>('记忆');
    const [focus,setFocus] = useState('');
    const polling=useContext(PollingEnabled);
    const top = useRef<HTMLDivElement>(null);
    const detail = !!(entity || subject);
    const browsing = view==='档案' && !detail;
    const after = cursors.at(-1);
    const params = new URLSearchParams();
    if (after) params.set('after',after);
    if (!detail) params.set('view',browsing?'catalog':'notes');
    if (browsing && directory.length) params.set('cursor',directory.at(-1)!.nextDirectory!);
    if (browsing && filter) params.set('filter',filter);
    if (entity) params.set('entity',entity);
    if (subject) params.set('topic',subject);
    if (offset) params.set('offset',String(offset));
    const {data: page, error, refresh} = usePolling<Overview>('/memory/overview?' + params,detail || browsing || view==='记忆');
    const {platformName,accountLabel,profileSummary}=channelLabels(page?.platforms);
    const profile=page?.profiles?.find(p=>p.id===entity);
    const selected=page?.topics?.find(t=>t.id===subject);
    const title=profile?.name || selected?.title;
    function returnToTop() {
        top.current?.closest('.settings-page')?.scrollTo(0,0);
        top.current?.focus({preventScroll:true});
    }
    function openTopic(id:string,person='') {
        setEntity(person); setSubject(id); setCursors([]); setOffset(0); setReading(false);
        returnToTop();
    }
    function switchView(next:View,person='') {
        setView(next);
        setFocus(person);
        setDirectory([]);
        setFilter(''); setSearch('');
        openTopic('');
        refresh();
    }
    const pages=browsing && page ? [...directory,page] : [];
    const profiles=new Map(pages.flatMap(p=>(p.profiles ?? []).map(profile=>[profile.id,profile] as const)));
    const topics=new Map(pages.flatMap(p=>p.topics.map(topic=>[topic.id,topic] as const)));
    const next = page?.nextAfterItemId;
    return <div className="memory-overview" ref={top} tabIndex={-1}>
        <div className="settings-segments" role="group" aria-label="记忆视图">
            {memoryViews.map(([name,icon])=>
                <button key={name} className="settings-segment" aria-pressed={view===name}
                    onClick={()=>switchView(name)}><Icon name={icon}/>{name}</button>)}
        </div>
        <div className="memory-controls" hidden={view!=='设置'}>
            <PollingEnabled.Provider value={polling && view==='设置'}>
                <OrganizationSettings onChange={refresh}/>
                <ExplorationSettings/>
            </PollingEnabled.Provider>
        </div>
        {view==='身份' && !detail && <Identities focus={focus} open={id=>openTopic('',id)}/>}
        {(view==='记忆' || browsing || detail) && <>
        {detail && <div className="memory-tools">
            <button className="memory-action" onClick={()=>openTopic('')}><Icon name="back"/>返回{view}</button>
            {title && !!page?.revisions.length && <button className="settings-button" aria-pressed={reading} onClick={()=>setReading(!reading)}>
                <Icon name="book"/>{reading ? '返回列表' : '连续阅读本页'}
            </button>}
        </div>}
        {browsing && <form className="memory-directory" onSubmit={e=>{
            e.preventDefault(); setFilter(search.trim()); setDirectory([]);
        }}>
            <footer>
                <label><Icon name="search"/><input type="search" value={search} onChange={e=>setSearch(e.target.value)}
                    placeholder="搜索名称、账号 ID 或记忆内容" aria-label="搜索档案与主题" maxLength={160}/></label>
                <button className="settings-button ink" type="submit">查找</button>
                {filter && <button type="button" onClick={()=>{setSearch('');setFilter('');setDirectory([]);}}>清除</button>}
            </footer>
        </form>}
        {error ? <p role="alert">{error} <button className="settings-button" onClick={refresh}>重试</button></p>
        : !page ? <p role="status">正在读取记忆…</p> : browsing ? <>
            {filter && <p role="status">与「{filter}」相关的档案和主题</p>}
            {profiles.size>0 && <>
                <h3>对象档案</h3>
                <div className="settings-card">
                    {Array.from(profiles.values()).map(p=><button key={p.id} className="settings-row memory-link" onClick={()=>openTopic('',p.id)}>
                        {p.accounts.length ? <ChannelAvatar faces={[{name:p.name}]}/> : <Icon name="archive"/>}
                        <span className="settings-label"><strong>{p.name}</strong>
                            {profileSummary(p) && <small>{profileSummary(p)}</small>}
                        </span><Icon name="chevron"/>
                    </button>)}
                </div>
            </>}
            {topics.size>0 && <>
                <h3>主题</h3>
                <div className="settings-card">
                    {Array.from(topics.values()).map(t=><button key={t.id} className="settings-row memory-link" onClick={()=>openTopic(t.id)}>
                        <Icon name="book"/><span className="settings-label">{t.title}</span><Icon name="chevron"/>
                    </button>)}
                </div>
            </>}
            {!profiles.size && !topics.size && <p className="settings-empty">{filter?'没有匹配的档案或主题':'这组记忆还没有档案或主题'}</p>}
            {page.nextDirectory && <footer>
                <button onClick={()=>setDirectory([...directory,page])}>加载更多档案和主题</button>
            </footer>}
        </> : <>
        {!detail && !after && !!page.voice?.length && <VoiceNotes notes={page.voice} onChange={refresh}/>}
        {!detail && !after && !!page.background?.length && <details className="settings-disclosure">
            <summary><Icon name="person"/>基本认识 · {page.background.length}</summary>
            <div className="memory-body">
                <p>本人私聊默认带上这些背景。群聊和对外草稿另按授权取用。</p>
                {page.background.map(f=><p key={f.itemId}>{f.statement}</p>)}
            </div>
        </details>}
        {detail && !title && <p role="status">这份资料已变更或失效，请返回重新选择。</p>}
        {profile && <div className="memory-profile settings-card">
            <div className="memory-tools">
                <h3>{profile.name}</h3>
                {profile.basis && <button className="memory-action" onClick={()=>switchView('身份',profile.id)}>
                    <Icon name="group"/>管理关联</button>}
            </div>
            <p>{[linkReason(profile),profile.size+' 条认识',profile.episodes+' 段经历'].filter(Boolean).join(' · ')}</p>
            {!!profile.aliases?.length && <p>其他提法 · {profile.aliases.join('、')}</p>}
            <Accounts accountLabel={accountLabel} profile={profile}/>
        </div>}
        {selected && <>
            <h3>{selected.title}</h3>
            {!!selected.related.length && <footer>{page.topics.filter(t=>selected.related.includes(t.id)).map(t=>
                <button className="settings-button" key={t.id} onClick={()=>openTopic(t.id)}>相关 · {t.title}</button>)}</footer>}
        </>}
        {!detail && <div className="memory-tools"><h3>长期记忆</h3>
            <button className="memory-action" onClick={refresh}><Icon name="rewind"/>刷新</button></div>}
        {reading && title && page.revisions.length ? <article className="memory-reading">
            <Suspense fallback="正在排版…">
                <Markdown skipHtml allowedElements={['h2','h3','strong','blockquote','p']}>{readingPage(page,entity)}</Markdown>
            </Suspense>
        </article> : page.revisions.length ? <div className="settings-card">
            {page.revisions.map(f=><MemoryRow platformName={platformName} key={f.itemId} f={f} entity={entity} inTopic={!!subject} openTopic={openTopic}/>)}
        </div> : <p className="settings-empty">{profile?.basis && !after ? '账号已关联，还没有可显示的长期记忆。' : '当前没有更多有效记忆'}</p>}
        <footer>
            {after && <button onClick={()=>{setCursors(cursors.slice(0,-1));returnToTop();}}>上一页</button>}
            {next && <button onClick={()=>{setCursors([...cursors,next]);returnToTop();}}>下一页</button>}
        </footer>
        {detail && (!!page.experiences?.length || offset>0) && <>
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
const displayName = (a: Actor) => a.name && a.name !== a.account ? a.name : a.confirmedName || '暂未获取昵称';

function IdentitySettings({onChange,platforms}: {onChange: () => void;platforms?:Platforms}) {
    const {platformName,idLabel}=channelLabels(platforms);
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
    const apps = new Set([...all.map(a=>a.application),...(data?.groups ?? []).map(g=>g.application)]);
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
        <summary><Icon name="plus"/>关联账号</summary>
        <div className="memory-body">
        <section className="identity-picker" aria-label="跨平台账号">
            <p>先选一个账号，再切换平台选择同一个人。关联不会改变分享权限。</p>
            <div className="identity-platforms" role="group" aria-label="平台">
                {['',...apps].map(app => <button key={app} aria-pressed={platform===app}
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
            {platform && rooms.length>0 && <div className="identity-rooms" role="group" aria-label={platformName(platform)+'群聊'}>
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
                                <small className="identity-id">{a.threadOnly?'会话 ID':idLabel(a.application)} · {a.account}</small>
                                <small>{[a.friend?'好友':'',...a.groups.map(g=>g.title)].filter(Boolean).join(' · ') || a.matter}</small>
                                {a.confirmedName && <small>已确认 · {a.confirmedName}</small>}
                                {a.linkedName && <small>{a.basis==='owner'?'你介绍过':'双方自述相互印证'} · {a.linkedName}</small>}
                            </span>
                            {a.id || a.contact ? <input type="checkbox" checked={checked} disabled={saving || (!checked && selected.length===2)}
                                onChange={()=>{
                                    if (checked) {select(selected.filter(x=>actorKey(x)!==actorKey(a)));setName('');}
                                    else {
                                        select([...selected,a]);
                                        if (!selected.length && platform) filter('');
                                        if (a.confirmedName || selected[0]?.confirmedName)
                                            setName(a.confirmedName || selected[0].confirmedName!);
                                    }
                                }}/> : <small>等待同步账号标识</small>}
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
