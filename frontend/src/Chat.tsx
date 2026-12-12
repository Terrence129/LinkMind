import {reasons} from './turnReasons';
import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {FormEvent, KeyboardEvent, ReactNode} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {effortLabel, ReasoningDetails} from './Reasoning';
import {WorkItems} from './WorkItems';
import {usePolling} from './usePolling';
import {Notices} from './Notices';
import {ConnectorRequests, useConnectorReceipts} from './Connectors';
import {ModelControl} from './ModelControl';
import {MemoryIndicator} from './MemoryIndicator';
import {ActionMenu, Icon} from './WorkspaceControls';
import type {SettingsSection} from './SettingsDialog';
import type {AvailableModel, Choice, Delivery, History, Message, QueueItem, Quote, StreamEvent, Submission, ToolProgress, Turn, TurnView} from './api';

const toolNames: Record<string, string> = {
    connector_search: '查找应用工具', connector_describe: '查看工具说明', connector_request: '请求连接应用',
    connector_call: '提交应用操作', connector_watch: '申请持续关注',
    get_agent_profile: '读取助手资料', get_release_notes: '查看版本更新', get_engineering_notes: '查阅私人技术档案',
    resume_turn: '继续已中断的任务', find_conversations: '查找会话', read_channel: '查阅外部记录', propose_message: '提交消息请求',
    propose_channel_action: '提交应用操作', decide_reply: '处理来信',
    lookup_rooms: '会议室查询', reserve_room: '模拟预订', read_conversation_source: '读取原文', reply_with_source_passage: '直接回复原文',
    memory_import: '导入记忆', memory_import_stop: '停止导入', memory_import_status: '查看导入进度',
    memory_search: '查找记忆', memory_get: '查看记忆', memory_list: '列出记忆', memory_save: '保存记忆',
    memory_revise: '纠正记忆', memory_confirm: '确认记忆', memory_forget: '忘记记忆',
    memory_support: '补充记忆出处', memory_revoke_source: '停用记忆来源', memory_list_grants: '查看记忆授权',
    memory_grant: '授权使用记忆', memory_revoke: '撤回记忆授权', resolve_audience: '查找草稿受众', compose_draft: '起草',
};
const memoryReadTools = new Set(['memory_search', 'memory_get', 'memory_list']);

function toolStatus(tool: ToolProgress) {
    const operation = tool.tool === 'connector_call' || tool.tool.startsWith('connector_op_');
    const name = operation ? '应用操作' : toolNames[tool.tool] ?? '工具调用';
    if (tool.tool === 'read_channel' && tool.reason === 'MATERIAL_UNAVAILABLE') return '记录已撤回或读取权限已变化';
    switch (tool.state) {
        case 'DISPATCHED': return tool.tool === 'lookup_rooms' ? '正在查询会议室' : `${name}已派发，等待回执`;
        case 'SUCCEEDED':
            if (operation) {
                if (tool.reason === 'MATERIAL_UNAVAILABLE') return '应用权限已变化，回执不可用';
                switch (tool.receipt?.status) {
                    case 'REVIEW': case 'PENDING': return '应用操作等待你确认';
                    case 'FAILED': return '应用操作失败，请查看最近操作';
                    case 'CONFLICT': return '已有相同操作等待处理';
                    case 'UNKNOWN': return '应用操作结果待核对，请勿重复提交';
                    case 'RETURNED': return '应用已返回结果';
                    default: return '已收到操作回复，请核对执行状态';
                }
            }
            if (tool.reason === 'MATERIAL_UNAVAILABLE') return '本次查询的记忆已不可用';
            if (tool.receipt?.status === 'PENDING') return '已记为候选，等待核实';
            if (tool.receipt?.revision && ['memory_save','memory_revise','memory_confirm','memory_support'].includes(tool.tool)) {
                return `${name}已完成 · 第 ${tool.receipt.revision} 版`;
            }
            return `${name}已完成`;
        case 'UNKNOWN': return `${name}结果待核对`;
        case 'FAILED':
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
    const path = `/memory/imports/${id}`;
    useEffect(() => {
        const request = new AbortController();
        let timer: ReturnType<typeof setTimeout>;
        const refresh = async () => {
            try {
                const actual = await api<ImportReceipt>(path, {signal: request.signal});
                if (request.signal.aborted) return;
                setReceipt(previous => previous && previous.status !== 'PROCESSING' && actual.status === 'PROCESSING' ? previous : actual);
                setError('');
                if (actual.status === 'PROCESSING') timer = setTimeout(refresh, 1500);
            } catch (failure) {
                if (request.signal.aborted) return;
                setError(errorMessage(failure));
                if (!(failure instanceof ApiError && failure.status === 404)) timer = setTimeout(refresh, 3000);
            }
        };
        void refresh();
        const focus = () => { clearTimeout(timer); void refresh(); };
        window.addEventListener('focus',focus);
        return () => { request.abort(); clearTimeout(timer); window.removeEventListener('focus',focus); };
    }, [path, refreshKey, reload]);
    async function change(action: 'stop' | 'resume') {
        setChanging(action);
        try {
            setReceipt(await post<ImportReceipt>(path + '/' + action));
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

function mergeTools(previous: ToolProgress[], updates: ToolProgress[]) {
    const rows = new Map(previous.map(tool => [tool.operationId, tool]));
    for (const tool of updates) {
        const current = rows.get(tool.operationId);
        if (tool.state === 'DISPATCHED' && current && current.state !== 'DISPATCHED') continue;
        rows.set(tool.operationId, tool);
    }
    return [...rows.values()];
}

function mergeEvent(history: History, turnId: string, event: StreamEvent): History {
    const turn = history.turns.find(item => item.id === turnId);
    if (!turn || event.sequence <= turn.cursor) return history;
    let messages = history.messages;
    let tools = history.tools ?? [];
    let reasoning = history.reasoning ?? [];
    let transition = {};
    switch (event.kind) {
        case 'message':
            if (!messages.some(message => message.id === event.payload.id)) {
                messages = [...messages, event.payload];
            }
            break;
        case 'retry':
            transition = {retryAttempt: event.payload.attempt};
            break;
        case 'accepted': {
            transition = {retryAttempt: undefined};
            const {step, messageIds} = event.payload;
            messages = messages.map(message => messageIds.includes(message.id) ? {...message, modelStep: step} : message);
            break;
        }
        case 'delta': {
            const {messageId, sequence, text} = event.payload;
            const saved = messages.find(message => message.id === messageId);
            if (saved) {
                messages = messages.map(message => message.id === messageId ? {...message, text: message.text + text} : message);
            } else {
                messages = [...messages, {id: messageId, turnId, sequence, role: 'assistant', text,
                    modelStep: null, clientMessageId: null}];
            }
            break;
        }
        case 'tool':
            tools = mergeTools(tools, [event.payload]);
            break;
        case 'reasoning': {
            const part = event.payload;
            const match = reasoning.find(item => item.turnId === turnId && item.call === part.call && item.block === part.block);
            reasoning = match ? reasoning.map(item => item === match ? {...item, text: item.text + part.text, outcome: null} : item)
                : [...reasoning, part];
            break;
        }
        case 'reasoningEnd': {
            const {call, outcome} = event.payload;
            reasoning = reasoning.map(item => item.turnId === turnId && item.call === call ? {...item, outcome} : item);
            break;
        }
        case 'terminal': {
            const outcome = event.payload.reason ?? event.payload.state;
            reasoning = reasoning.map(item => item.turnId === turnId && !item.outcome ? {...item, outcome} : item);
            transition = event.payload;
            break;
        }
        case 'state':
            transition = event.payload;
            break;
    }
    return {
        ...history,
        messages,
        tools,
        reasoning,
        turns: history.turns.map(item => item.id === turnId ? {...item, ...transition, cursor: event.sequence} : item),
    };
}

function useHistory(owner: string, conversationId: string) {
    const [history, setHistory] = useState<History | null>(null);
    const [error, setError] = useState('');
    const [reconnecting, setReconnecting] = useState(false);
    const [revision, setRevision] = useState(0);
    const channel = useRef<BroadcastChannel | null>(null);
    const settlingTurns = [...new Set((history?.tools ?? []).filter(tool => tool.state === 'DISPATCHED'
        && history?.turns.some(turn => turn.id === tool.turnId && turn.state !== 'RUNNING' && turn.state !== 'QUEUED'))
        .map(tool => tool.turnId))].join(',');

    function reload() {
        setRevision(value => value + 1);
    }

    useEffect(() => {
        const broadcast = new BroadcastChannel(`linkmind.conversation.${owner}.${conversationId}`);
        broadcast.onmessage = reload;
        channel.current = broadcast;
        return () => {
            channel.current = null;
            broadcast.close();
        };
    }, [owner, conversationId]);

    function changed() {
        channel.current?.postMessage('changed');
        reload();
    }

    useEffect(() => {
        const controller = new AbortController();
        let source: EventSource | undefined;
        let retry: number | undefined;
        setError('');
        setReconnecting(false);

        async function open() {
            try {
                const snapshot = await api<History>(`/conversations/${conversationId}/messages`, {signal: controller.signal});
                if (controller.signal.aborted) return;
                setHistory(snapshot);
                const active = snapshot.turns.find(turn => turn.state === 'RUNNING');
                if (!active) {
                    // An earlier submission may have moved behind another queue item.
                    if (snapshot.turns.some(turn => turn.state === 'QUEUED')) retry = window.setTimeout(reload, 350);
                    return;
                }
                let received = active.cursor;
                source = new EventSource(`/api/turns/${active.id}/events?after=${active.cursor}`);
                source.onopen = () => setReconnecting(false);
                source.onerror = () => {
                    if (controller.signal.aborted) return;
                    setReconnecting(true);
                    if (source?.readyState === EventSource.CLOSED) {
                        retry = window.setTimeout(reload, 1000);
                    }
                };
                source.onmessage = ({data}) => {
                    if (controller.signal.aborted) return;
                    const event: StreamEvent = JSON.parse(data);
                    if (event.sequence <= received) return;
                    if (event.sequence !== received + 1) {
                        source?.close();
                        reload();
                        return;
                    }
                    received = event.sequence;
                    setHistory(previous => previous && mergeEvent(previous, active.id, event));
                    if (event.kind === 'terminal') {
                        source?.close();
                        reload();
                    }
                };
            } catch (failure) {
                if (!controller.signal.aborted) setError(errorMessage(failure));
            }
        }

        void open();
        return () => {
            controller.abort();
            source?.close();
            window.clearTimeout(retry);
        };
    }, [conversationId, revision]);

    useEffect(() => {
        if (!settlingTurns) return;
        const controller = new AbortController();
        let interval: number | undefined;
        async function readReceipts() {
            const results = await Promise.allSettled(settlingTurns.split(',').map(id =>
                api<{tools: ToolProgress[]}>(`/turns/${id}`, {signal: controller.signal})));
            if (controller.signal.aborted) return;
            const receipts = results.flatMap(result => result.status === 'fulfilled' ? result.value.tools : []);
            setHistory(previous => previous ? {
                ...previous, tools: mergeTools(previous.tools ?? [], receipts),
            } : previous);
            interval = window.setTimeout(readReceipts, 900);
        }
        void readReceipts();
        return () => {
            controller.abort();
            window.clearTimeout(interval);
        };
    }, [conversationId, settlingTurns]);

    function replaceTurn(view: TurnView) {
        setHistory(previous => previous && ({
            ...previous,
            messages: [...previous.messages.filter(message => message.turnId !== view.turn.id || message.role !== 'assistant'),
                ...view.replies],
            tools: mergeTools(previous.tools ?? [], view.tools),
            reasoning: [...(previous.reasoning ?? []).filter(part => part.turnId !== view.turn.id), ...(view.reasoning ?? [])],
            turns: previous.turns.map(turn => turn.id === view.turn.id ? view.turn : turn),
        }));
    }

    return {history, error, reconnecting, reload, replaceTurn, changed};
}

function readPending(key: string): Submission | null {
    try {
        return JSON.parse(sessionStorage.getItem(key) ?? 'null');
    } catch {
        return null;
    }
}

function messageStatus(message: Message, turn?: Turn) {
    if (message.modelStep === null && turn?.reason === 'MODEL_STEER_UNCERTAIN') return '送达待核对';
    if (message.modelStep !== null) return `已进入模型请求 · 第 ${message.modelStep} 步`;
    if (turn?.state === 'QUEUED') return '已收到 · 排队中';
    if (turn?.state === 'CANCELLED' || turn?.state === 'FAILED' || turn?.state === 'INTERRUPTED') return '已收到 · 模型未确认接收';
    return '已收到 · 等待模型';
}

export type ChatModelContext = {conversationId: string; choice?: AvailableModel; locked: boolean};

export function Chat({releaseIntro, releasePrompt, clearPrompt, conversationId, owner, models, onActivity, navigate, focusMessage, focusRevision, sidebarButton,
    openSettings, selectedModel, onSelectModel, onModelContext, organize, organizationVersion, openWorkActivity}: {
    releaseIntro: ReactNode; releasePrompt?: string; clearPrompt: () => void;
    conversationId: string; owner: string; models: AvailableModel[]; onActivity: () => void;
    openWorkActivity: (workId: string) => void;
    navigate: (conversation: string, message?: string | null) => void; focusMessage: string | null; focusRevision: number; sidebarButton: ReactNode;
    openSettings: (section: SettingsSection) => void;
    selectedModel?: Choice; onSelectModel: (choice: Choice) => void; onModelContext: (context: ChatModelContext) => void;
    organize: (action: 'archive' | 'unarchive' | 'delete') => void; organizationVersion: number;
}) {
    const storageKey = `linkmind.pending.${owner}.${conversationId}`;
    const {history, error, reconnecting, reload, replaceTurn, changed} = useHistory(owner, conversationId);
    const [pending, setPending] = useState(() => readPending(storageKey));
    const [draft, setDraft] = useState(() => pending?.text ?? '');
    const [selectedRange, setSelectedRange] = useState<{start: number; end: number}>();
    const [draftReader, setDraftReader] = useState('');
    const [quote, setQuote] = useState<{ref: Quote; preview: string} | null>(() =>
        pending?.quote ? {ref: pending.quote, preview: ''} : null);
    const [editing, setEditing] = useState<{message: Message; text: string} | null>(null);
    const [selecting, setSelecting] = useState<Message | null>(null);
    const [forking, setForking] = useState(false);
    const forkRequest = useRef<{signature: string; operationId: string} | null>(null);
    const selection = useRef<HTMLTextAreaElement>(null);
    const didFocus = useRef<number | null>(null);
    const [requiredToolResult, setRequiredToolResult] = useState<string | undefined>(pending?.requiredToolResult);
    const [sending, setSending] = useState(false);
    const stopKey = `linkmind.stop.${owner}.${conversationId}`;
    const [pendingStop, setPendingStop] = useState<{turnId: string; renderedThrough: number} | null>(() => {
        try { return JSON.parse(sessionStorage.getItem(stopKey) ?? 'null'); } catch { return null; }
    });
    const [frozen, setFrozen] = useState<Message[] | null>(null);
    const [queueEdit, setQueueEdit] = useState<{item: QueueItem; text: string} | null>(null);
    const [queueBusy, setQueueBusy] = useState(false);
    const queueLock = useRef(false);
    const [stopping, setStopping] = useState(false);
    const [resuming, setResuming] = useState<string | null>(null);
    const rendered = useRef<History | null>(null);
    const stopLock = useRef(false);
    const [feedback, setFeedback] = useState('');
    const submitLock = useRef(false);
    const scroller = useRef<HTMLDivElement>(null);
    const thread = useRef<HTMLElement>(null);
    const editor = useRef<HTMLTextAreaElement>(null);
    useEffect(() => {
        if (!releasePrompt || pending || draft.trim()) return;
        setDraft(releasePrompt);
        clearPrompt();
        editor.current?.focus();
    }, [releasePrompt, pending, draft]);
    const composer = useRef<HTMLFormElement>(null);
    const followTail = useRef(true);
    const [showLatest, setShowLatest] = useState(false);
    const receipts = useConnectorReceipts(conversationId, reload);
    const latestTurn = history?.turns.at(-1);
    const previousChoice = models.findIndex(model => latestTurn?.model === model.model && latestTurn?.provider === model.provider);
    const preferredChoice = models.findIndex(model => selectedModel?.model === model.model && selectedModel.provider === model.provider);
    const selected = preferredChoice >= 0 ? preferredChoice : Math.max(0, previousChoice);
    const choice = models[selected];
    const [effortChoice, setEffortChoice] = useState<Record<string, string>>({});
    const modelKey = choice ? choice.provider + '/' + choice.model : '';
    const preferredEffort = effortChoice[modelKey] ?? (previousChoice === selected ? latestTurn?.reasoningEffort ?? '' : '');
    const effort = choice?.reasoningEfforts?.includes(preferredEffort) ? preferredEffort : '';
    const sendingChoice = pending
        ? models.find(model => model.provider === pending.provider && model.model === pending.model) : choice;
    const savedMessages = history?.messages ?? [];
    const frozenTurn = pendingStop?.turnId ?? (pending?.delivery === 'INTERRUPT_AND_SEND' ? pending.targetTurnId : undefined);
    const visibleMessages = frozenTurn && frozen
        ? [...savedMessages.filter(message => message.turnId !== frozenTurn || message.role !== 'assistant'), ...frozen]
        : savedMessages;
    const queue = (history?.queue ?? []).filter(item => history?.turns.some(turn => turn.id === item.turnId && turn.state === 'QUEUED'));
    const queuedIds = new Set(queue.map(item => item.turnId));
    const messages = visibleMessages.filter(message => message.text.length > 0 && !queuedIds.has(message.turnId))
        .sort((a, b) => a.sequence - b.sequence);
    const active = history?.turns.filter(turn => turn.state === 'QUEUED' || turn.state === 'RUNNING') ?? [];
    const running = active.find(turn => turn.state === 'RUNNING');
    const reasoningParts = history?.reasoning ?? [];
    const reasoningAnchors = new Map<string, string>();
    const finalMessages = new Map<string, string>();
    const finalAssistant = new Map<string, string>();
    for (const message of messages) {
        if (!reasoningAnchors.has(message.turnId)) reasoningAnchors.set(message.turnId, message.id);
        finalMessages.set(message.turnId, message.id);
        if (message.role === 'assistant') finalAssistant.set(message.turnId, message.id);
    }
    const toolsByTurn = new Map<string, ToolProgress[]>();
    for (const tool of history?.tools ?? []) {
        const tools = toolsByTurn.get(tool.turnId);
        if (tools) tools.push(tool);
        else toolsByTurn.set(tool.turnId, [tool]);
    }
    const notices = history?.turns.filter(turn => turn.state === 'FAILED' || turn.state === 'CANCELLED' || turn.state === 'INTERRUPTED') ?? [];
    const steerChoice = models.find(model => model.provider === running?.provider && model.model === running.model);
    const canChooseDelivery = Boolean(draft.trim() && choice && !pending && !pendingStop && !sending);
    const stoppingToSend = pending?.delivery === 'INTERRUPT_AND_SEND';
    const sendLabel = stoppingToSend ? (sending ? '正在确认停止并发送…' : '重试打断后发送')
        : sending ? '发送中…' : pending ? '重试发送' : '发送';
    const stopMode = Boolean(running && !draft.trim() && !pending && !pendingStop);
    const canSend = !sending && !pendingStop && Boolean(pending || (choice && draft.trim()));
    const isChoiceLocked = pending !== null;
    const mainEntry = history?.conversation.entry === 'MAIN';
    const ordinaryChat = history?.conversation.entry === 'CHAT';

    useLayoutEffect(() => {
        onModelContext({conversationId, choice: sendingChoice ?? choice, locked: isChoiceLocked});
    }, [conversationId, choice, sendingChoice, isChoiceLocked, onModelContext]);

    useEffect(() => {
        if (organizationVersion) reload();
    }, [organizationVersion]);

    useEffect(() => {
        if (pending && history?.messages.some(message => message.clientMessageId === pending.clientMessageId)) {
            sessionStorage.removeItem(storageKey);
            setPending(null);
            if (pending.delivery === 'INTERRUPT_AND_SEND') setFrozen(null);
            setDraft('');
            setRequiredToolResult(undefined);
            setQuote(null);
            setFeedback('');
        }
    }, [history, pending, storageKey]);

    useLayoutEffect(() => {
        rendered.current = history;
        if (followTail.current && scroller.current) {
            scroller.current.scrollTop = scroller.current.scrollHeight;
        }
    }, [history]);

    useLayoutEffect(() => {
        if (!scroller.current || !thread.current) return;
        const update = () => {
            const element = scroller.current;
            if (!element) return;
            if (followTail.current) element.scrollTop = element.scrollHeight;
            setShowLatest(element.scrollHeight - element.scrollTop - element.clientHeight >= 64);
        };
        const observer = new ResizeObserver(update);
        observer.observe(scroller.current);
        observer.observe(thread.current);
        return () => observer.disconnect();
    }, []);

    useLayoutEffect(() => {
        if (!focusMessage || didFocus.current === focusRevision || !history) return;
        const target = scroller.current?.querySelector(`[data-message-id="${CSS.escape(focusMessage)}"]`);
        if (target instanceof HTMLElement) {
            didFocus.current = focusRevision;
            followTail.current = false;
            target.scrollIntoView({block: 'center'});
            target.focus({preventScroll: true});
        }
    }, [history, focusMessage, focusRevision]);

    function focusComposer() {
        editor.current?.focus({preventScroll: true});
    }

    function composerShortcut(event: KeyboardEvent<HTMLTextAreaElement>) {
        if (event.key !== 'Enter' || event.shiftKey || event.altKey) return;
        event.preventDefault();
        if (event.nativeEvent.isComposing || event.keyCode === 229 || event.repeat) return;
        if (event.ctrlKey || event.metaKey) void send(active.length ? 'QUEUE' : undefined);
        else composer.current?.requestSubmit();
    }

    async function branch(message: Message, text?: string) {
        if (!choice || !message.revision || forking) return;
        const input = {messageId: message.id, revision: message.revision,
            provider: choice.provider, model: choice.model, text};
        const signature = JSON.stringify(input);
        if (forkRequest.current?.signature !== signature) forkRequest.current = {signature, operationId: crypto.randomUUID()};
        setForking(true);
        setFeedback('');
        try {
            const result = await post<{conversationId: string}>(`/conversations/${conversationId}/fork`,
                {...input, operationId: forkRequest.current.operationId});
            onActivity();
            navigate(result.conversationId);
        } catch (failure) {
            setFeedback(errorMessage(failure));
        } finally {
            setForking(false);
        }
    }

    function chooseQuote() {
        const element = selection.current;
        if (!selecting?.revision || !element || element.selectionStart === element.selectionEnd) {
            setFeedback('请先在原文中选中一段文字');
            return;
        }
        const {selectionStart: start, selectionEnd: end} = element;
        setQuote({ref: {messageId: selecting.id, revision: selecting.revision, start, end},
            preview: selecting.text.slice(start, end)});
        setFeedback('');
        setSelecting(null);
    }

    function handleSend(event: FormEvent) {
        event.preventDefault();
        void send();
    }

    async function send(delivery?: Delivery) {
        const model = delivery === 'STEER' ? steerChoice : choice;
        if (submitLock.current || pendingStop || (!pending && (!draft.trim() || !model))) return;
        if ((delivery === 'STEER' || delivery === 'INTERRUPT_AND_SEND') && !running) return;
        const targetTurnId = delivery === 'STEER' || delivery === 'INTERRUPT_AND_SEND' ? running?.id : undefined;
        const snapshot = rendered.current;
        const renderedThrough = delivery === 'INTERRUPT_AND_SEND'
            ? snapshot?.turns.find(item => item.id === targetTurnId)?.cursor ?? 0 : undefined;
        const input = pending ?? {
            provider: model!.provider, model: model!.model, clientMessageId: crypto.randomUUID(), text: draft,
            draftSelection: selectedRange && draftReader.trim() ? {reader: draftReader.trim(), ...selectedRange} : undefined,
            requiredToolResult, quote: quote?.ref, delivery, targetTurnId, renderedThrough,
            reasoningEffort: delivery === 'STEER' ? undefined : effort || undefined,
        };
        if (!pending && delivery === 'INTERRUPT_AND_SEND') {
            setFrozen(snapshot?.messages.filter(message => message.turnId === targetTurnId && message.role === 'assistant') ?? []);
        }
        submitLock.current = true;
        setPending(input);
        setSending(true);
        setFeedback('');
        const replaces = input.delivery === 'INTERRUPT_AND_SEND';
        try {
            sessionStorage.setItem(storageKey, JSON.stringify(input));
            await post(`/conversations/${conversationId}/turns`, input);
            if (replaces) {
                const view = await api<TurnView>(`/turns/${input.targetTurnId}`)
                    .catch(() => undefined);
                if (view) replaceTurn(view);
                setFrozen(null);
            }
            sessionStorage.removeItem(storageKey);
            setDraft('');
            setDraftReader('');
            setSelectedRange(undefined);
            setPending(null);
            setRequiredToolResult(undefined);
            setQuote(null);
            followTail.current = true;
            changed();
            onActivity();
        } catch (failure) {
            if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(storageKey);
                setPending(null);
                if (replaces) setFrozen(null);
                setFeedback(errorMessage(failure));
                reload();
            } else {
                setFeedback('还没拿到发送回执，可以安全重试。');
                reload();
            }
        } finally {
            submitLock.current = false;
            setSending(false);
        }
    }

    async function updateQueue(item: QueueItem, action: 'EDIT' | 'REMOVE' | 'UP' | 'DOWN' | 'STEER', neighborId?: string) {
        if (queueLock.current) return;
        queueLock.current = true;
        setQueueBusy(true);
        setFeedback('');
        try {
            await post(`/conversations/${conversationId}/queue/${item.messageId}`,
                {action, version: item.version, neighborId, text: action === 'EDIT' ? queueEdit?.text : undefined,
                    targetTurnId: action === 'STEER' ? running?.id : undefined});
            if (queueEdit?.item.messageId === item.messageId) setQueueEdit(null);
            changed();
        } catch (failure) {
            setFeedback(errorMessage(failure));
            if (failure instanceof ApiError && failure.status === 409) setQueueEdit(null);
            changed();
        } finally {
            queueLock.current = false;
            setQueueBusy(false);
        }
    }

    async function confirmStop(input: {turnId: string; renderedThrough: number}) {
        if (stopLock.current) return;
        stopLock.current = true;
        setStopping(true);
        try {
            await post(`/turns/${input.turnId}/cancel`, {renderedThrough: input.renderedThrough});
            const view = await api<TurnView>(`/turns/${input.turnId}`);
            replaceTurn(view);
            sessionStorage.removeItem(stopKey);
            setPendingStop(null);
            setFrozen(null);
            setFeedback('');
            changed();
        } catch (failure) {
            if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(stopKey);
                setPendingStop(null);
                setFrozen(null);
                setFeedback(errorMessage(failure));
                reload();
            } else {
                setFeedback('停止尚未确认。连接恢复后会重试，也可现在重试。');
            }
        } finally {
            stopLock.current = false;
            setStopping(false);
        }
    }

    useEffect(() => {
        if (!pendingStop) return;
        const retry = () => {
            if (navigator.onLine) void confirmStop(pendingStop);
        };
        retry();
        const interval = window.setInterval(retry, 4000);
        window.addEventListener('online', retry);
        return () => {
            window.clearInterval(interval);
            window.removeEventListener('online', retry);
        };
    }, [pendingStop]);

    function stop(turn: Turn) {
        if (pendingStop || pending?.delivery === 'INTERRUPT_AND_SEND') return;
        const snapshot = rendered.current;
        const input = {turnId: turn.id, renderedThrough: snapshot?.turns.find(item => item.id === turn.id)?.cursor ?? 0};
        setFrozen(snapshot?.messages.filter(message => message.turnId === turn.id && message.role === 'assistant') ?? []);
        sessionStorage.setItem(stopKey, JSON.stringify(input));
        setPendingStop(input);
    }

    async function resume(turn: Turn) {
        if (resuming) return;
        const key = `linkmind.recovery.${owner}.${turn.id}`;
        const operationId = sessionStorage.getItem(key) ?? crypto.randomUUID();
        sessionStorage.setItem(key, operationId);
        setResuming(turn.id);
        setFeedback('');
        try {
            await post(`/turns/${turn.id}/resume`, {operationId});
            sessionStorage.removeItem(key);
            changed();
        } catch (failure) {
            setFeedback(errorMessage(failure));
        } finally {
            setResuming(null);
        }
    }

    return (
        <>
            <header className="thread-heading">
                {sidebarButton}
                <div className="thread-context">
                    {history && <span>{mainEntry ? '持续助手' : '普通聊天'}</span>}
                    <h1 id="chat-title" tabIndex={-1} title={history?.conversation.title}>
                        {history?.conversation.title ?? '对话'}{history?.archived && <small>已归档</small>}
                    </h1>
                </div>
                {(ordinaryChat || choice) && <ActionMenu label="当前对话操作" vertical actions={[
                    ...(ordinaryChat ? [
                        {label: history?.archived ? '取消归档' : '归档', icon: 'archive' as const,
                            run: () => organize(history?.archived ? 'unarchive' : 'archive')},
                        {label: '删除对话', icon: 'trash' as const, danger: true, run: () => organize('delete')},
                    ] : []),
                    ...(choice ? [{label: '执行设置', icon: 'gear' as const, run: () => openSettings('general')}] : []),
                ]}/>}
            </header>
            <div className={`thread-scroll${ordinaryChat && !messages.length && !active.length && !notices.length ? ' thread-welcome' : ''}`}
                ref={scroller} onScroll={event => {
                    const element = event.currentTarget;
                    followTail.current = element.scrollHeight - element.scrollTop - element.clientHeight < 64;
                    setShowLatest(!followTail.current);
            }}>
                <section className="thread" aria-label="对话记录" ref={thread}>
                    {history?.parent && <button type="button" className="branch-origin"
                        onClick={() => navigate(history.parent!.conversationId, history.parent!.messageId)}>查看原对话</button>}
                    {error && <div className="notice" role="alert">{error} <button onClick={reload}>重新加载</button></div>}
                    {!history && !error && <p className="empty" role="status">正在打开对话…</p>}
                    {history && !messages.length && !active.length && !notices.length &&
                        <p className="empty">发条消息，开始对话。</p>}
                    {messages.map(message => {
                        const turn = history?.turns.find(item => item.id === message.turnId);
                        const receipt = message.role === 'user' && message.clientMessageId && receipts.has(message.clientMessageId);
                        const closesTurn = finalMessages.get(message.turnId) === message.id;
                        const lastReply = finalAssistant.get(message.turnId);
                        const settled = turn && !['RUNNING', 'QUEUED'].includes(turn.state);
                        const tools = toolsByTurn.get(message.turnId) ?? [];
                        const statusTools = closesTurn ? tools.filter(tool => !(settled && lastReply && tool.state === 'SUCCEEDED'
                            && tool.reason !== 'MATERIAL_UNAVAILABLE' && (tool.memoryActivity?.kind === 'READ' || memoryReadTools.has(tool.tool)))) : [];
                        const thinking = reasoningAnchors.get(message.turnId) === message.id
                            ? reasoningParts.filter(part => part.turnId === message.turnId)
                                .sort((a, b) => a.call - b.call) : [];
                        return <div key={message.id} className={`message-block${settled ? '' : ' message-arriving'}`}>
                            {message.role === 'assistant' && <ReasoningDetails parts={thinking}/>}
                            {receipt ? <details className="cx-receipt" data-message-id={message.id} tabIndex={-1}>
                                <summary>应用连接回执</summary><div className="message-text">{message.text}</div>
                            </details> : <article className={`message ${message.role}`} data-message-id={message.id} tabIndex={-1}>
                                <div className="sr-only">{message.role === 'user' ? '你' : 'LinkMind'}</div>
                                {lastReply === message.id && <MemoryIndicator turnId={message.turnId} tools={tools}/>}
                                <div className="message-text">{message.text}</div>
                                {message.role === 'user' && <div className="message-status">{messageStatus(message, turn)}</div>}
                                {settled && ordinaryChat && message.revision && <div className="message-actions">
                                    {message.role === 'user' && <button type="button" className="icon-button" disabled={forking}
                                        aria-label="修改消息" title="修改消息"
                                        onClick={() => setEditing({message, text: message.text})}><Icon name="pencil"/></button>}
                                    {message.role === 'assistant' && turn.reason !== 'FORK_SEED' && <button type="button" className="icon-button" disabled={forking}
                                        aria-label="重新生成" title="重新生成" onClick={() => void branch(message)}><Icon name="rewind"/></button>}
                                    <button type="button" className="icon-button" disabled={pending !== null} aria-label="引用选区" title="引用选区"
                                        onClick={() => setSelecting(message)}><Icon name="quote"/></button>
                                </div>}
                                {editing?.message.id === message.id && <div className="message-editor">
                                    <label htmlFor="edit-message">修改内容</label>
                                    <textarea id="edit-message" value={editing.text} rows={4} maxLength={20000}
                                        onChange={event => setEditing({...editing, text: event.target.value})}/>
                                    <button disabled={forking || !editing.text.trim()} onClick={() => void branch(message, editing.text)}>
                                        从修改处继续
                                    </button>
                                    <button onClick={() => setEditing(null)}>取消修改</button>
                                </div>}
                                {selecting?.id === message.id && <div className="message-editor">
                                    <label htmlFor="quote-original">选择原文</label>
                                    <textarea id="quote-original" readOnly ref={selection} rows={5} value={message.text}/>
                                    <button onClick={chooseQuote}>引用所选文字</button>
                                    <button onClick={() => setSelecting(null)}>取消引用</button>
                                </div>}
                            </article>}
                            {message.role === 'user' && <ReasoningDetails parts={thinking}/>}
                            {statusTools.map(tool => <div key={tool.operationId} className="tool-status" data-operation-id={tool.operationId}>
                                    {tool.receipt?.importId && ['memory_import','memory_import_status','memory_import_stop','memory_save','memory_revise','memory_support'].includes(tool.tool)
                                        ? <ImportProgress key={tool.receipt.importId} id={tool.receipt.importId} refreshKey={messages.length}/>
                                        : <span role="status">{toolStatus(tool)}</span>}
                                    {tool.state === 'SUCCEEDED' && tool.tool === 'read_channel' &&
                                        tool.reason !== 'MATERIAL_UNAVAILABLE' && <ChannelSources id={tool.operationId}/>}
                                    {tool.state === 'SUCCEEDED' && !tool.memoryActivity && memoryReadTools.has(tool.tool) && <MemorySources tool={tool}/>}
                                    {tool.tool === 'compose_draft' && tool.state === 'SUCCEEDED' && tool.receipt?.draft &&
                                        <details open><summary>给{tool.receipt.reader}的草稿</summary>
                                            <p className="message-text">{tool.receipt.draft}</p></details>}
                                    {tool.state === 'SUCCEEDED' && ['lookup_rooms', 'reserve_room'].includes(tool.tool) && <button type="button" disabled={pending !== null}
                                        aria-pressed={requiredToolResult === tool.operationId}
                                        onClick={() => setRequiredToolResult(tool.operationId)}>带入这条回执</button>}
                                </div>)}
                            {closesTurn && turn?.reason && turn.state !== 'COMPLETED' && turn.state !== 'INTERRUPTED' &&
                                <p className="turn-notice" role="status">{reasons[turn.reason] ?? '回复未完成'}</p>}
                            {closesTurn && turn?.reason === 'OUTPUT_TRUNCATED' && <button type="button"
                                disabled={pending !== null || Boolean(draft.trim())} onClick={() => {
                                    setDraft(messages.filter(item => item.turnId === turn.id && item.role === 'user').at(-1)?.text ?? '');
                                    document.getElementById('message')?.focus();
                                }}>调整强度并重试</button>}
                            {closesTurn && turn?.reason === 'MATERIAL_UNAVAILABLE' && <button type="button"
                                disabled={pending !== null || Boolean(draft.trim())} onClick={() => {
                                    setDraft(messages.filter(item => item.turnId === turn.id && item.role === 'user').at(-1)?.text ?? '');
                                    setRequiredToolResult(undefined);
                                }}>移除回执并编辑</button>}
                        </div>;
                    })}
                    {notices.filter(turn => turn.state === 'INTERRUPTED').map(turn => <div key={turn.id} className="active-turn">
                        <span role="status">{history?.turns.some(item => item.resumedFrom === turn.id)
                            ? '已创建恢复轮次' : reasons[turn.reason ?? 'WORKER_INTERRUPTED']}</span>
                        {!history?.turns.some(item => item.resumedFrom === turn.id) &&
                            <button type="button" disabled={resuming !== null} onClick={() => void resume(turn)}>
                                {resuming === turn.id ? '正在恢复…' : '恢复本轮'}
                            </button>}
                    </div>)}
                    {notices.filter(turn => turn.state !== 'INTERRUPTED' && !messages.some(message => message.turnId === turn.id))
                        .map(turn => <p key={turn.id} className="turn-notice" role="status">{reasons[turn.reason ?? ''] ?? '回复未完成'}</p>)}
                    {pendingStop && <div className="active-turn" role="status">
                        <span>{stopping ? '正在确认停止…' : '停止尚未确认'}</span>
                        <button type="button" disabled={stopping} onClick={() => void confirmStop(pendingStop)}>重试停止</button>
                    </div>}
                    {reconnecting && <p className="muted" role="status">正在重新连接回复…</p>}
                    {mainEntry && !active.length && !draft && releaseIntro}
                    {mainEntry && <WorkItems conversationId={conversationId} models={models} openActivity={openWorkActivity}/>}
                    {mainEntry && <Notices main={conversationId}/>}
                    {(mainEntry || ordinaryChat) && <ConnectorRequests conversationId={conversationId} changed={changed}/>}
                </section>
            </div>
            <div className="chat-dock">
                {showLatest && <button className="return-latest" type="button" onClick={event => {
                    const element = scroller.current;
                    if (!element) return;
                    followTail.current = true;
                    element.scrollTop = element.scrollHeight;
                    setShowLatest(false);
                    if (event.detail === 0) {
                        const articles = element.querySelectorAll<HTMLElement>('article[data-message-id]');
                        (articles[articles.length - 1] ?? editor.current)?.focus({preventScroll: true});
                    }
                }}>回到最新<Icon name="arrowDown"/></button>}
                <div className="active-turns">
                    {active.filter(turn => !queuedIds.has(turn.id)).map(turn => <div key={turn.id} className="active-turn" data-turn-id={turn.id}>
                        <span role="status">{turn.state === 'QUEUED' ? '排队中'
                            : turn.retryAttempt ? '模型暂时不可用，正在第 ' + turn.retryAttempt + ' 次重试'
                            : history?.tools?.some(tool => tool.turnId === turn.id && tool.state === 'DISPATCHED') ? '正在执行工具'
                            : reasoningParts.some(part => part.turnId === turn.id && !part.outcome) ? '正在思考'
                            : messages.some(message => message.turnId === turn.id && message.role === 'assistant') ? '正在生成'
                            : '等待模型'} · {turn.model} · {effortLabel(turn.reasoningEffort)}</span>
                        {(turn.state === 'QUEUED' || !stopMode) && <button type="button" disabled={pendingStop !== null || pending?.delivery === 'INTERRUPT_AND_SEND'} onClick={() => stop(turn)}>
                            {turn.state === 'QUEUED' ? '取消排队' : '停止生成'}
                        </button>}
                    </div>)}
                </div>
                {queue.length > 0 && <section aria-label="待发送队列" className="pending-queue">
                    <h2>待发送队列</h2>
                    <ol>
                        {queue.map((item, index) => <li key={item.messageId} data-queue-message-id={item.messageId}>
                            {queueEdit?.item.messageId === item.messageId ? <>
                                <textarea aria-label="编辑排队消息" value={queueEdit.text} rows={2} maxLength={20000}
                                    onChange={event => setQueueEdit({...queueEdit, text: event.target.value})}/>
                                <div className="queue-actions">
                                    <button type="button" disabled={queueBusy || !queueEdit.text.trim()}
                                        onClick={() => void updateQueue(queueEdit.item, 'EDIT')}>保存</button>
                                    <button type="button" onClick={() => setQueueEdit(null)}>取消编辑</button>
                                </div>
                            </> : <>
                                <div className="message-text">{item.text}</div>
                                <div className="queue-actions">
                                    <span className="muted">{item.model} · {effortLabel(item.reasoningEffort)}</span>
                                    {running && <button type="button" disabled={queueBusy}
                                        title={`沿用当前轮的 ${running.model} · ${effortLabel(running.reasoningEffort)}`}
                                        onClick={() => void updateQueue(item, 'STEER')}>转为当轮改向</button>}
                                    <button type="button" disabled={queueBusy}
                                        onClick={() => setQueueEdit({item, text: item.text})}>编辑</button>
                                    <button type="button" disabled={queueBusy || index === 0}
                                        onClick={() => void updateQueue(item, 'UP', queue[index - 1]?.messageId)}>上移</button>
                                    <button type="button" disabled={queueBusy || index === queue.length - 1}
                                        onClick={() => void updateQueue(item, 'DOWN', queue[index + 1]?.messageId)}>下移</button>
                                    <button type="button" disabled={queueBusy}
                                        onClick={() => void updateQueue(item, 'REMOVE')}>撤回</button>
                                </div>
                            </>}
                        </li>)}
                    </ol>
                </section>}
                {feedback && <p className="composer-notice form-error" role="alert">{feedback}</p>}
                {releasePrompt && (pending || draft.trim()) && <p className="muted">
                    已保留原消息。清空后可填入版本问题。 <button onClick={clearPrompt}>取消填入</button></p>}
                <form className="composer" ref={composer} onSubmit={handleSend}>
                    <label htmlFor="message" className="sr-only">消息</label>
                    <textarea id="message" ref={editor} placeholder="输入消息…" value={draft} maxLength={20000} rows={1} enterKeyHint="send"
                        onKeyDown={composerShortcut}
                        onSelect={event => {
                            const {selectionStart: start, selectionEnd: end} = event.currentTarget;
                            if (end > start) setSelectedRange({start, end});
                        }}
                        onChange={event => {
                            setDraft(event.target.value);
                            setSelectedRange(undefined);
                            setDraftReader('');
                        }} disabled={pending !== null}/>
                    {selectedRange && !pending && <details className="draft-selection">
                        <summary>用选中文字生成对外草稿</summary>
                        <blockquote>{draft.slice(selectedRange.start, selectedRange.end)}</blockquote>
                        <label>此次草稿的受众<input value={draftReader} maxLength={160}
                            onChange={event => setDraftReader(event.target.value)}/></label>
                        <button type="button" onClick={() => {setSelectedRange(undefined); setDraftReader('');}}>移除选区</button>
                    </details>}
                    {quote && <div className="tool-status">
                        <span>已引用选区{quote.preview ? ` · ${quote.preview.slice(0, 120)}` : ''}</span>
                        <button type="button" disabled={pending !== null} onClick={() => setQuote(null)}>移除引用</button>
                    </div>}
                    {requiredToolResult && <div className="tool-status">
                        <span role="status">将带入已选回执</span>
                        <button type="button" disabled={pending !== null} onClick={() => setRequiredToolResult(undefined)}>移除回执</button>
                    </div>}
                    <div className="composer-actions">
                        <ModelControl models={models} choice={sendingChoice} disabled={isChoiceLocked}
                            select={onSelectModel} effort={pending?.reasoningEffort ?? effort} focusComposer={focusComposer}
                            changeEffort={value => setEffortChoice(previous => ({...previous, [modelKey]: value}))}/>
                        {stopMode && running ? <button type="button" className="send-round stop" title="停止生成" aria-label="停止生成"
                            onClick={event => {if (event.detail <= 1) stop(running);}}><Icon name="stop"/></button>
                            : <button className="send-round" type="submit" title={sendLabel} aria-label={sendLabel} disabled={!canSend}>
                                <Icon name="send"/>
                            </button>}
                    </div>
                    {active.length > 0 && !pending && <div role="group" aria-label="在途消息发送方式" className="delivery-actions">
                        {running && <button type="button" disabled={!canChooseDelivery || !steerChoice}
                            title={`沿用当前轮的 ${running.model} · ${effortLabel(running.reasoningEffort)}`} onClick={() => void send('STEER')}>当轮改向</button>}
                        <button type="button" disabled={!canChooseDelivery} onClick={() => void send('QUEUE')}>排队发送</button>
                        {running && <button type="button" disabled={!canChooseDelivery}
                            onClick={() => void send('INTERRUPT_AND_SEND')}>打断后发送</button>}
                    </div>}
                </form>
                <div className="composer-hint">
                    <span className="composer-keys">Enter 发送 · Shift+Enter 换行</span>
                    <span>{!models.length ? '请在后端配置至少一个文本模型。' : sendingChoice?.cloud
                        ? <span id="model-disclosure">本轮会将允许使用的对话内容发送给所选云模型。</span> : null}</span>
                </div>
            </div>
        </>
    );
}
