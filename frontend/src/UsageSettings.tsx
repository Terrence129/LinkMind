import {useState} from 'react';
import {usePolling} from './usePolling';
import './usage.css';

const entries = {MAIN: '私人助手', CHAT: '普通聊天', WORKER: '受托事项', EXTERNAL: '渠道会话'};
const purposes: Record<string, string> = {
    INITIAL: '首次请求', FOLLOW_UP: '继续对话', TOOL_CONTINUATION: '工具续接', SUMMARY: '压缩摘要', RETRY: '重试',
};
type Tokens = {input: number | null; output: number | null; cached: number | null; usd: string | null};
type Totals = Tokens & {calls: number; summaries: number; retries: number; unpriced: number; missingUsage: number};
type Group = Totals & {entry: keyof typeof entries; model: string; provider: string; work: string | null; title: string | null};
type Report = {total: Totals; groups: Group[]};
type Call = Tokens & {
    started: string; turn: string; sequence: number; purpose: string; retryOf: number | null; finished: boolean; effort: string | null;
    inputRate: string | null; outputRate: string | null; cacheRate: string | null; longInput: number | null;
};
type Page = {calls: Call[]; more: boolean};

function localDay(offset: number) {
    const day = new Date();
    day.setDate(day.getDate() + offset);
    return [day.getFullYear(), String(day.getMonth() + 1).padStart(2, '0'), String(day.getDate()).padStart(2, '0')].join('-');
}

function usd(amount: string | null) {
    if (amount == null) return '未知';
    return '$' + (amount.includes('.') ? amount.replace(/0+$/, '').replace(/\.$/, '') : amount);
}

function tokens(n: number | null) {
    return n == null ? '未知' : n.toLocaleString();
}

function TokenLine({value}: {value: Tokens}) {
    return <small>输入 {tokens(value.input)}（缓存命中 {tokens(value.cached)}） · 输出 {tokens(value.output)}</small>;
}

function Calls({query, group}: {query: string; group: Group}) {
    const [history, setHistory] = useState<Call[]>([]);
    const position = history.at(-1);
    const params = new URLSearchParams(query);
    params.set('entry', group.entry);
    params.set('provider', group.provider);
    params.set('model', group.model);
    if (group.work) params.set('work', group.work);
    if (position) {
        params.set('before', position.started);
        params.set('turn', position.turn);
        params.set('sequence', String(position.sequence));
    }
    const {data, error, refresh} = usePolling<Page>('/activity/usage/calls?' + params, true, 60_000);
    if (error) return <div className="settings-row"><span className="settings-error" role="alert">{error}</span>
        <button type="button" className="settings-button" onClick={refresh}>重试</button></div>;
    if (!data) return <p className="settings-empty" role="status">正在读取明细…</p>;
    const last = data.calls.at(-1);
    return <div>
        {!last && <p className="settings-empty">当前范围没有可用的明细。</p>}
        {data.calls.map(call => <div key={call.turn + call.sequence} className="settings-row">
            <div className="settings-label">
                <strong>{new Date(call.started).toLocaleString()} · {purposes[call.purpose] ?? call.purpose}
                    {call.retryOf != null && '（重试第 ' + call.retryOf + ' 次请求）'}{!call.finished && ' · 尚未结束'}</strong>
                <TokenLine value={call}/>
                <small>估算 {usd(call.usd)} · 每百万 token 基础单价（美元）<br/>
                    输入 {usd(call.inputRate)} · 输出 {usd(call.outputRate)} · 缓存 {call.cacheRate == null && call.inputRate != null ? '按输入计价' : usd(call.cacheRate)}
                    {call.longInput != null && call.input != null && call.input > call.longInput && ' · 已达长输入档'}</small>
                <small>轮次 {call.turn} · 请求 #{call.sequence}{call.effort && ' · 思考强度 ' + call.effort}</small>
            </div>
        </div>)}
        {(history.length > 0 || data.more) && <div className="settings-row">
            <button type="button" className="settings-button" disabled={!history.length}
                onClick={() => setHistory(history.slice(0, -1))}>上一页</button>
            <span className="settings-note">第 {history.length + 1} 页</span>
            <button type="button" className="settings-button" disabled={!data.more || !last}
                onClick={() => last && setHistory([...history, last])}>下一页</button>
        </div>}
    </div>;
}

function Breakdown({query, group}: {query: string; group: Group}) {
    const [open, setOpen] = useState(false);
    return <details className="settings-disclosure" onToggle={event => setOpen(event.currentTarget.open)}>
        <summary>
            <span className="settings-label">
                <strong>{entries[group.entry]}{group.title && ' · ' + group.title}</strong>
                <small>{group.provider} · {group.model} · {group.calls} 次</small>
                <TokenLine value={group}/>
                <small>已知估算 {usd(group.usd)} · {group.unpriced} 次费用未知</small>
            </span>
        </summary>
        {open && <Calls group={group} query={query}/>}
    </details>;
}

// FreeHand workbench.js usage() (a60d2bf). Custom dates keep the server’s 31-day limit.
const periods = {week: '7 天', month: '本月', custom: '自定义'};

export default function UsageSettings() {
    const [period, setPeriod] = useState('week');
    const [start, setStart] = useState(() => localDay(-6));
    const [end, setEnd] = useState(() => localDay(0));
    const [entry, setEntry] = useState('');
    const from = period === 'custom' ? start : localDay(period === 'week' ? -6 : 1 - new Date().getDate());
    const through = period === 'custom' ? end : localDay(0);
    const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
    const query = new URLSearchParams({from, through, zone, entry}).toString();
    const valid = !!from && !!through && from <= through && Date.parse(through) - Date.parse(from) < 31 * 86400000;
    const {data, error, refresh} = usePolling<Report>('/activity/usage?' + query, valid, 60_000);
    const total = valid && !error ? data?.total : undefined;
    return <section aria-label="模型用量与费用">
        <div className="settings-card usage-overview">
            <div className="settings-row usage-head">
                <div className="settings-label">
                    <span className="settings-note">已知估算（美元）</span>
                    <b>{total?.calls ? usd(total.usd) : '—'}</b>
                    {!!total?.calls && <small>{total.unpriced} 次费用未知</small>}
                </div>
                <div className="settings-segments" role="group" aria-label="时间范围">
                    {Object.entries(periods).map(([id, label]) => <button type="button" key={id} className="settings-segment"
                        aria-pressed={period === id} onClick={() => setPeriod(id)}>{label}</button>)}
                </div>
            </div>
            {period === 'custom' && <>
                <label className="settings-row">开始日期<input type="date" value={start} onChange={e => setStart(e.target.value)}/></label>
                <label className="settings-row">结束日期<input type="date" value={end} onChange={e => setEnd(e.target.value)}/></label>
            </>}
            <label className="settings-row">
                <span className="settings-label">来源<small>{zone} · 含起止日，最多 31 天</small></span>
                <select aria-label="来源" value={entry} onChange={e => setEntry(e.target.value)}>
                    <option value="">全部入口</option>
                    {Object.entries(entries).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select>
            </label>
            {!valid ? <p className="settings-empty" role="alert">请选择有效的日期范围。</p> :
                error ? <p className="settings-empty" role="alert">{error}</p> :
                !total ? <p className="settings-empty" role="status">正在读取用量…</p> :
                !total.calls ? <p className="settings-empty">这段时间没有可见的模型请求。</p> :
                <div className="usage-figures">
                    <div>请求次数<b>{tokens(total.calls)}</b></div>
                    <div>输入 token<b>{tokens(total.input)}</b></div>
                    <div>缓存命中<b>{tokens(total.cached)}</b></div>
                    <div>输出 token<b>{tokens(total.output)}</b></div>
                </div>}
        </div>
        <div className="settings-actions">
            {!!total?.calls && <span className="settings-note">含摘要 {total.summaries} 次、重试 {total.retries} 次。{total.missingUsage} 次输入或输出缺失。</span>}
            <button type="button" className="settings-button" disabled={!valid || (!data && !error)} onClick={refresh}>刷新</button>
        </div>
        {!!total?.calls && data && <div className="settings-block">
            <h3>按入口、事项和模型核对</h3>
            {data.groups.map(group => <Breakdown key={JSON.stringify([query, group.entry, group.work, group.model, group.provider])}
                query={query} group={group}/>)}
        </div>}
        <div className="settings-actions"><span className="settings-note">按当前账号可见会话的请求时间汇总已返回的用量，缓存命中包含在输入中。
            费用按请求当时的估算显示，实际支付以服务商账单为准。记忆整理、语音、搜索及其他外部服务的独立费用尚未计入。</span></div>
    </section>;
}
