import {useState} from 'react';
import {errorMessage, post} from './api';
import {usePolling} from './usePolling';

const basis = {note: '笔记', direct: '直接陈述', reported: '转述', observed: '观察', inferred: '推测'};
type Fact = {
    itemId: string; revision: number; statement: string;
    collaboration?: {basis: keyof typeof basis; speaker?: string;
        additionalEvidence?: {speaker: string; quote: string}[]};
};
type Overview = {
    background: Fact[];
    revisions: (Fact & {topicId?: string; topic?: string; quote?: string})[];
    nextAfterItemId?: string;
};

export function MemorySettings() {
    const [cursors, setCursors] = useState<string[]>([]);
    const after = cursors.at(-1);
    const {data: page, error, refresh} = usePolling<Overview>('/memory/overview' + (after ? '?after=' + encodeURIComponent(after) : ''));
    if (error) return <div role="alert">{error} <button onClick={refresh}>重试</button></div>;
    if (!page) return <p role="status">正在读取记忆…</p>;
    const next = page.nextAfterItemId;
    const topics = new Map<string, Overview['revisions']>();
    for (const fact of page.revisions) {
        const topic = fact.topicId || '未归类';
        topics.set(topic, [...(topics.get(topic) ?? []), fact]);
    }
    return <div className="memory-overview">
        <h3>基本认识</h3>
        <p>本人私聊默认带上这些背景，只在相关时使用。群聊和对外草稿另按授权取用。</p>
        <div className="settings-card">
            {page.background.map(f => <div key={f.itemId} className="settings-row">{f.statement}</div>)}
            {!page.background.length && <p className="settings-empty">暂时没有默认背景</p>}
        </div>
        <ExplorationSettings/>
        <IdentitySettings onChange={refresh}/>
        <h3>当前长期记忆</h3>
        <p>按本页主题显示。历史原话和未来才生效的安排可在私聊里另问。要纠正或忘记某件事，直接告诉私人助手。</p>
        {[...topics].map(([topic, facts]) => <section key={topic} className="settings-card">
            <h4>{facts[0]?.topic || '未归类'}</h4>
            {facts.map(f => <div className="settings-row" key={f.itemId}>
                <div className="settings-label">{f.statement}
                    {f.collaboration && <small> · {basis[f.collaboration.basis]}</small>}
                    {f.quote && <details><summary>查看依据</summary>
                        <small>{f.collaboration?.speaker && f.collaboration.speaker + ' · '}{f.quote}</small>
                        {f.collaboration?.additionalEvidence?.map((e, i) =>
                            <small key={i}>{e.speaker} · {e.quote}</small>)}
                    </details>}
                </div>
            </div>)}
        </section>)}
        {!topics.size && <p className="settings-empty">当前没有更多有效记忆</p>}
        <footer>
            <button onClick={after ? () => setCursors([]) : refresh}>刷新</button>
            {cursors.length > 0 && <button onClick={() => setCursors(cursors.slice(0,-1))}>上一页</button>}
            {next && <button onClick={() => setCursors([...cursors,next])}>下一页</button>}
        </footer>
    </div>;
}

type Actor = {id: string; application: string; name: string; matter: string; account: string; confirmedName?: string; basis?: string; linkedName?: string};

function IdentitySettings({onChange}: {onChange: () => void}) {
    const [open, setOpen] = useState(false);
    const [selected, select] = useState<Actor[]>([]);
    const [name, setName] = useState('');
    const [search, setSearch] = useState('');
    const [after, setAfter] = useState('');
    const [saving, setSaving] = useState(false);
    const [failure, setFailure] = useState('');
    const path = '/memory/identities';
    const {data, error, refresh} = usePolling<Actor[]>(path + '?query=' + encodeURIComponent(search)
        + (after ? '&after=' + after : ''), open);

    async function save(actor?: Actor) {
        setSaving(true);
        setFailure('');
        try {
            if (actor) await post(path + '/' + actor.id + '/unlink');
            else await post(path, {first: selected[0].id, second: selected[1].id, name: name.trim()});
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
        <p>只列出有可查发言或被明确提及的账号。确认两个账号属于同一人后，可以一起回忆相关经历。各会话的分享权限保持独立。</p>
        <form onSubmit={event => {
            event.preventDefault();
            setSearch(String(new FormData(event.currentTarget).get('query')).trim());
            setAfter('');
        }}>
            <input name="query" type="search" aria-label="查找账号" placeholder="姓名、账号或群名"/>
            <button>查找</button>
        </form>
        {open && !data && !error && <p role="status">正在读取账号…</p>}
        {data?.length === 0 && <p>没有符合条件的账号</p>}
        <div className="settings-card">
            {data?.slice(0, 50).map(actor => {
                const checked = selected.some(a => a.id === actor.id);
                return <div key={actor.id} className="settings-row">
                    <label className="settings-label">
                        <input type="checkbox" checked={checked} disabled={saving || (!checked && selected.length === 2)}
                            onChange={() => select(checked ? selected.filter(a => a.id !== actor.id) : [...selected, actor])}/>
                        {actor.name} {actor.confirmedName && ' · ' + actor.confirmedName}
                        <small>{actor.application} · {actor.matter} · {actor.account}</small>
                        {actor.linkedName && <small>{actor.basis === 'owner' ? '你介绍过' : '双方自述相互印证'} · 可一起回忆 {actor.linkedName}</small>}
                    </label>
                    {(actor.confirmedName || actor.linkedName) && <button disabled={saving} onClick={() => save(actor)}>解除关联</button>}
                </div>;
            })}
        </div>
        <footer>
            {after && <button onClick={() => setAfter('')}>回到首页</button>}
            {data && data.length > 50 && <button onClick={() => setAfter(data[49].id)}>更多账号</button>}
            {!!selected.length && <button onClick={() => select([])}>取消选择</button>}
        </footer>
        {selected.length > 0 && <p>已选 {selected.map(a => a.name + '（' + a.application + ' · ' + a.account + '）').join('、')}</p>}
        {selected.length === 2 && <div className="settings-row">
            <input type="text" aria-label="统一称呼" placeholder="平时怎么称呼他" maxLength={256} value={name}
                onChange={event => setName(event.target.value)}/>
            <button disabled={!name.trim() || saving} onClick={() => save()}>确认是同一个人</button>
        </div>}
        {(failure || error) && <p role="alert">{failure || error}</p>}
    </details>;
}

type Preference = {
    revision: number; mode: 'ASK' | 'INTERACTION' | 'IDLE'; independent?: boolean | null;
    dailyLimit: number; dailyUsd: number;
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
