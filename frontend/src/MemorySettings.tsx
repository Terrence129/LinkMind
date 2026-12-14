import {ChannelAvatar} from './ChannelAvatar';
import {lazy, Suspense, useState} from 'react';
import {errorMessage, post} from './api';
import {usePolling} from './usePolling';

const basis = {note: '笔记', direct: '直接陈述', reported: '转述', observed: '观察', inferred: '推测'};
type Fact = {
    itemId: string; revision: number; statement: string; conflictsWith?: string[];
    entities?: {id:string; name:string; role:string; basis:keyof typeof basis; episodeId?:string}[];
    collaboration?: {basis: keyof typeof basis; speaker?: string;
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
function readingPage(title: string, page: Overview) {
    const text = (value: string) => value.trim().replaceAll(/\s+/g, ' ').replaceAll(/[!-/:-@[-`{-~]/g, '\\$&');
    const lines = ['## ' + text(title), '### 当前认识'];
    for (const fact of page.revisions) {
        const label = fact.collaboration?.basis ?? fact.entities?.[0]?.basis ?? 'note';
        const author = fact.collaboration?.speaker;
        lines.push('**' + basis[label] + (author ? ' · ' + text(author) : '') +
            (fact.conflictsWith?.length ? ' · 待核实' : '') + '**　' + text(fact.statement));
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

export function MemorySettings() {
    const [cursors, setCursors] = useState<string[]>([]);
    const [entity,setEntity] = useState('');
    const [subject,setSubject] = useState('');
    const [offset,setOffset] = useState(0);
    const [reading,setReading] = useState(false);
    const [directory,setDirectory] = useState<string[]>([]);
    const [filter,setFilter] = useState('');
    const [search,setSearch] = useState('');
    const after = cursors.at(-1);
    const params = new URLSearchParams();
    if (after) params.set('after',after);
    if (!entity && directory.length) params.set('cursor',directory.at(-1)!);
    if (!entity && filter) params.set('filter',filter);
    if (entity) params.set('entity',entity);
    if (subject) params.set('topic',subject);
    if (offset) params.set('offset',String(offset));
    const {data: page, error, refresh} = usePolling<Overview>('/memory/overview?' + params);
    if (error) return <div role="alert">{error} <button onClick={refresh}>重试</button></div>;
    const profile=page?.profiles?.find(p=>p.id===entity);
    function openTopic(id:string,person='') {
        setEntity(person); setSubject(id); setCursors([]); setOffset(0);
    }
    const related=page?.topics?.find(t=>t.id===subject)?.related ?? [];
    const title = profile?.name || page?.topics.find(t=>t.id===subject)?.title;
    const next = page?.nextAfterItemId;
    const topics = new Map<string, Overview['revisions']>();
    for (const fact of page?.revisions ?? []) {
        const topic = fact.topicId || '未归类';
        topics.set(topic, [...(topics.get(topic) ?? []), fact]);
    }
    return <div className="memory-overview">
        <h3>基本认识</h3>
        <p>本人私聊默认带上这些背景，只在相关时使用。群聊和对外草稿另按授权取用。</p>
        <div className="settings-card">
            {!page && <p role="status">正在读取记忆…</p>}
            {page?.background.map(f => <div key={f.itemId} className="settings-row">{f.statement}</div>)}
            {page && !page.background.length && <p className="settings-empty">暂时没有默认背景</p>}
        </div>
        <ExplorationSettings/>
        <IdentitySettings onChange={refresh}/>
        <OrganizationSettings onChange={refresh}/>
        {!entity && <form className="memory-directory" onSubmit={e=>{
            e.preventDefault();
            setFilter(search.trim());
            setDirectory([]);
            openTopic('');
        }}>
            <h3>档案与主题目录</h3>
            <footer>
                <input type="search" value={search} onChange={e=>setSearch(e.target.value)} placeholder="查找称呼、主题或记忆正文" aria-label="搜索档案与主题" maxLength={160}/>
                <button type="submit">查找</button>
                {filter && <button type="button" onClick={()=>{
                    setSearch(''); setFilter(''); setDirectory([]); openTopic('');
                }}>清除</button>}
            </footer>
            {page && (directory.length>0 || page.nextDirectory) && <>
                <p>目录每页按 48 条认识归组。同一对象可能出现在多页，选中后可查看完整档案。</p>
                <footer>
                    <button type="button" disabled={!directory.length} onClick={()=>setDirectory(directory.slice(0,-1))}>上一组</button>
                    <button type="button" disabled={!page.nextDirectory} onClick={()=>setDirectory([...directory,page.nextDirectory!])}>下一组</button>
                </footer>
            </>}
            {filter && page && !page.profiles?.length && !page.topics.length && <p role="status">这组没有匹配的档案或主题。</p>}
        </form>}
        <h3>对象档案</h3>
        <p>从不同话题中查看同一个人、宠物或项目的近况和经历。关联账号不会改变分享权限。</p>
        <select aria-label="选择对象档案" value={entity} onChange={e=>openTopic('',e.target.value)}>
            <option value="">全部对象</option>
            {page?.profiles?.map(p=><option key={p.id} value={p.id}>{p.name}{entity ? ' · '+p.size+' 条' : ''}{p.accounts.length?' · '+p.accounts[0].id:''}</option>)}
            {entity && !profile && <option value={entity}>{page?'档案已变更或失效':'正在读取…'}</option>}
        </select>
        {profile && <div className="settings-card">
            <h4>{profile.name} · {profile.size} 条认识 · {profile.episodes} 段经历</h4>
            {!!profile.aliases?.length && <p>也叫 {profile.aliases.join('、')}</p>}
            {!!profile.kinds?.length && <p>分类 · {profile.kinds.join(' · ')}</p>}
            {profile.accounts.map(a=><div key={a.application+a.id} className="settings-row">
                {platformName(a.application)} · {a.name} · {a.id}
            </div>)}
            <footer><button onClick={()=>openTopic('')}>返回全部记忆</button></footer>
        </div>}
        {!entity && <><h3>主题资料</h3>
        <p>选择一个主题，查看当前认识和一起经历过的事。可以在私聊中纠正或要求忘记。</p>
        <select aria-label="选择记忆主题" value={subject} onChange={e=>openTopic(e.target.value)}>
            <option value="">全部记忆</option>
            {page?.topics?.map(t=><option key={t.id} value={t.id}>{t.title}{t.id===subject ? '（'+t.size+'）' : ''}</option>)}
            {subject && !page?.topics?.some(t=>t.id===subject) && <option value={subject}>{page?'主题已变更或失效':'正在读取…'}</option>}
        </select>
        {!!related.length && <footer>{page?.topics.filter(t=>related.includes(t.id)).map(t=>
            <button key={t.id} onClick={()=>openTopic(t.id)}>相关 · {t.title}</button>)}</footer>}
        </>}
        {title && <footer><button aria-pressed={reading} onClick={()=>setReading(!reading)}>
            {reading ? '返回列表' : '连续阅读本页'}
        </button></footer>}
        {reading && title && page ? <article className="memory-reading">
            <Suspense fallback="正在排版…">
                <Markdown skipHtml allowedElements={['h2','h3','strong','blockquote','p']}>{readingPage(title,page)}</Markdown>
            </Suspense>
        </article> : [...topics].map(([topic, facts]) => <section key={topic} className="settings-card">
            <h4>{subject?'当前认识':page?.topics?.find(t=>t.id===topic)?.title || facts[0]?.topic || '未归类'}</h4>
            {facts.map(f => <div className="settings-row" key={f.itemId}>
                <div className="settings-label">{f.statement}
                    {!!f.conflictsWith?.length && <small> · 另有不同说法，待核实</small>}
                    {f.collaboration && <small> · {basis[f.collaboration.basis]}</small>}
                    {!f.collaboration && f.entities?.length ? <small> · {basis[f.entities[0].basis]}</small> : null}
                    {!!f.entities?.length && <footer>{f.entities.map((e,i)=>
                        <button key={e.id+i} aria-pressed={e.id===entity} onClick={()=>openTopic('',e.id)}>
                            {e.name}{e.role && ' · '+e.role}
                        </button>)}</footer>}
                    {f.quote && <details><summary>查看依据</summary>
                        <small>{f.collaboration?.speaker && f.collaboration.speaker + ' · '}{f.quote}</small>
                        {f.collaboration?.additionalEvidence?.map((e, i) =>
                            <small key={i}>{e.speaker} · {e.quote}</small>)}
                    </details>}
                </div>
            </div>)}
        </section>)}
        {page && !topics.size && <p className="settings-empty">当前没有更多有效记忆</p>}
        <footer>
            <button onClick={after ? () => setCursors([]) : refresh}>刷新</button>
            {cursors.length > 0 && <button onClick={() => setCursors(cursors.slice(0,-1))}>上一页</button>}
            {next && <button onClick={() => setCursors([...cursors,next])}>下一页</button>}
        </footer>
        {(subject || entity) && page && <>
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
    return <details onToggle={e=>setOpen(e.currentTarget.open)}>
        <summary>整理进度与历史复查</summary>
        {stats && <p role="status">当前有效 {stats.total} 条，已归入主题 {stats.organized} 条，已分析对象 {stats.reviewed} 条。待处理 {stats.pending} 条，失败 {stats.failed} 条。</p>}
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
        <footer><button onClick={()=>{refresh();onChange();}}>刷新进度和资料</button></footer>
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

    return <details onToggle={event => setOpen(event.currentTarget.open)}>
        <summary>核对跨平台身份</summary>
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

    return <details onToggle={e => setOpen(e.currentTarget.open)}>
        <summary>主动探索与预算</summary>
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
    </details>;
}
