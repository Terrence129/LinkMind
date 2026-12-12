import {useEffect, useRef, useState} from 'react';
import {api, errorMessage, post, type AvailableModel} from './api';
import {effortLabel} from './Reasoning';
import {usePolling} from './usePolling';
import {ChannelAvatar, type Face} from './ChannelAvatar';
import {WechatBatch, type DirectoryThread} from './WechatBatch';

import {DirectoryStatus, type Grants, type ResourceAccess, type ChannelThread, type ChannelStatus, type ChannelReplies} from './Channel';

const statuses: Record<string, string> = {
    ONLINE: '账号在线', UNAVAILABLE: '服务暂不可用', RECONNECTING: '正在重连', LOGIN_REQUIRED: '请重新登录',
    OFF: '已关闭', CONNECTING: '正在连接', LISTENING: '正在接收新消息', DISCONNECTED: '连接中断，正在重连',
    CURSOR_EXPIRED: '续读位置已失效。重新开启后从新消息开始',
    MODEL_UNAVAILABLE: '回复模型不可用，请在下方更换模型或思考强度',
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

export function ChannelSettings({models, threadId, account, directory, application}: {
    application: 'wechat' | 'douyin';
    models: AvailableModel[]; threadId?: string; account?: Face; directory?: DirectoryThread[];
}) {
    const wechat = application === 'wechat';
    const label = wechat ? '微信' : '抖音';
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const [batchError, setBatchError] = useState('');
    const mutation = useRef(false);
    const {data: status, setData, error: loadError, refresh} = usePolling<ChannelStatus>('/channel?app=' + application, !working, 4000);
    const options = models.filter(model => model.toolCalling);
    const replies = status?.replies;
    const choice = replies?.model ? options.find(m => m.provider === replies.provider && m.model === replies.model) : options[0];
    const binding = {application, connection: status?.permissions?.connection, version: status?.permissions?.version,
        provider: replies?.provider ?? '', model: replies?.model ?? ''};
    function updateReply(changes: Partial<ChannelReplies>) {
        return change('replies', {...replies, ...changes});
    }
    const thread = status?.threads.find(item => item.id === threadId);
    const paired = status?.threads.find(item => item.ownerLinked);

    const grants = status?.permissions;
    const access = thread && (status?.overrides.find(value => value.id === thread.id)
        ?? {id: thread.id, history: false, observeAll: false, ownerRequests: false, naturalReplies: false});

    async function change(path: string, body?: unknown) {
        if (!status || mutation.current) return false;
        mutation.current = true;
        setWorking(true);
        setError('');
        setBatchError('');
        try {
            setData(await post<ChannelStatus>('/channel/' + path + '?app=' + application, body));
            return true;
        } catch (failure) {
            if (path === 'threads/batch') setBatchError(errorMessage(failure));
            else setError(errorMessage(failure));
            refresh();
            return false;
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

    if (status?.application && status.application !== application) {
        return <p className="settings-note">当前绑定的是另一个应用。切换页面不会更改已绑定的账号。</p>;
    }
    if (threadId) {
        if (loadError) return <div className="settings-actions">
            <p className="settings-error" role="alert">{loadError}</p>
            <button type="button" className="settings-button" onClick={refresh}>重新加载</button>
        </div>;
        if (!status) return <p className="settings-note" role="status">正在读取会话配置…</p>;
        if (!thread) return <p className="settings-note" role="status">此会话暂不可用。</p>;
        return <>
            <h3>会话配置</h3>
            {error && <p className="settings-error" role="alert">{error}</p>}
            {grants && access && !thread.ownerLinked && (wechat || thread.kind === 'group') && <div className="settings-card">
                {wechat && <Permission name="授权此会话读取历史" checked={access.history} disabled={working}
                    hint="允许私人助手及本会话回看记录。接待群消息时会带上最近的讨论。关闭后仍保留账号级授权。"
                    onChange={() => updateAccess({history: !access.history})}/>}
                {wechat && thread.kind === 'group' && <Permission name="允许本群自然接话"
                    checked={access.naturalReplies} disabled={working || (!grants.receiveReplies && !access.naturalReplies)}
                    hint={grants.receiveReplies
                        ? '助手发言后，模型会读取本群后续的普通文字消息，包括其他成员的发言，判断是否在追问。对话结束后需重新 @ 或引用助手。'
                        : '需先开启「接待新消息」。关闭接待期间不会自然接话。'}
                    onChange={() => updateAccess({naturalReplies: !access.naturalReplies})}/>}
                {wechat && thread.kind === 'group' && <Permission name="本人 @ 助手时直接在本群回复"
                    checked={access.ownerRequests} disabled={working || !status.ownerSubject}
                    hint={!status.ownerSubject ? '先在与 Agent 的好友私聊里完成本人配对。' :
                        '本群可接待时，你本人 @ 助手可使用已授权的个人工具。回答会直接发到本群，包括你要求查看的邮件等私人内容，所有群成员可见。解绑后关闭。'}
                    onChange={() => updateAccess({ownerRequests: !access.ownerRequests})}/>}
                {thread.kind === 'group' && <Permission name="让关注事项接收普通群消息" checked={access.observeAll} disabled={working}
                    hint="仅对已关注本群的事项生效。此开关只允许观察，回复还需单独授权。"
                    onChange={() => updateAccess({observeAll: !access.observeAll})}/>}
            </div>}
            <ChannelThreadSettings label={label} key={thread.id} thread={thread} enabled={status.enabled} onChanged={refresh}/>
        </>;
    }

    return <>
        <h3>账号连接</h3>
        <div className="settings-card">
            <div className="settings-row">
                {account?.avatar && <ChannelAvatar faces={[account]}/>}
                <div className="settings-label">
                    <strong>{label}收发</strong>
                    <small title={status?.account ?? undefined}>{wechat
                        ? status?.account ? 'Agent 账号 · ' + (account?.name || status.account) : '使用 Agent WeChat 当前登录的账号。'
                        : status?.account ? '消息身份 ID · ' + status.account : '扫码确认独立助手账号。'}</small>
                    {status?.ownerSubject && <small title={status.ownerSubject}>已验证本人 · {paired?.title || status.ownerSubject}</small>}
                    <small role="status">{working ? '正在保存…' : status ? !wechat && status.status === 'UNCONFIGURED' ? '抖音服务不可用' : statuses[status.status] || '请检查账号状态' : loadError ? '暂时无法读取状态' : '正在读取账号状态…'}</small>
                    {status?.status !== 'UNCONFIGURED' && status && !status.enabled && !choice &&
                        <small>选择可用模型后即可开启连接。</small>}
                </div>
                {status && (status.enabled || status.status !== 'UNCONFIGURED') &&
                    <button type="button" className="settings-switch" role="switch" aria-label={label + '收发'}
                        aria-checked={status.enabled} disabled={working || (!status.enabled && !choice)} onClick={() => void change(status.enabled ? 'disable' : 'enable', status.enabled ? {connection: grants?.connection, version: grants?.version} : binding)}/>}
            </div>
        </div>
        {error && <p className="settings-error" role="alert">{error}</p>}
        {replies && <section className="settings-block" aria-labelledby="reply-heading">
            <h3 id="reply-heading">回复设置</h3>
            <div className="settings-card">
                <label className="settings-row">
                    <span className="settings-label"><strong>回复模型</strong>
                        <small>{choice ? label + '新消息使用此模型。更换后使用该模型的默认强度。' : '模型不可用，请重新选择。'}</small>
                    </span>
                    <select aria-label="回复模型" disabled={working || !options.length}
                        value={replies.model ? options.findIndex(m => m === choice) : 'default'}
                        onChange={event => {
                            const model = options[Number(event.target.value)];
                            void updateReply({provider: model?.provider ?? '', model: model?.model ?? '', effort: null});
                        }}>
                        <option value="default">跟随默认{options[0] && ' · ' + options[0].model}</option>
                        {replies.model && !choice && <option value="-1" disabled>{replies.model}（不可用）</option>}
                        {options.map((model, i) => <option key={i} value={i}>{model.provider} · {model.model}</option>)}
                    </select>
                </label>
                {choice && (!!choice.reasoningEfforts?.length || replies.effort) && <label className="settings-row">
                    <span className="settings-label"><strong>思考强度</strong></span>
                    <select aria-label="思考强度" disabled={working} value={replies.effort ?? ''}
                        onChange={event => void updateReply({effort: event.target.value || null})}>
                        <option value="">模型默认{choice.defaultEffort && ' · ' + effortLabel(choice.defaultEffort)}</option>
                        {replies.effort && !choice.reasoningEfforts?.includes(replies.effort) &&
                            <option value={replies.effort} disabled>{effortLabel(replies.effort)}（不可用）</option>}
                        {choice.reasoningEfforts?.map(value => <option key={value} value={value}>{effortLabel(value)}</option>)}
                    </select>
                </label>}
                <label className="settings-row">
                    <span className="settings-label"><strong>联网搜索</strong>
                        <small>{choice?.webSearch ? '本人私聊或在已授权群聊中 @ 助手时，可按需搜索公开网页。' :
                            '搜索服务暂不可用。配置 DeepSeek 搜索后生效。'}</small>
                    </span>
                    <select aria-label="联网搜索" disabled={working} value={replies.search ? 'auto' : 'off'}
                        onChange={event => void updateReply({search: event.target.value === 'auto', participantSearch: false})}>
                        <option value="auto">自动</option><option value="off">关闭</option>
                    </select>
                </label>
                {replies.search && <Permission name="允许其他人联网搜索" checked={replies.participantSearch} disabled={working}
                    hint="接待群成员和好友时，可搜索公开网页，使用你的搜索额度。"
                    onChange={() => void updateReply({participantSearch: !replies.participantSearch})}/>}
            </div>
        </section>}
        {grants && <h3 className="channel-permissions">账号权限</h3>}
        {grants && <div className="settings-card">
            {wechat && grant('archiveRead', '读取账号全部聊天记录', '私人助手可按需查找此账号已保存的记录，包括接入前的消息。关闭后仍可逐个授权会话。')}
            {wechat && grant('mediaRead', '读取媒体和文章', '按已有授权读取附件和文章。启用云端语音后，接待、事项观察和获准回查的语音可送往百炼转写。')}
            {grant('receiveReplies', '接待新消息', wechat ? '接待好友私聊、群内 @ 和引用助手的消息。自然接话按群开启。本人配对和事项另按各自范围生效。' : '接待好友私信和群内原生 @。本人配对与事项另按各自权限处理。')}
            {grant('canInitiate', '主动联系好友和群', '允许助手提出对外操作，默认每次由你核对。')}
            {grants.canInitiate && grant('directSend', '按本人指示直接执行', wechat ? '你在私人入口要求的文字回复、引用、点名、转发和收藏无需逐次确认。转发可将原消息发给其他好友或群。群内另行要求的主动发送、全体提醒、撤回和新发附件仍需审核。' : '仅限本人指示的纯文字消息。要求先看稿时仍会等待审核。')}
            {grant('recordMemory', '允许从群聊提炼记忆', '仅限符合记忆规则的群来信。单独查询历史不会触发提炼。')}
        </div>}
        {wechat && status?.enabled && grants?.canInitiate && <Upload key={grants.connection} connection={grants.connection}/>}
        {loadError && <div className="settings-actions">
            <p className="settings-error" role="alert">{loadError}</p>
            <button type="button" className="settings-button" onClick={refresh}>重新加载</button>
        </div>}
        {wechat && status && <section className="settings-block" aria-labelledby="wechat-batch-heading">
            <h3 id="wechat-batch-heading">批量操作</h3>
            {grants && <WechatBatch key={grants.connection} status={status} grants={grants} directory={directory}
                disabled={working || !!loadError} error={batchError} apply={body => change('threads/batch', body)}/>}
            <DirectoryStatus status={status} thread={status.threads[0]}/>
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

function ChannelThreadSettings({thread, enabled, onChanged, label}: {label: string; thread: ChannelThread; enabled: boolean; onChanged: () => void}) {
    const [draft, setDraft] = useState<{text: string; revision: number}>();
    const [saving, setSaving] = useState(false);
    const [message, setMessage] = useState('');
    const [error, setError] = useState('');
    const mutation = useRef(false);
    const guidance = draft?.text ?? thread.guidance;
    const stale = !!draft && draft.revision !== thread.guidanceRevision && guidance.trim() !== thread.guidance;

    useEffect(() => {
        if (message && draft?.text === thread.guidance) setDraft(undefined);
    }, [draft, message, thread.guidance]);

    async function save() {
        if (mutation.current || !draft || stale || guidance.trim() === thread.guidance) return;
        mutation.current = true;
        setSaving(true);
        setError('');
        setMessage('');
        try {
            await post(`/channel/threads/${encodeURIComponent(thread.id)}/scope`, draft);
            setDraft({...draft, text: guidance.trim()});
            setMessage('已保存回复范围。');
            onChanged();
        } catch (failure) {
            setError(errorMessage(failure));
            onChanged();
        } finally {
            mutation.current = false;
            setSaving(false);
        }
    }

    return <>
        {thread.kind === 'direct' && <ChannelOwnerLink label={label} thread={thread} enabled={enabled} onChanged={onChanged}/>}
        {!thread.ownerLinked && <details className="settings-disclosure">
            <summary>回复范围与可公开的信息</summary>
            <form onSubmit={event => { event.preventDefault(); void save(); }}>
                <label className="settings-row">
                    <span className="settings-label"><strong>回复范围与可公开的信息</strong></span>
                    <textarea aria-label="回复范围与可公开的信息" rows={2} maxLength={4000} value={guidance} disabled={saving} onChange={event => {
                        setDraft({text: event.target.value, revision: draft?.revision ?? thread.guidanceRevision});
                        setMessage('');
                        setError('');
                    }}/>
                </label>
                <div className="settings-actions">
                    {message && <span className="settings-note" role="status">{message}</span>}
                    {stale && <span className="settings-error" role="alert">
                        回复范围已更新。当前内容为「{thread.guidance || '空'}」。
                        <button type="button" className="settings-button" onClick={() => {setDraft(undefined); setError('');}}>使用最新内容</button>
                        <button type="button" className="settings-button" onClick={() => {setDraft({text: guidance, revision: thread.guidanceRevision}); setError('');}}>保留草稿继续编辑</button>
                    </span>}
                    <button type="submit" className="settings-button ink" disabled={saving || stale || guidance.trim() === thread.guidance}>
                        {saving ? '正在保存…' : '保存回复范围'}
                    </button>
                </div>
                {error && <p className="settings-error" role="alert">{error}</p>}
            </form>
        </details>}
    </>;
}

function ChannelOwnerLink({thread, enabled, onChanged, label}: {label: string; thread: ChannelThread; enabled: boolean; onChanged: () => void}) {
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
                <strong>关联我的{label}</strong>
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
                <small>5 分钟内，用你自己的{label}号把配对码发给 Agent。</small>
            </span>
            <input type="text" readOnly value={challenge.code} onFocus={event => event.currentTarget.select()}/>
        </label>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </details>;
}
