import {useEffect, useRef, useState} from 'react';
import {api, errorMessage, post, type Choice} from './api';
import {usePolling} from './usePolling';

import {DirectoryStatus, type Grants, type ResourceAccess, type ChannelThread, type ChannelStatus} from './Channel';

const statuses: Record<string, string> = {
    OFF: '已关闭', CONNECTING: '正在连接', LISTENING: '正在接收新消息', DISCONNECTED: '连接中断，正在重连',
    CURSOR_EXPIRED: '续读位置已失效。重新开启后从新消息开始',
    MODEL_UNAVAILABLE: '自动回复所选模型不可用，关闭后可换模型重新开启',
    UNCONFIGURED: '未配置 Agent WeChat CLI 密钥',
};
function Permission({name, hint, checked, disabled, onChange}: {
    name: string; hint: string; checked: boolean; disabled: boolean; onChange: () => void;
}) {
    return <div className="settings-row">
        <span className="settings-label"><strong>{name}</strong><small>{hint}</small></span>
        <button type="button" className="settings-switch" role="switch" aria-label={name}
            aria-checked={checked} disabled={disabled} onClick={onChange}/>
    </div>;
}

function ThreadSelect({status, thread, onSelect}: {status: ChannelStatus; thread: ChannelThread; onSelect: (id: string) => void}) {
    return <select aria-label="微信会话" value={thread.id} onChange={event => onSelect(event.target.value)}>
        {status.threads.map(item => <option key={item.id} value={item.id}>
            {item.kind === 'group' ? '群聊' : '好友'} · {item.title}
        </option>)}
    </select>;
}

export function WechatSettings({active, choice}: {active: boolean; choice?: Choice}) {
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const [selection, setSelection] = useState('');
    const mutation = useRef(false);
    const {data: status, setData, error: loadError, refresh} = usePolling<ChannelStatus>('/channel', active && !working, 4000);
    const thread = status?.threads.find(item => item.id === selection) ?? status?.threads[0];

    const grants = status?.permissions;
    const access = thread && (status?.overrides.find(value => value.id === thread.id)
        ?? {id: thread.id, history: false, observeAll: false, ownerRequests: false});

    async function change(path: string, body?: unknown) {
        if (!status || mutation.current) return;
        mutation.current = true;
        setWorking(true);
        setError('');
        try {
            setData(await post<ChannelStatus>('/channel/' + path, body));
        } catch (failure) {
            setError(errorMessage(failure));
            refresh();
        } finally {
            mutation.current = false;
            setWorking(false);
        }
    }

    function grant(key: Exclude<keyof Grants, 'connection' | 'version'>, name: string, hint: string) {
        if (!grants) return null;
        return <Permission name={name} hint={hint} checked={grants[key]} disabled={working}
            onChange={() => change('permissions', {...grants, [key]: !grants[key],
                ...(key === 'canInitiate' && grants.canInitiate && {directSend: false})})}/>;
    }
    function updateAccess(changes: Partial<ResourceAccess>) {
        return change('resource-access', {permissions: grants, access: {...access, ...changes}});
    }

    return <>
        <h3>微信</h3>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label">
                    <strong>连接微信账号</strong>
                    <small>{status?.account ? "Agent 账号 · " + status.account : "使用 Agent WeChat 当前登录的账号。"}</small>
                    {status?.ownerSubject && <small style={{overflowWrap: 'anywhere'}}>已验证本人 · {status.ownerSubject}</small>}
                    <small role="status">{working ? '正在保存…' : status ? statuses[status.status] : loadError ? '暂时无法读取状态' : '正在读取微信状态…'}</small>
                    {status?.status !== 'UNCONFIGURED' && status && !status.enabled && !choice &&
                        <small>选择可用模型后即可开启连接。</small>}
                </div>
                {status && (status.enabled || status.status !== 'UNCONFIGURED') &&
                    <button type="button" className="settings-switch" role="switch" aria-label="微信收发"
                        aria-checked={status.enabled} disabled={working || (!status.enabled && !choice)} onClick={() => void change(status.enabled ? 'disable' : 'enable', status.enabled ? undefined : choice)}/>}
            </div>
        </div>
        {grants && <div className="settings-card">
            {grant('archiveRead', '读取账号全部聊天记录', '私人助手可按需查找此账号已保存的记录，包括接入前的消息。关闭后仍可逐个授权会话。')}
            {grant('mediaRead', '读取媒体和文章', '限已授权的历史。允许读取附件信息、已缓存的文本和文章正文。')}
            {grant('receiveReplies', '接待新消息', '回复好友和群内真实点名。本人配对和事项另按各自范围生效。')}
            {grant('canInitiate', '主动联系好友和群', '允许助手提出对外操作，默认每次由你核对。')}
            {grants.canInitiate && grant('directSend', '按本人指示直接发文字', '私人入口发起的文字、引用和点名无需逐条审核。本群内对你的直接答复不受此项影响。群里另行要求的主动发送、全体提醒、转发与附件仍需审核。')}
            {grant('recordMemory', '允许从群聊提炼记忆', '仅限符合记忆规则的群来信。单独查询历史不会触发提炼。')}
        </div>}
        {status?.enabled && grants?.canInitiate && <Upload key={grants.connection} connection={grants.connection}/>}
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
                {grants && access && !thread.ownerLinked && <div className="settings-card">
                    <Permission name="授权此会话读取历史" checked={access.history} disabled={working}
                        hint="允许私人助手及本会话按需回看此处记录。关闭后仍保留账号级授权。"
                        onChange={() => updateAccess({history: !access.history})}/>
                    {thread.kind === 'group' && <Permission name="本人 @ 助手时直接在本群回复"
                        checked={access.ownerRequests} disabled={working || !status.ownerSubject}
                        hint={!status.ownerSubject ? '先在与 Agent 的好友私聊里完成本人配对。' :
                            '本群可接待时，你本人 @ 助手可使用已授权的个人工具。回答会直接发到本群，包括你要求查看的邮件等私人内容，所有群成员可见。解绑后关闭。'}
                        onChange={() => updateAccess({ownerRequests: !access.ownerRequests})}/>}
                    {thread.kind === 'group' && <Permission name="让关注事项接收普通群消息" checked={access.observeAll} disabled={working}
                        hint="仅对已关注本群的事项生效。未被点名时只观察。"
                        onChange={() => updateAccess({observeAll: !access.observeAll})}/>}
                </div>}
                <ChannelThreadSettings key={thread.id} thread={thread} enabled={status.enabled} onChanged={refresh}/>
            </>}
            <DirectoryStatus status={status} thread={thread}/>
        </section>}
    </>;
}

function Upload({connection}: {connection: string}) {
    const [result, setResult] = useState<{id: string; filename: string}>();
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    async function stage(file: File) {
        setBusy(true);
        setError('');
        setResult(undefined);
        const data = new FormData();
        data.append('connection', connection);
        data.append('file', file);
        try {
            setResult(await api<{id: string; filename: string}>('/wechat/uploads', {
                method: 'POST', body: data, signal: AbortSignal.timeout(45000),
            }));
        } catch (reason) { setError(errorMessage(reason)); }
        finally { setBusy(false); }
    }
    return <details className="settings-disclosure">
        <summary>准备发送附件</summary>
        <label className="settings-row">
            <span className="settings-label"><strong>上传至当前微信账号</strong>
                <small>不超过 100 MB。上传不会发送，把附件编号交给私人助手并指定收件人。</small>
                <input type="file" disabled={busy} onChange={e => {
                    const file = e.target.files?.[0];
                    if (file) void stage(file);
                    e.target.value = '';
                }}/>
            </span>
        </label>
        {busy && <small role="status">正在上传并核对文件…</small>}
        {result && <label className="settings-row"><span className="settings-label">
            <strong>附件编号 · {result.filename}</strong>
            <input readOnly value={result.id} onFocus={e => e.currentTarget.select()}/>
        </span></label>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </details>;
}

function ChannelThreadSettings({thread, enabled, onChanged}: {thread: ChannelThread; enabled: boolean; onChanged: () => void}) {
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
            await post(`/channel/threads/${encodeURIComponent(thread.id)}/scope`, {text: guidance});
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

function WechatOwnerLink({thread, enabled, onChanged}: {thread: ChannelThread; enabled: boolean; onChanged: () => void}) {
    const [challenge, setChallenge] = useState<{code: string; expiresAt: string}>();
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const mutation = useRef(false);

    async function changeLink() {
        if (mutation.current) return;
        mutation.current = true;
        setSaving(true);
        setError('');
        const path = '/channel/threads/' + encodeURIComponent(thread.id);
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
                    : '关联后，助手能在群聊里识别你。这个私聊用于私人对话、请示和结果回送。'}</small>
            </div>
            {(enabled || thread.ownerLinked) && <button type="button" className={`settings-button${thread.ownerLinked ? ' danger' : ''}`}
                disabled={saving} onClick={() => void changeLink()}>
                {saving ? '正在处理…' : thread.ownerLinked ? '解除本人关联' : challenge ? '重新生成配对码' : '生成配对码'}
            </button>}
            {!enabled && !thread.ownerLinked && <small>开启连接即可配对。</small>}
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
