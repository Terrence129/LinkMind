import {useEffect, useState} from 'react';
import {api, errorMessage, post, type Choice} from './api';

type Thread = {id: string; title: string; kind: 'direct' | 'group'; guidance: string; ownerLinked: boolean};
type Status = {status: string; enabled: boolean; directoryStatus: 'LOADING' | 'READY' | 'PARTIAL' | 'UNAVAILABLE' | 'UNCONFIGURED';
    threads: Thread[]};
type Activity = {id: string; turn: string; text: string; decision: string | null; decisionText: string | null;
    sendState: string | null; turnState: string; canAnswer: boolean};

const statuses: Record<string, string> = {
    OFF: '已关闭', CONNECTING: '正在连接', LISTENING: '正在接收新消息', DISCONNECTED: '连接中断，正在重连',
    CURSOR_EXPIRED: '续读位置已失效。重新开启后从新消息开始',
    MODEL_UNAVAILABLE: '自动回复所选模型不可用，关闭后可换模型重新开启',
    UNCONFIGURED: '未配置 Agent WeChat CLI 密钥',
};
const receipts: Record<string, string> = {
    QUEUED: '待发送', DISPATCHED: '已提交，等待回执', ACCEPTED: '微信已接受',
    FAILED: '微信发送失败', UNKNOWN: '发送结果未知', CANCELLED: '已取消',
};

function activityStatus(item: Activity) {
    if (item.sendState) return receipts[item.sendState];
    if (item.decision === 'ASK') return item.canAnswer ? '等待你的答复' : '请示已失效';
    if (item.decision === 'IGNORE') return '已略过';
    if (item.turnState === 'QUEUED' || item.turnState === 'RUNNING') return '正在处理';
    return '未生成发送动作';
}

export function Wechat({choice}: {choice: Choice | undefined}) {
    const [status, setStatus] = useState<Status>();
    const [error, setError] = useState('');
    const [working, setWorking] = useState(false);
    const [open, setOpen] = useState(false);
    const [selection, setSelection] = useState('');
    const thread = status?.threads.find(item => item.id === selection) ?? status?.threads[0];

    useEffect(() => {
        if (!open) return;
        const controller = new AbortController();
        const refresh = () => api<Status>('/wechat', {signal: controller.signal})
            .then(setStatus, failure => { if (!controller.signal.aborted) setError(errorMessage(failure)); });
        void refresh();
        const timer = setInterval(() => void refresh(), 4000);
        return () => { controller.abort(); clearInterval(timer); };
    }, [open]);

    async function toggle() {
        setWorking(true);
        setError('');
        try {
            setStatus(status?.enabled ? await post<Status>('/wechat/disable') : await post<Status>('/wechat/enable', choice));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setWorking(false);
        }
    }

    return <details className="wechat-panel" onToggle={event => setOpen(event.currentTarget.open)}>
        <summary>微信自动回复</summary>
        {open && <div className="wechat-controls">
            <div className="wechat-switch">
                <span role="status">{status ? statuses[status.status] : '正在读取微信状态…'}</span>
                {status && (status.enabled || status.status !== 'UNCONFIGURED') &&
                    <button type="button" disabled={working || (!status.enabled && !choice)} onClick={() => void toggle()}>
                        {working ? '正在保存…' : status.enabled ? '关闭自动回复' : '开启自动回复'}
                    </button>}
            </div>
            {error && <p role="alert">{error}</p>}
            {status && status.threads.length > 0 && <>
                <label>微信会话
                    <select value={thread?.id} onChange={event => setSelection(event.target.value)}>
                        {status.threads.map(item => <option key={item.id} value={item.id}>
                            {item.kind === 'group' ? '群聊' : '好友'} · {item.title}
                        </option>)}
                    </select>
                </label>
                {thread && <WechatThread key={thread.id} thread={thread} enabled={status.enabled}/>}
            </>}
            {status?.directoryStatus === 'LOADING' && <p role="status">正在同步微信会话…</p>}
            {status?.directoryStatus === 'PARTIAL' && <p role="status">微信目录同步不完整，保留已知会话。</p>}
            {status?.directoryStatus === 'UNAVAILABLE' && <p role="status">{thread
                ? '微信目录暂时无法同步，正在显示上次记录。'
                : '微信目录暂时无法同步，请确认 Agent WeChat 已登录。'}</p>}
            {status?.directoryStatus === 'READY' && !thread && <p>当前账号没有可用的好友私聊或群聊。</p>}
        </div>}
    </details>;
}

function WechatThread({thread, enabled}: {thread: Thread; enabled: boolean}) {
    const [activity, setActivity] = useState<Activity[]>([]);
    const [guidance, setGuidance] = useState(thread.guidance);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const path = '/wechat/threads/' + thread.id;
    useEffect(() => {
        const controller = new AbortController();
        const refresh = () => api<Activity[]>(path, {signal: controller.signal})
            .then(setActivity, failure => { if (!controller.signal.aborted) setError(errorMessage(failure)); });
        void refresh();
        const timer = setInterval(() => void refresh(), 3000);
        return () => { clearInterval(timer); controller.abort(); };
    }, [path]);

    async function save() {
        setSaving(true);
        setError('');
        try {
            await post(path + '/scope', {text: guidance});
            setGuidance(guidance.trim());
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setSaving(false);
        }
    }

    return <>
        {thread.kind === 'direct' && <WechatOwnerLink thread={thread} enabled={enabled}/>}
        {!thread.ownerLinked && <form onSubmit={event => { event.preventDefault(); void save(); }}>
            <label>回复范围与可公开的信息
                <textarea rows={2} maxLength={4000} value={guidance} onChange={event => setGuidance(event.target.value)}/>
            </label>
            <button type="submit" disabled={saving || guidance.trim() === thread.guidance}>
                {saving ? '正在保存…' : '保存回复范围'}
            </button>
        </form>}
        {error && <p role="alert">{error}</p>}
        {activity.length > 0 && <ol className="wechat-activity" aria-label="微信收发记录">
            {activity.map(item => <li key={item.id}>
                <p>{item.text}</p>
                <strong>{activityStatus(item)}</strong>
                {item.decisionText && <p>{item.decisionText}</p>}
                {item.canAnswer && <WechatQuestion key={item.turn} item={item}
                    onAnswered={() => setActivity(items => items.map(previous => previous.id === item.id
                        ? {...previous, canAnswer: false, decision: null, decisionText: null, turnState: 'QUEUED'}
                        : previous))}/>}
            </li>)}
        </ol>}
    </>;
}

function WechatOwnerLink({thread, enabled}: {thread: Thread; enabled: boolean}) {
    const [challenge, setChallenge] = useState<{code: string; expiresAt: string}>();
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');

    async function changeLink() {
        setSaving(true);
        setError('');
        const path = '/wechat/threads/' + thread.id;
        try {
            if (thread.ownerLinked) {
                await post(path + '/owner-unlink');
                setChallenge(undefined);
            } else {
                setChallenge(await post(path + '/owner-link'));
            }
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setSaving(false);
        }
    }

    return <div className="wechat-owner-link">
        {thread.ownerLinked && <p role="status">已连接你的私人助手。对话、记忆和委托事项与网页同步。</p>}
        {(enabled || thread.ownerLinked) && <button type="button" disabled={saving} onClick={() => void changeLink()}>
            {saving ? '正在处理…' : thread.ownerLinked ? '解除本人关联' : challenge ? '重新生成配对码' : '关联我的微信'}
        </button>}
        {challenge && !thread.ownerLinked && <label>
            5 分钟内，用你自己的微信号把配对码发给 Agent。关联后，这个私聊会接入你的私人助手，也会收到事项请示和结果。
            <input readOnly value={challenge.code} onFocus={event => event.currentTarget.select()}/>
        </label>}
        {error && <p role="alert">{error}</p>}
    </div>;
}

function WechatQuestion({item, onAnswered}: {item: Activity; onAnswered: () => void}) {
    const [answer, setAnswer] = useState('');
    const [sending, setSending] = useState(false);
    const [error, setError] = useState('');

    async function respond() {
        setSending(true);
        setError('');
        try {
            await post('/wechat/questions/' + item.id, {turn: item.turn, text: answer});
            onAnswered();
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setSending(false);
        }
    }

    return <form onSubmit={event => { event.preventDefault(); void respond(); }}>
        <label>答复助手，可用于本次微信回复
            <textarea rows={2} maxLength={2000} value={answer} onChange={event => setAnswer(event.target.value)}/>
        </label>
        <button type="submit" disabled={!answer.trim() || sending}>{sending ? '正在提交…' : '提交答复'}</button>
        {error && <p role="alert">{error}</p>}
    </form>;
}
