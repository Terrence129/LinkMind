import {useEffect, useRef, useState} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import type {ReasoningPart, ToolProgress} from './api';
import {ReasoningDetails, reasoningTitle, ReasoningText, visibleReasoning} from './Reasoning';
import {reasons} from './turnReasons';
import {usePolling} from './usePolling';

const toolNames: Record<string, string> = {
    stock_market: '查询同花顺股票数据', resolve_instrument: '核对本地证券身份', financial_data: '查询金融数据',
    read_financial_evidence: '核对财务原件', financial_analysis: '财务计算', portfolio_scenario: '组合模拟',
    read_research: '读取研究档案', save_research: '保存研究档案', research_method: '查阅研究方法',
    reply_format: '选择回复方式', get_delivery_preference: '核对投递偏好', observation: '设置观察条件',
    accept_work: '承接委托', accept_recurring_work: '安排任务', manage_schedule: '调整任务安排',
    schedule_work: '安排下次跟进', wait_for_work_input: '等待后续变化', report_work: '报告结果',
    report_work_update: '报告进展', hand_back_work_input: '交回原对话', read_work: '查看事项',
    manage_work: '调整事项', search_work: '查找事项', accept_history_work: '承接历史查询',
    complete_work_check: '记录观察结论',
    resolve_channel_question: '处理渠道请示', group_memory_search: '检索群记忆', use_personal_assistant: '调用私人助手',
    web_search: '网页搜索', web_fetch: '读取网页',
    connector_search: '查找应用工具', connector_describe: '查看工具说明', connector_request: '请求连接应用',
    connector_call: '提交应用操作', connector_watch: '申请持续关注',
    get_agent_profile: '读取助手资料', get_release_notes: '查看版本更新', get_engineering_notes: '查阅私人技术档案',
    resume_turn: '继续已中断的任务', find_conversations: '查找会话', read_channel: '查阅外部记录', propose_message: '提交消息请求',
    propose_channel_action: '提交应用操作', decide_reply: '处理来信',
    lookup_rooms: '会议室查询', reserve_room: '模拟预订', read_conversation_source: '读取原文', reply_with_source_passage: '直接回复原文',
    memory_import: '导入记忆', memory_import_stop: '停止导入', memory_import_status: '查看导入进度',
    set_reception: '调整接待范围', memory_search: '查找记忆', memory_get: '查看记忆', memory_list: '列出记忆', memory_save: '保存记忆',
    memory_revise: '纠正记忆', memory_confirm: '确认记忆', memory_forget: '忘记记忆',
    memory_support: '补充记忆出处', memory_revoke_source: '停用记忆来源', memory_list_grants: '查看记忆授权',
    memory_grant: '授权使用记忆', memory_revoke: '撤回记忆授权', resolve_audience: '查找草稿受众', compose_draft: '起草',
};
const memoryReadTools = new Set(['memory_search', 'memory_get', 'memory_list']);

export function toolStatus(tool: Pick<ToolProgress, 'tool' | 'state' | 'reason' | 'receipt'>) {
    const operation = tool.tool === 'connector_call' || tool.tool.startsWith('connector_op_');
    const name = operation ? '应用操作' : toolNames[tool.tool] ?? '工具调用';
    if (tool.state === 'SUCCEEDED' && tool.reason === 'MATERIAL_UNAVAILABLE') return name + ' · 详情目前不可查看';
    switch (tool.state) {
        case 'DISPATCHED': return tool.tool === 'lookup_rooms' ? '正在查询会议室' : `${name}已派发，等待回执`;
        case 'SUCCEEDED':
            if (tool.reason === 'STOCK_PARTIAL') return name + ' · ' + reasons[tool.reason];
            if (operation) {
                switch (tool.receipt?.status) {
                    case 'REVIEW': case 'PENDING': return '应用操作等待你确认';
                    case 'FAILED': return tool.receipt.detail ? '应用操作失败 · ' + tool.receipt.detail : '应用操作失败，请查看最近操作';
                    case 'CONFLICT': return '已有相同操作等待处理';
                    case 'UNKNOWN': return '应用操作结果待核对，请勿重复提交';
                    case 'RETURNED': return '应用已返回结果';
                    default: return '已收到操作回复，请核对执行状态';
                }
            }
            if (tool.receipt?.status === 'PENDING') return '已记为候选，等待核实';
            if (tool.receipt?.revision && ['memory_save','memory_revise','memory_confirm','memory_support'].includes(tool.tool)) {
                return `${name}已完成 · 第 ${tool.receipt.revision} 版`;
            }
            return `${name}已完成`;
        case 'UNKNOWN': return `${name}结果待核对`;
        case 'FAILED':
            if (tool.reason && reasons[tool.reason]) return name + ' · ' + reasons[tool.reason];
            if (tool.reason === 'CONFLICT') return `${name}失败 · 版本已变化`;
            if (tool.reason === 'NOT_AVAILABLE') return `${name}失败 · 所需材料不可用`;
            return `${name}失败`;
        case 'SKIPPED': {
            const explanation = tool.reason === 'NEW_INPUT' ? '收到新输入'
                : tool.reason === 'TOOL_ACCESS_CHANGED' ? '授权已变化'
                    : tool.reason === 'TOOL_ARGUMENTS' ? '参数无效'
                        : tool.reason === 'TOOL_ALREADY_DISPATCHED' ? '相同操作已有派发记录'
                            : tool.reason === 'TOOL_NOT_DECLARED' ? '该步骤无此能力' : reasons[tool.reason ?? ''];
            return `${name}未执行${explanation ? ` · ${explanation}` : ''}`;
        }
    }
}

type SavedSource = {id: string; senderId?: string; createdAt?: string; threadId?: string; displayName?: string;
    body?: string; mentionName?: string; fragment?: string; truncated?: boolean; unavailable?: boolean; article?: string;
    assets?: {id: string; filename: string; state: string; text?: string}[]};
type SourcePage = SavedSource & {items?: SavedSource[]; partial?: boolean; more?: boolean; nextOffset?: number};

function ChannelSources({id}: {id: string}) {
    const [open, setOpen] = useState(false);
    const snapshot = usePolling<SourcePage>('/channel/sources/' + id, open, 5000);
    return <div>
        <button type="button" aria-expanded={open} onClick={() => {
            if (!open) { snapshot.setData(undefined); snapshot.refresh(); }
            setOpen(!open);
        }}>{open ? '收起记录' : '查看查询出处'}</button>
        {open && (snapshot.error ? <p role="status">{snapshot.error}</p> : !snapshot.data ? <p>正在核对权限…</p> : <>
            {snapshot.data.partial && <p>此页可能有缺失。</p>}
            {snapshot.data.items?.length === 0 && <p>这一页没有符合条件的记录。</p>}
            {(snapshot.data.items ?? [snapshot.data]).map(row => <blockquote key={[row.threadId, row.id].join('/')}>
                <small>{[row.threadId, row.senderId, row.createdAt && new Date(row.createdAt).toLocaleString(), row.id].filter(Boolean).join(' · ')}</small>
                <p className="message-text">{row.unavailable ? '原文不可用' :
                    row.article || row.fragment || row.body || row.mentionName || row.displayName}{row.truncated && '…'}</p>
                {row.assets?.map(asset => <p className="message-text" key={asset.id}>{asset.filename} · {asset.state} {asset.text}</p>)}
            </blockquote>)}
            {(snapshot.data.more || snapshot.data.nextOffset !== undefined) && <small>这次读取只覆盖其中一部分。</small>}
        </>)}
    </div>;
}

function MemorySources({tool}: {tool: ToolProgress}) {
    const [sources, setSources] = useState<{sourceId: string; quote: string; revision: number | null; pending: boolean}[] | null>(null);
    const [error, setError] = useState('');
    const [loading, setLoading] = useState(false);
    async function toggle() {
        setError('');
        if (sources) { setSources(null); return; }
        setLoading(true);
        try { setSources(await api<NonNullable<typeof sources>>(`/turns/${tool.turnId}/memory-sources/${tool.operationId}`)); }
        catch (failure) { setError(failure instanceof ApiError && failure.status === 410 ? '这次查询的出处已失效' : errorMessage(failure)); }
        finally { setLoading(false); }
    }
    return <div><button type="button" disabled={loading} aria-expanded={sources !== null} onClick={() => void toggle()}>
        {loading ? '正在读取出处' : sources ? '收起出处' : '查看查询出处'}</button>
        {sources?.length === 0 && <p>本次查询没有可展示的原文。</p>}
        {sources?.map(source => <blockquote key={JSON.stringify(source)}>
            {source.revision && <small>{source.pending ? '待核实' : '记忆'} · 第 {source.revision} 版</small>}
            <p className="message-text">{source.quote}</p>
        </blockquote>)}
        {error && <p role="status">{error}</p>}</div>;
}

type ImportReceipt = {
    status: 'PROCESSING' | 'COMPLETED' | 'STOPPED' | 'FAILED';
    published: number; merged: number; updated: number; unsaved: number; unavailable: number;
    reviewedPages: number; reason?: string;
    reviewedRanges: number; remainingRanges: number; failedRanges: number; totalRanges: number;
    stage?: 'QUEUED' | 'EXTRACTING' | 'SAVING' | 'RETRYING';
    resumable: boolean;
    entries: {sourceId?: string; itemId?: string; revision?: number; outcome: string; statement?: string; reason?: string}[];
};

const importStates = {PROCESSING: '正在导入记忆', COMPLETED: '记忆导入已完成', STOPPED: '记忆导入已停止', FAILED: '记忆导入未完成'};
const importStages = {QUEUED: '等待处理', EXTRACTING: '正在从原文提炼', SAVING: '正在保存结果', RETRYING: '正在准备重试'};
const importOutcomes: Record<string,string> = {
    PUBLISHED: '已保存', UPDATED: '已更新', MERGED: '已合并', PENDING: '待核实', UNSAVED: '未保存', UNAVAILABLE: '已不可读'
};
const importReasons: Record<string,string> = {
    SOURCE_UNAVAILABLE: '原文已不可用', EVIDENCE_INSUFFICIENT: '原文依据不足',
    INVALID_EVIDENCE: '无法定位准确原文', INVALID_ADDITIONAL_EVIDENCE: '无法定位补充原文',
    NEEDS_CLARIFICATION: '有影响使用的信息需要核实', INVALID_REVISION: '关联记忆的版本已变化',
    CONFLICT: '关联记忆的版本已变化', NOT_AVAILABLE: '原文或记忆已不可用',
    SNAPSHOT_CHANGED: '材料有更新，正在重新核对',
    EXTRACTION_TURN_TIMEOUT: '提炼超时', EXTRACTION_STREAM_TIMEOUT: '等待提炼结果超时',
    VERIFICATION_TURN_TIMEOUT: '核对出处超时', VERIFICATION_STREAM_TIMEOUT: '等待复核结果超时'
};

function ImportProgress({id, refreshKey}: {id: string; refreshKey: number}) {
    const [receipt, setReceipt] = useState<ImportReceipt | null>(null);
    const [changing, setChanging] = useState<'stop' | 'resume' | null>(null);
    const [reload, setReload] = useState(0);
    const [error, setError] = useState('');
    const reading = useRef<AbortController | null>(null);
    const path = `/memory/imports/${id}`;
    useEffect(() => {
        let timer: ReturnType<typeof setTimeout>;
        const refresh = async () => {
            clearTimeout(timer);
            reading.current?.abort();
            const request = new AbortController();
            reading.current = request;
            try {
                const actual = await api<ImportReceipt>(path, {signal: request.signal});
                if (request.signal.aborted) return;
                setReceipt(actual);
                setError('');
                if (actual.status === 'PROCESSING') timer = setTimeout(refresh, 1500);
            } catch (failure) {
                if (request.signal.aborted) return;
                setError(errorMessage(failure));
                if (!(failure instanceof ApiError && failure.status === 404)) timer = setTimeout(refresh, 3000);
            }
        };
        void refresh();
        window.addEventListener('focus', refresh);
        return () => { reading.current?.abort(); clearTimeout(timer); window.removeEventListener('focus', refresh); };
    }, [path, refreshKey, reload]);
    async function change(action: 'stop' | 'resume') {
        setChanging(action);
        try {
            const result = await post<ImportReceipt>(path + '/' + action);
            reading.current?.abort();
            setReceipt(result);
            setReload(value => value + 1);
            setError('');
        } catch (failure) { setError(errorMessage(failure)); }
        finally { setChanging(null); }
    }
    return <div data-memory-import-id={id}>
        <span role="status">{receipt ? importStates[receipt.status] : '正在读取导入进度'}</span>
        {receipt && <>
            {receipt.stage && <p role="status">{importStages[receipt.stage]}</p>}
            {receipt.totalRanges > 0 && <p>已核对 {receipt.reviewedRanges} / {receipt.totalRanges} 个原文范围
                {receipt.failedRanges > 0 && ` · ${receipt.failedRanges} 个范围未完成`}</p>}
            <p role="status">已保存 {receipt.published} · 已更新 {receipt.updated ?? 0} · 已合并 {receipt.merged} · 未保存 {receipt.unsaved}
                {receipt.unavailable > 0 && ` · 已不可读 ${receipt.unavailable}`}</p>
            {receipt.reason && <p>{importReasons[receipt.reason] ?? '部分材料暂未处理完成'}
                {receipt.status === 'PROCESSING' && '，系统将继续处理。'}</p>}
            {receipt.entries.length > 0 && <details><summary>查看导入结果</summary><ul>
                {receipt.entries.map((entry, index) => <li key={`${entry.itemId ?? entry.sourceId ?? 'entry'}-${index}`}>
                    {importOutcomes[entry.outcome]}{entry.statement && ` · ${entry.statement}（第 ${entry.revision} 版）`}
                    {entry.reason && ` · ${importReasons[entry.reason] ?? '此条未能提交'}`}
                </li>)}
            </ul></details>}
            {receipt.status === 'PROCESSING' && <button type="button" disabled={changing !== null} onClick={() => void change('stop')}>
                {changing === 'stop' ? '正在停止' : '停止导入'}
            </button>}
            {receipt.resumable && <button type="button" disabled={changing !== null} onClick={() => void change('resume')}>
                {changing === 'resume' ? '正在恢复' : '继续处理剩余内容'}
            </button>}
        </>}
        {error && <p role="status">{error}</p>}
    </div>;
}

// A decision or a result the reader can act on must stay reachable without opening the log.
function needsAttention(tool: ToolProgress) {
    if (tool.state === 'UNKNOWN') return true;
    if (tool.reason === 'MATERIAL_UNAVAILABLE') return false;
    if (tool.receipt?.importId || (tool.tool === 'compose_draft' && tool.receipt?.draft)) return true;
    if (tool.tool === 'lookup_rooms' || tool.tool === 'reserve_room') return true;
    return ['REVIEW', 'PENDING', 'CONFLICT', 'UNKNOWN', 'FAILED'].includes(tool.receipt?.status ?? '');
}

function groupSteps(tools: ToolProgress[]) {
    const rows: {tool: ToolProgress; label: string; count: number}[] = [];
    for (const tool of tools) {
        const label = toolStatus(tool);
        const previous = rows.at(-1);
        // Group only consecutive, equivalent display rows. Never merge separate source controls.
        if (previous && previous.tool.tool === tool.tool && previous.tool.state === tool.state && previous.label === label &&
            tool.tool !== 'read_channel' && !memoryReadTools.has(tool.tool)) {
            previous.count++;
        } else {
            rows.push({tool, label, count: 1});
        }
    }
    return rows;
}

function ProcessLog({tools, thinking}: {tools: ToolProgress[]; thinking: ReasoningPart[]}) {
    const groups = visibleReasoning(thinking);
    if (!tools.length && !groups.length) return null;
    const rows = groupSteps(tools);
    const single = !tools.length && groups.length === 1 ? groups[0] : undefined;
    const current = tools.find(tool => tool.state === 'DISPATCHED');
    const failed = tools.filter(tool => tool.state === 'FAILED').length;
    const repeated = rows.length === 1 && rows[0].count > 1 && rows[0].tool.state === 'SUCCEEDED'
        && !rows[0].tool.reason && !rows[0].tool.receipt?.revision && rows[0].tool.tool !== 'connector_call'
        && toolNames[rows[0].tool.tool];
    let title = '处理过程';
    if (current) title = '正在' + (toolNames[current.tool] ?? '执行工具') + '…';
    else if (single) title = reasoningTitle(single);
    else if (groups.some(group => group.some(part => !part.outcome))) title = '正在思考';
    else if (failed) title += ' · ' + failed + ' 次失败';
    else if (repeated) title = repeated + ' · ' + tools.length + ' 次';

    if (repeated && !groups.length) {
        return <div className="turn-process" role="status">{title}</div>;
    }
    return <details className="turn-process" data-reasoning-call={single && single[0].turnId + ':' + single[0].call}>
        <summary><span role="status">{title}</span></summary>
        <div className="process-body" role="region" aria-label="处理详情" tabIndex={0}>
            {single ? <ReasoningText parts={single}/> : <ReasoningDetails groups={groups}/>}
            {rows.map(({tool, label, count}) =>
                <div className="process-step" key={tool.operationId} data-operation-id={tool.operationId} data-state={tool.state}>
                    <span>{label}{count > 1 && ' × ' + count}</span>
                    {tool.state === 'SUCCEEDED' && tool.reason !== 'MATERIAL_UNAVAILABLE' && <>
                        {tool.tool === 'read_channel' && <ChannelSources id={tool.operationId}/>}
                        {!tool.memoryActivity && memoryReadTools.has(tool.tool) && <MemorySources tool={tool}/>}
                    </>}
                </div>)}
        </div>
    </details>;
}

export function TurnProcess({tools, thinking, settledWithReply, refreshKey, disabled, selected, select}: {
    tools: ToolProgress[];
    thinking: ReasoningPart[];
    settledWithReply: boolean;
    refreshKey: number;
    disabled: boolean;
    selected?: string;
    select: (id: string) => void;
}) {
    const steps: ToolProgress[] = [];
    const actions: ToolProgress[] = [];
    for (const tool of tools) {
        if (needsAttention(tool)) actions.push(tool);
        else {
            const memoryRead = tool.memoryActivity?.kind === 'READ' || memoryReadTools.has(tool.tool);
            if (settledWithReply && memoryRead && tool.state === 'SUCCEEDED' && tool.reason !== 'MATERIAL_UNAVAILABLE') continue;
            steps.push(tool);
        }
    }
    return <>
        <ProcessLog tools={steps} thinking={thinking}/>
        {actions.map(tool => <div key={tool.operationId} className="tool-status" data-operation-id={tool.operationId}>
            {tool.receipt?.importId
                ? <ImportProgress key={tool.receipt.importId} id={tool.receipt.importId} refreshKey={refreshKey}/>
                : <span role="status">{toolStatus(tool)}</span>}
            {tool.tool === 'compose_draft' && tool.state === 'SUCCEEDED' && tool.receipt?.draft &&
                <details open><summary>给{tool.receipt.reader}的草稿</summary>
                    <p className="message-text">{tool.receipt.draft}</p></details>}
            {tool.state === 'SUCCEEDED' && ['lookup_rooms', 'reserve_room'].includes(tool.tool) &&
                <button type="button" disabled={disabled} aria-pressed={selected === tool.operationId}
                    onClick={() => select(tool.operationId)}>带入这条回执</button>}
        </div>)}
    </>;
}
