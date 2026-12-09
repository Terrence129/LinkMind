import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import type {Choice, History, Message, StreamEvent, Submission, Turn} from './api';

const reasons: Record<string, string> = {
    CANCELLED_QUEUED: '已取消排队',
    CANCELLED_BY_USER: '已停止生成',
    EMPTY_RESPONSE: '模型返回了空回复',
    STREAM_CLOSED: '连接提前关闭，已保留收到的内容',
    STREAM_TIMEOUT: '等待模型回复超时',
    OUTPUT_TRUNCATED: '达到模型输出上限',
    MODEL_CONNECTION_LOST: '模型连接中断',
    MODEL_UNAVAILABLE: '该模型配置已不可用',
    MODEL_AUTH: '模型服务拒绝了凭据',
    MODEL_RATE_LIMIT: '模型服务限流，请稍后再试',
    INVALID_STREAM: '模型返回了无法读取的响应',
    UNSUPPORTED_OUTPUT: '模型返回了当前不支持的内容',
};

function mergeEvent(history: History, turnId: string, event: StreamEvent): History {
    const turn = history.turns.find(item => item.id === turnId);
    if (!turn || event.sequence <= turn.cursor) return history;
    let messages = history.messages;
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
        case 'state':
        case 'terminal':
            transition = event.payload;
            break;
    }
    return {
        ...history,
        messages,
        turns: history.turns.map(item => item.id === turnId ? {...item, ...transition, cursor: event.sequence} : item),
    };
}

function useHistory(conversationId: string) {
    const [history, setHistory] = useState<History | null>(null);
    const [error, setError] = useState('');
    const [reconnecting, setReconnecting] = useState(false);
    const [revision, setRevision] = useState(0);

    function reload() {
        setRevision(value => value + 1);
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
                // The first outstanding turn owns the stream. When it ends, reload to discover its successor.
                const active = snapshot.turns.find(turn => turn.state === 'QUEUED' || turn.state === 'RUNNING');
                if (!active) return;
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

    return {history, error, reconnecting, reload};
}

function readPending(key: string): Submission | null {
    try {
        return JSON.parse(sessionStorage.getItem(key) ?? 'null');
    } catch {
        return null;
    }
}

function messageStatus(message: Message, turn?: Turn) {
    if (message.modelStep !== null) return `模型已接收 · 第 ${message.modelStep} 步`;
    if (turn?.state === 'QUEUED') return '已收到 · 排队中';
    if (turn?.state === 'CANCELLED' || turn?.state === 'FAILED') return '已收到 · 模型未确认接收';
    return '已收到 · 等待模型';
}

export function Chat({conversationId, owner, models, onActivity}: {
    conversationId: string; owner: string; models: Choice[]; onActivity: () => void;
}) {
    const storageKey = `linkmind.pending.${owner}.${conversationId}`;
    const {history, error, reconnecting, reload} = useHistory(conversationId);
    const [pending, setPending] = useState(() => readPending(storageKey));
    const [draft, setDraft] = useState(() => pending?.text ?? '');
    const [choiceIndex, setChoiceIndex] = useState<number | null>(null);
    const [sending, setSending] = useState(false);
    const [stopping, setStopping] = useState<string | null>(null);
    const [feedback, setFeedback] = useState('');
    const submitLock = useRef(false);
    const scroller = useRef<HTMLDivElement>(null);
    const followTail = useRef(true);
    const latestTurn = history?.turns.at(-1);
    const previousChoice = models.findIndex(model => latestTurn?.model === model.model && latestTurn?.provider === model.provider);
    const selected = choiceIndex ?? Math.max(0, previousChoice);
    const choice = models[selected];
    const messages = history?.messages.filter(message => message.text.length > 0)
        .sort((a, b) => a.sequence - b.sequence) ?? [];
    const active = history?.turns.filter(turn => turn.state === 'QUEUED' || turn.state === 'RUNNING') ?? [];
    const notices = history?.turns.filter(turn => turn.state === 'FAILED' || turn.state === 'CANCELLED') ?? [];

    useEffect(() => {
        if (pending && history?.messages.some(message => message.clientMessageId === pending.clientMessageId)) {
            sessionStorage.removeItem(storageKey);
            setPending(null);
            setDraft('');
            setFeedback('');
        }
    }, [history, pending, storageKey]);

    useLayoutEffect(() => {
        if (followTail.current && scroller.current) {
            scroller.current.scrollTop = scroller.current.scrollHeight;
        }
    }, [history]);

    async function handleSend(event: FormEvent) {
        event.preventDefault();
        if (submitLock.current || (!pending && (!draft.trim() || !choice))) return;
        const input = pending ?? {...choice, clientMessageId: crypto.randomUUID(), text: draft};
        submitLock.current = true;
        setPending(input);
        setSending(true);
        setFeedback('');
        try {
            sessionStorage.setItem(storageKey, JSON.stringify(input));
            await post(`/conversations/${conversationId}/turns`, input);
            sessionStorage.removeItem(storageKey);
            setDraft('');
            setPending(null);
            followTail.current = true;
            reload();
            onActivity();
        } catch (failure) {
            if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(storageKey);
                setPending(null);
                setFeedback(errorMessage(failure));
            } else {
                setFeedback('还没拿到发送回执，可以安全重试。');
                reload();
            }
        } finally {
            submitLock.current = false;
            setSending(false);
        }
    }

    async function stop(turn: Turn) {
        setStopping(turn.id);
        try {
            await post(`/turns/${turn.id}/cancel`);
            reload();
        } catch (failure) {
            setFeedback(errorMessage(failure));
        } finally {
            setStopping(null);
        }
    }

    return (
        <>
            <div className="thread-heading"><h1>{history?.conversation.title ?? '对话'}</h1></div>
            <div className="thread-scroll" ref={scroller} onScroll={event => {
                const element = event.currentTarget;
                followTail.current = element.scrollHeight - element.scrollTop - element.clientHeight < 64;
            }}>
                <section className="thread" aria-label="对话记录">
                    {error && <div className="notice" role="alert">{error} <button onClick={reload}>重新加载</button></div>}
                    {!history && !error && <p className="empty" role="status">正在打开对话…</p>}
                    {history && !messages.length && !active.length && !notices.length &&
                        <p className="empty">发条消息，开始对话。</p>}
                    {messages.map((message, index) => {
                        const turn = history?.turns.find(item => item.id === message.turnId);
                        const closesTurn = !messages.slice(index + 1).some(item => item.turnId === message.turnId);
                        return <div key={message.id}>
                            <article className={`message ${message.role}`} data-message-id={message.id}>
                                <div className="speaker">{message.role === 'user' ? '你' : 'LinkMind'}</div>
                                <div className="message-text">{message.text}</div>
                                {message.role === 'user' && <div className="message-status">{messageStatus(message, turn)}</div>}
                            </article>
                            {closesTurn && turn?.reason && turn.state !== 'COMPLETED' &&
                                <p className="turn-notice" role="status">{reasons[turn.reason] ?? '回复未完成'}</p>}
                        </div>;
                    })}
                    {reconnecting && <p className="muted" role="status">正在重新连接回复…</p>}
                    <div className="active-turns">
                        {active.map(turn => <div key={turn.id} className="active-turn" data-turn-id={turn.id}>
                            <span role="status">{turn.state === 'RUNNING' ? '正在生成' : '排队中'} · {turn.model}</span>
                            <button type="button" disabled={stopping !== null} onClick={() => void stop(turn)}>
                                {turn.state === 'QUEUED' ? '取消排队' : '停止生成'}
                            </button>
                        </div>)}
                    </div>
                </section>
            </div>
            <form className="composer" onSubmit={handleSend}>
                <label htmlFor="message" className="sr-only">消息</label>
                <textarea id="message" placeholder="输入消息…" value={draft} maxLength={20000} rows={3}
                    onChange={event => setDraft(event.target.value)} disabled={pending !== null}/>
                {feedback && <p className="form-error" role="alert">{feedback}</p>}
                {!models.length && <p className="muted">请在后端配置至少一个文本模型。</p>}
                <div className="composer-actions">
                    <label className="model-picker">模型
                        <select aria-label="模型" value={pending ? models.findIndex(model => model.model === pending.model
                            && model.provider === pending.provider) : selected}
                            disabled={!models.length || pending !== null}
                            onChange={event => setChoiceIndex(Number(event.target.value))}>
                            {!models.length && <option value={0}>未配置</option>}
                            {models.map((model, index) => <option key={index} value={index}>{model.provider} · {model.model}</option>)}
                        </select>
                    </label>
                    <button className="primary" type="submit" disabled={sending || (!pending && (!choice || !draft.trim()))}>
                        {sending ? '发送中…' : pending ? '重试发送' : '发送'}
                    </button>
                </div>
            </form>
        </>
    );
}
