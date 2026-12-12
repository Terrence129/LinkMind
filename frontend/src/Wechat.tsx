import {useEffect, useRef, useState} from 'react';
import {errorMessage, post, type Choice} from './api';
import {usePolling} from './usePolling';

export type WechatThread = {id: string; title: string; kind: 'direct' | 'group'; guidance: string; ownerLinked: boolean};
export type WechatStatus = {status: string; enabled: boolean; directoryStatus: 'LOADING' | 'READY' | 'PARTIAL' | 'UNAVAILABLE' | 'UNCONFIGURED';
    threads: WechatThread[]};
export type WechatRecord = {id: string; turn: string; text: string; decision: string | null; decisionText: string | null;
    sendState: string | null; turnState: string; canAnswer: boolean; receivedAt: string; application: 'wechat';
    threadId: string; threadTitle: string; threadKind: WechatThread['kind']; workId: string | null; workTitle: string | null};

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

export function wechatRecordStatus(item: WechatRecord) {
    if (item.decision === 'ASK') return item.canAnswer ? '等待你的答复' : '请示已失效';
    if (item.sendState) return receipts[item.sendState] ?? '等待核对';
    if (item.decision === 'OBSERVE') return '仅记录来件';
    if (item.decision === 'IGNORE') return '已略过';
    if (item.turnState === 'QUEUED' || item.turnState === 'RUNNING') return '正在处理';
    if (item.turnState === 'CANCELLED') return '已取消';
    if (item.turnState === 'FAILED' || item.turnState === 'INTERRUPTED') return '处理未完成';
    return '未生成发送动作';
}

function ThreadSelect({status, thread, onSelect}: {status: WechatStatus; thread: WechatThread; onSelect: (id: string) => void}) {
    return <select aria-label="微信会话" value={thread.id} onChange={event => onSelect(event.target.value)}>
        {status.threads.map(item => <option key={item.id} value={item.id}>
            {item.kind === 'group' ? '群聊' : '好友'} · {item.title}
        </option>)}
    </select>;
}

export function DirectoryStatus({status, thread}: {status: WechatStatus; thread?: WechatThread}) {
    if (status.directoryStatus === 'LOADING') return <p role="status">正在同步微信会话…</p>;
    if (status.directoryStatus === 'PARTIAL') return <p role="status">微信目录同步不完整，保留已知会话。</p>;
    if (status.directoryStatus === 'UNAVAILABLE') return <p role="status">{thread
        ? '微信目录暂时无法同步，正在显示上次记录。'
        : '微信目录暂时无法同步，请确认 Agent WeChat 已登录。'}</p>;
    if (status.directoryStatus === 'READY' && !thread) return <p>当前账号没有可用的好友私聊或群聊。</p>;
    return null;
}

export function WechatSettings({active, choice}: {active: boolean; choice?: Choice}) {
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const [selection, setSelection] = useState('');
    const mutation = useRef(false);
    const {data: status, setData, error: loadError, refresh} = usePolling<WechatStatus>('/wechat', active && !working, 4000);
    const thread = status?.threads.find(item => item.id === selection) ?? status?.threads[0];

    async function toggle() {
        if (!status || mutation.current || (!status.enabled && !choice)) return;
        mutation.current = true;
        setWorking(true);
        setError('');
        try {
            setData(status.enabled ? await post<WechatStatus>('/wechat/disable') : await post<WechatStatus>('/wechat/enable', choice));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            mutation.current = false;
            setWorking(false);
        }
    }

    return <>
        <h3>微信</h3>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label">
                    <strong>接收消息与回复</strong>
                    <small>开启后可关注好友私聊和点名 Agent 的群消息。</small>
                    <small role="status">{working ? '正在保存…' : status ? statuses[status.status] : loadError ? '暂时无法读取状态' : '正在读取微信状态…'}</small>
                    {status?.status !== 'UNCONFIGURED' && status && !status.enabled && !choice &&
                        <small>选择可用模型后即可开启自动回复。</small>}
                </div>
                {status && (status.enabled || status.status !== 'UNCONFIGURED') &&
                    <button type="button" className="settings-switch" role="switch" aria-label="微信收发"
                        aria-checked={status.enabled} disabled={working || (!status.enabled && !choice)} onClick={() => void toggle()}/>}
            </div>
        </div>
        {loadError && <div className="settings-actions">
            <p className="settings-error" role="alert">{loadError}</p>
            <button type="button" className="settings-button" onClick={refresh}>重新加载</button>
        </div>}
        {error && <p className="settings-error" role="alert">{error}</p>}
        {status && <section className="settings-block" aria-labelledby="wechat-directory-heading">
            <h3 id="wechat-directory-heading">会话配置</h3>
            {thread && <>
                <div className="settings-card">
                    <div className="settings-row">
                        <span className="settings-label"><strong>微信会话</strong></span>
                        <ThreadSelect status={status} thread={thread} onSelect={setSelection}/>
                    </div>
                </div>
                <WechatThreadSettings key={thread.id} thread={thread} enabled={status.enabled} onChanged={refresh}/>
            </>}
            <DirectoryStatus status={status} thread={thread}/>
        </section>}
    </>;
}

function WechatThreadSettings({thread, enabled, onChanged}: {thread: WechatThread; enabled: boolean; onChanged: () => void}) {
    const [draft, setDraft] = useState<string>();
    const [saving, setSaving] = useState(false);
    const [message, setMessage] = useState('');
    const [error, setError] = useState('');
    const mutation = useRef(false);
    const guidance = draft ?? thread.guidance;

    useEffect(() => {
        if (message && draft === thread.guidance) setDraft(undefined);
    }, [draft, message, thread.guidance]);

    async function save() {
        if (mutation.current || guidance.trim() === thread.guidance) return;
        mutation.current = true;
        setSaving(true);
        setError('');
        setMessage('');
        try {
            await post(`/wechat/threads/${encodeURIComponent(thread.id)}/scope`, {text: guidance});
            setDraft(guidance.trim());
            setMessage('已保存回复范围。');
            onChanged();
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            mutation.current = false;
            setSaving(false);
        }
    }

    return <>
        {thread.kind === 'direct' && <WechatOwnerLink thread={thread} enabled={enabled} onChanged={onChanged}/>}
        {!thread.ownerLinked && <details className="settings-disclosure">
            <summary>回复范围与可公开的信息</summary>
            <form onSubmit={event => { event.preventDefault(); void save(); }}>
                <label className="settings-row">
                    <span className="settings-label"><strong>回复范围与可公开的信息</strong></span>
                    <textarea rows={2} maxLength={4000} value={guidance} disabled={saving} onChange={event => {
                        setDraft(event.target.value);
                        setMessage('');
                        setError('');
                    }}/>
                </label>
                <div className="settings-actions">
                    {message && <span className="settings-note" role="status">{message}</span>}
                    <button type="submit" className="settings-button ink" disabled={saving || guidance.trim() === thread.guidance}>
                        {saving ? '正在保存…' : '保存回复范围'}
                    </button>
                </div>
                {error && <p className="settings-error" role="alert">{error}</p>}
            </form>
        </details>}
    </>;
}

function WechatOwnerLink({thread, enabled, onChanged}: {thread: WechatThread; enabled: boolean; onChanged: () => void}) {
    const [challenge, setChallenge] = useState<{code: string; expiresAt: string}>();
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const mutation = useRef(false);

    async function changeLink() {
        if (mutation.current) return;
        mutation.current = true;
        setSaving(true);
        setError('');
        const path = '/wechat/threads/' + encodeURIComponent(thread.id);
        try {
            if (thread.ownerLinked) {
                await post(path + '/owner-unlink');
                setChallenge(undefined);
                onChanged();
            } else {
                setChallenge(await post(path + '/owner-link'));
            }
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            mutation.current = false;
            setSaving(false);
        }
    }

    return <details className="settings-disclosure">
        <summary>本人配对{thread.ownerLinked && <span className="settings-note">已关联</span>}</summary>
        <div className="settings-row">
            <div className="settings-label">
                <strong>关联我的微信</strong>
                <small>{thread.ownerLinked ? '已连接你的私人助手。对话、记忆和委托事项与网页同步。'
                    : '关联后，这个私聊会接入你的私人助手，也会收到事项请示和结果。'}</small>
            </div>
            {(enabled || thread.ownerLinked) && <button type="button" className={`settings-button${thread.ownerLinked ? ' danger' : ''}`}
                disabled={saving} onClick={() => void changeLink()}>
                {saving ? '正在处理…' : thread.ownerLinked ? '解除本人关联' : challenge ? '重新生成配对码' : '生成配对码'}
            </button>}
            {!enabled && !thread.ownerLinked && <small>开启自动回复即可配对。</small>}
        </div>
        {challenge && !thread.ownerLinked && <label className="settings-row">
            <span className="settings-label"><strong>配对码</strong>
                <small>5 分钟内，用你自己的微信号把配对码发给 Agent。</small>
            </span>
            <input type="text" readOnly value={challenge.code} onFocus={event => event.currentTarget.select()}/>
        </label>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </details>;
}

export function WechatQuestion({item, onAnswered}: {item: WechatRecord; onAnswered: () => void}) {
    const [answer, setAnswer] = useState('');
    const [sending, setSending] = useState(false);
    const [error, setError] = useState('');
    const mutation = useRef(false);

    async function respond() {
        if (mutation.current || !answer.trim()) return;
        mutation.current = true;
        setSending(true);
        setError('');
        try {
            await post('/wechat/questions/' + encodeURIComponent(item.id), {turn: item.turn, text: answer});
            onAnswered();
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            mutation.current = false;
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
