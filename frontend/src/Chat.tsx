import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {RuntimeSettings} from './RuntimeSettings';
import {EffortPicker, effortLabel, ReasoningDetails} from './Reasoning';
import {WorkItems} from './WorkItems';
import type {AvailableModel, Delivery, History, Message, QueueItem, Quote, StreamEvent, Submission, ToolProgress, Turn, TurnView} from './api';

const reasons: Record<string, string> = {
    CANCELLED_QUEUED: '已取消排队',
    CANCELLED_BY_USER: '已停止生成',
    EMPTY_RESPONSE: '模型返回了空回复',
    STREAM_CLOSED: '连接提前关闭，已保留收到的内容',
    STREAM_TIMEOUT: '等待模型回复超时',
    OUTPUT_TRUNCATED: '达到模型输出上限，可以降低思考强度后重试。',
    MODEL_CONNECTION_LOST: '模型连接中断',
    MODEL_STEER_UNCERTAIN: '连接中断，改向是否送达尚未确认。',
    MODEL_UNAVAILABLE: '该模型配置已不可用',
    MODEL_AUTH: '模型服务拒绝了凭据',
    MODEL_KEY_MISSING: '请在后端配置此模型的 API Key',
    MODEL_RATE_LIMIT: '模型服务限流，请稍后再试',
    INVALID_STREAM: '模型返回了无法读取的响应',
    UNSUPPORTED_OUTPUT: '模型返回了当前不支持的内容',
    MODEL_INCOMPLETE: '模型未完成回复',
    MODEL_RESPONSE_FAILED: '模型服务返回了失败状态',
    MODEL_HTTP_ERROR: '模型服务暂时无法处理请求',
    TOOL_CALL_CONFLICT: '模型重复使用了有冲突的工具调用标识',
    TURN_TIMEOUT: '本轮已达到执行时限',
    TURN_STEP_LIMIT: '本轮已达到执行步数上限',
    TURN_COST_LIMIT: '本轮已达到估算费用上限',
    TURN_USAGE_UNKNOWN: '模型未返回完整用量，已暂停以核对费用',
    WORKER_INTERRUPTED: '执行进程中断，已保留回复和回执',
    CONTEXT_FULL: '本轮材料超出模型窗口。可缩短输入，或选择窗口更大的模型。',
    CONTEXT_CHANGED: '生成期间材料授权发生变化。请核对后继续对话。',
    MATERIAL_UNAVAILABLE: '所选工具回执已不可用。可以移除回执后继续编辑这条消息。',
};

function toolStatus(tool: ToolProgress) {
    const name = tool.tool === 'lookup_rooms' ? '会议室查询'
        : tool.tool === 'reserve_room' ? '模拟预订'
            : tool.tool === 'read_conversation_source' ? '读取原文' : '工具调用';
    switch (tool.state) {
        case 'DISPATCHED': return tool.tool === 'lookup_rooms' ? '正在查询会议室' : `${name}已派发，等待回执`;
        case 'SUCCEEDED': return `${name}已完成`;
        case 'UNKNOWN': return `${name}结果待核对`;
        case 'FAILED': return `${name}失败`;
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
        case 'accepted': {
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

export function Chat({conversationId, owner, models, onActivity, navigate, focusMessage, goHome}: {
    conversationId: string; owner: string; models: AvailableModel[]; onActivity: () => void;
    navigate: (conversation: string, message?: string | null) => void; focusMessage: string | null; goHome: () => void;
}) {
    const storageKey = `linkmind.pending.${owner}.${conversationId}`;
    const {history, error, reconnecting, reload, replaceTurn, changed} = useHistory(owner, conversationId);
    const [pending, setPending] = useState(() => readPending(storageKey));
    const [draft, setDraft] = useState(() => pending?.text ?? '');
    const [quote, setQuote] = useState<{ref: Quote; preview: string} | null>(() =>
        pending?.quote ? {ref: pending.quote, preview: ''} : null);
    const [editing, setEditing] = useState<{message: Message; text: string} | null>(null);
    const [selecting, setSelecting] = useState<Message | null>(null);
    const [forking, setForking] = useState(false);
    const forkRequest = useRef<{signature: string; operationId: string} | null>(null);
    const selection = useRef<HTMLTextAreaElement>(null);
    const didFocus = useRef<string | null>(null);
    const [choiceIndex, setChoiceIndex] = useState<number | null>(null);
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
    const [settingsOpen, setSettingsOpen] = useState(false);
    const rendered = useRef<History | null>(null);
    const stopLock = useRef(false);
    const [feedback, setFeedback] = useState('');
    const submitLock = useRef(false);
    const scroller = useRef<HTMLDivElement>(null);
    const followTail = useRef(true);
    const latestTurn = history?.turns.at(-1);
    const previousChoice = models.findIndex(model => latestTurn?.model === model.model && latestTurn?.provider === model.provider);
    const selected = choiceIndex ?? Math.max(0, previousChoice);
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
    for (const message of messages) {
        if (!reasoningAnchors.has(message.turnId)) reasoningAnchors.set(message.turnId, message.id);
    }
    const notices = history?.turns.filter(turn => turn.state === 'FAILED' || turn.state === 'CANCELLED' || turn.state === 'INTERRUPTED') ?? [];
    const steerChoice = models.find(model => model.provider === running?.provider && model.model === running.model);
    const canChooseDelivery = Boolean(draft.trim() && choice && !pending && !pendingStop && !sending);
    const stoppingToSend = pending?.delivery === 'INTERRUPT_AND_SEND';
    const sendLabel = stoppingToSend ? (sending ? '正在确认停止并发送…' : '重试打断后发送')
        : sending ? '发送中…' : pending ? '重试发送' : '发送';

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
        if (!focusMessage || didFocus.current === focusMessage || !history) return;
        const target = scroller.current?.querySelector(`[data-message-id="${CSS.escape(focusMessage)}"]`);
        if (target instanceof HTMLElement) {
            didFocus.current = focusMessage;
            followTail.current = false;
            target.scrollIntoView({block: 'center'});
            target.focus({preventScroll: true});
        }
    }, [history, focusMessage]);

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

    async function organize(action: 'archive' | 'unarchive' | 'delete') {
        if (action === 'delete' && !window.confirm('删除这段普通聊天？它将从历史和搜索结果中移除。')) return;
        try {
            await post(`/conversations/${conversationId}/organize`, {action});
            onActivity();
            if (action === 'delete') goHome();
            else reload();
        } catch (failure) {
            setFeedback(errorMessage(failure));
        }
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
            <div className="thread-heading">
                <h1>{history?.conversation.title ?? '对话'}</h1>
                <div className="thread-actions">
                    {history?.conversation.entry === 'CHAT' && <>
                        <button type="button" onClick={() => void organize(history.archived ? 'unarchive' : 'archive')}>
                            {history.archived ? '取消归档' : '归档'}
                        </button>
                        <button type="button" onClick={() => void organize('delete')}>删除对话</button>
                    </>}
                    {choice && <button type="button" onClick={() => setSettingsOpen(true)}>执行设置</button>}
                </div>
            </div>
            {settingsOpen && choice && <RuntimeSettings choice={choice} onClose={() => setSettingsOpen(false)}/>}
            <div className="thread-scroll" ref={scroller} onScroll={event => {
                const element = event.currentTarget;
                followTail.current = element.scrollHeight - element.scrollTop - element.clientHeight < 64;
            }}>
                <section className="thread" aria-label="对话记录">
                    {history?.parent && <button type="button" className="branch-origin"
                        onClick={() => navigate(history.parent!.conversationId, history.parent!.messageId)}>查看原对话</button>}
                    {error && <div className="notice" role="alert">{error} <button onClick={reload}>重新加载</button></div>}
                    {!history && !error && <p className="empty" role="status">正在打开对话…</p>}
                    {history && !messages.length && !active.length && !notices.length &&
                        <p className="empty">发条消息，开始对话。</p>}
                    {messages.map((message, index) => {
                        const turn = history?.turns.find(item => item.id === message.turnId);
                        const closesTurn = !messages.slice(index + 1).some(item => item.turnId === message.turnId);
                        const settled = turn && !['RUNNING', 'QUEUED'].includes(turn.state);
                        const regular = history?.conversation.entry === 'CHAT';
                        const thinking = reasoningAnchors.get(message.turnId) === message.id
                            ? reasoningParts.filter(part => part.turnId === message.turnId)
                                .sort((a, b) => a.call - b.call) : [];
                        return <div key={message.id}>
                            {message.role === 'assistant' && <ReasoningDetails parts={thinking}/>}
                            <article className={`message ${message.role}`} data-message-id={message.id} tabIndex={-1}>
                                <div className="speaker">{message.role === 'user' ? '你' : 'LinkMind'}</div>
                                <div className="message-text">{message.text}</div>
                                {message.role === 'user' && <div className="message-status">{messageStatus(message, turn)}</div>}
                                {settled && regular && message.revision && <div className="message-actions">
                                    {message.role === 'user' && <button type="button" disabled={forking}
                                        onClick={() => setEditing({message, text: message.text})}>修改消息</button>}
                                    {message.role === 'assistant' && turn.reason !== 'FORK_SEED' && <button type="button" disabled={forking}
                                        onClick={() => void branch(message)}>重新生成</button>}
                                    <button type="button" disabled={pending !== null}
                                        onClick={() => setSelecting(message)}>引用选区</button>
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
                            </article>
                            {message.role === 'user' && <ReasoningDetails parts={thinking}/>}
                            {closesTurn && history?.tools?.filter(tool => tool.turnId === message.turnId)
                                .map(tool => <div key={tool.operationId} className="tool-status" data-operation-id={tool.operationId}>
                                    <span role="status">{toolStatus(tool)}</span>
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
                    {history?.conversation.entry === 'MAIN' && <WorkItems conversationId={conversationId} models={models}/>}
                    <div className="active-turns">
                        {active.filter(turn => !queuedIds.has(turn.id)).map(turn => <div key={turn.id} className="active-turn" data-turn-id={turn.id}>
                            <span role="status">{turn.state === 'QUEUED' ? '排队中'
                                : history?.tools?.some(tool => tool.turnId === turn.id && tool.state === 'DISPATCHED') ? '正在执行工具'
                                : reasoningParts.some(part => part.turnId === turn.id && !part.outcome) ? '正在思考'
                                : messages.some(message => message.turnId === turn.id && message.role === 'assistant') ? '正在生成'
                                : '等待模型'} · {turn.model} · {effortLabel(turn.reasoningEffort)}</span>
                            <button type="button" disabled={pendingStop !== null || pending?.delivery === 'INTERRUPT_AND_SEND'} onClick={() => stop(turn)}>
                                {turn.state === 'QUEUED' ? '取消排队' : '停止生成'}
                            </button>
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
                </section>
            </div>
            <form className="composer" onSubmit={handleSend}>
                <label htmlFor="message" className="sr-only">消息</label>
                <textarea id="message" placeholder="输入消息…" value={draft} maxLength={20000} rows={3}
                    onChange={event => setDraft(event.target.value)} disabled={pending !== null}/>
                {feedback && <p className="form-error" role="alert">{feedback}</p>}
                {quote && <div className="tool-status">
                    <span>已引用选区{quote.preview ? ` · ${quote.preview.slice(0, 120)}` : ''}</span>
                    <button type="button" disabled={pending !== null} onClick={() => setQuote(null)}>移除引用</button>
                </div>}
                {!models.length && <p className="muted">请在后端配置至少一个文本模型。</p>}
                {sendingChoice?.cloud &&
                    <p className="muted" id="model-disclosure">本轮会将允许使用的对话内容发送给所选云模型。</p>}
                {requiredToolResult && <div className="tool-status">
                    <span role="status">将带入已选回执</span>
                    <button type="button" disabled={pending !== null} onClick={() => setRequiredToolResult(undefined)}>移除回执</button>
                </div>}
                <div className="composer-actions">
                    <label className="model-picker">模型
                        <select aria-label="模型" aria-describedby={sendingChoice?.cloud ? 'model-disclosure' : undefined}
                            value={pending ? models.findIndex(model => model.model === pending.model
                            && model.provider === pending.provider) : selected}
                            disabled={!models.length || pending !== null}
                            onChange={event => setChoiceIndex(Number(event.target.value))}>
                            {!models.length && <option value={0}>未配置</option>}
                            {models.map((model, index) => <option key={index} value={index}>{model.provider} · {model.model}</option>)}
                        </select>
                    </label>
                    <EffortPicker options={choice?.reasoningEfforts ?? []} value={pending ? pending.reasoningEffort : effort}
                        disabled={pending !== null} change={value => setEffortChoice(previous => ({...previous, [modelKey]: value}))}/>
                    <button className="primary" type="submit" disabled={sending || pendingStop !== null || (!pending && (!choice || !draft.trim()))}>
                        {sendLabel}
                    </button>
                </div>
                {active.length > 0 && !pending && <div role="group" aria-label="在途消息发送方式" className="delivery-actions">
                    {running && <button type="button" disabled={!canChooseDelivery || !steerChoice}
                        title={`沿用当前轮的 ${running.model} · ${effortLabel(running.reasoningEffort)}`} onClick={() => void send('STEER')}>当轮改向</button>}
                    <button type="button" disabled={!canChooseDelivery} onClick={() => void send('QUEUE')}>排队发送</button>
                    {running && <button type="button" disabled={!canChooseDelivery}
                        onClick={() => void send('INTERRUPT_AND_SEND')}>打断后发送</button>}
                </div>}
            </form>
        </>
    );
}
