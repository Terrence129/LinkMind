import {useEffect, useRef, useState} from 'react';
import {api, errorMessage, post, type AvailableModel} from './api';
import {effortLabel} from './Reasoning';
import {usePolling} from './usePolling';
import {ChannelAvatar, type Face} from './ChannelAvatar';
import {ClawBotLogin} from './ClawBot';
import {WechatBatch, type DirectoryThread} from './WechatBatch';

import {DirectoryStatus, type Grants, type ResourceAccess, type ChannelThread, type ChannelStatus, type ChannelReplies} from './Channel';

const receivedMedia = '可读当前消息的图片、文档、音频和视频片段。追问时可回看本会话已接待的图片，回查其他附件需要历史授权。启用云端语音后，可将音频送往百炼转写。';

const statuses: Record<string, string> = {
    CONFLICT: 'Bot 正被其他程序使用，请停掉其他轮询或改用专属 Bot', ONLINE: '账号在线', UNAVAILABLE: '服务暂不可用', RECONNECTING: '正在重连', LOGIN_REQUIRED: '请重新登录',
    OFF: '已关闭', CONNECTING: '正在连接', LISTENING: '正在接收新消息', DISCONNECTED: '连接中断，正在重连',
    RECOVERING: '正在补收已授权的历史消息', LISTENING_WITH_GAP: '正在接收，离线期间记录可能不完整',
    CURSOR_EXPIRED: '续读位置已失效。重新开启后从新消息开始',
    MODEL_UNAVAILABLE: '回复模型不可用，请在下方更换模型或思考强度',
    UNCONFIGURED: '请先连接助手微信号',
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

export function ChannelSettings({models, threadId, account, directory, application, refreshInbox}: {
    application: string; refreshInbox?: () => void;
    models: AvailableModel[]; threadId?: string; account?: Face; directory?: DirectoryThread[];
}) {
    const wechat = application === 'wechat';
    const telegram = application === 'telegram';
    const clawbot = application === 'clawbot';
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const [batchError, setBatchError] = useState('');
    const mutation = useRef(false);
    const {data: status, setData, error: loadError, refresh} = usePolling<ChannelStatus>('/channel?app=' + application, !working, 4000);
    const label = status?.label || application;
    const options = models.filter(model => model.toolCalling);
    const replies = status?.replies;
    const choice = replies?.model ? options.find(m => m.provider === replies.provider && m.model === replies.model) : options[0];
    const defaultEffort = (!replies?.model ? choice?.preferredEffort : null) ?? choice?.defaultEffort;
    const binding = {application, connection: status?.permissions?.connection, version: status?.permissions?.version,
        provider: replies?.provider ?? '', model: replies?.model ?? ''};
    function updateReply(changes: Partial<ChannelReplies>) {
        return change('replies', {...replies, ...changes});
    }
    const thread = status?.threads.find(item => item.id === threadId);
    const paired = status?.threads.find(item => item.ownerLinked);

    const grants = status?.permissions;
    const access = thread && (status?.overrides.find(value => value.id === thread.id)
        ?? {id: thread.id, history: false, observeAll: false, observeMemory: false, explore: false, ownerRequests: false, naturalReplies: false});

    async function change(path: string, body?: unknown) {
        if (!status || mutation.current) return false;
        mutation.current = true;
        setWorking(true);
        setError('');
        setBatchError('');
        try {
            setData(await post<ChannelStatus>('/channel/' + path + '?app=' + application, body));
            refreshInbox?.();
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
    function refreshAll() { refresh(); refreshInbox?.(); }
    function pairing(item: ChannelThread) {
        return <ChannelOwnerLink key={item.id + status?.enabled + item.ownerLinked} privateOnly thread={item}
            label={label} enabled={!!status?.enabled} onChanged={refreshAll}/>;
    }
    if (threadId) {
        if (loadError) return <div className="settings-actions">
            <p className="settings-error" role="alert">{loadError}</p>
            <button type="button" className="settings-button" onClick={refresh}>重新加载</button>
        </div>;
        if (!status) return <p className="settings-note" role="status">正在读取会话配置…</p>;
        if (!thread) return <p className="settings-note" role="status">此会话暂不可用。</p>;
        const localHistory=grants && access && <Permission name="授权此会话读取历史" checked={access.history} disabled={working}
            hint={clawbot ? '仅限本机保留的这段 ClawBot 对话。可按需查找旧消息，读取原件还需开启「读取附件和语音」。'
                : thread.ownerLinked ? '允许私人助手按需检索这段会话。历史附件还需要媒体读取权限。其他已授权的群内查询可能会在群里答复。'
                : wechat ? '允许私人助手及本会话回看记录。接待群消息时会带上最近的讨论。你在其他已授权群点名查询时，助手可在那里答复。关闭后仍保留账号级授权。'
                : telegram ? '仅能检索 Bot 已保留的消息。查看原件还需媒体权限。请先确认相关用户已同意。'
                : thread.kind==='direct' ? '允许助手按此会话回看私信。本人查询时可读取抖音历史。'
                : '本群接待只读本机缓存。你主动查询时，私人助手可向抖音只读查询本群历史，并在你发起查询的已授权群回复。'}
            onChange={()=>updateAccess({history:!access.history})}/>;
        if (clawbot) return <>
            {pairing(thread)}
            {error && <p className="settings-error" role="alert">{error}</p>}
            {(thread.ownerLinked || access?.history) && <div className="settings-card">{localHistory}</div>}
        </>;
        return <>
            <h3>会话配置</h3>
            {error && <p className="settings-error" role="alert">{error}</p>}
            {thread.ownerLinked && <div className="settings-card">{localHistory}</div>}
            {grants && access && !thread.ownerLinked && <div className="settings-card">
                {localHistory}
                {!telegram && thread.kind === 'direct' && <Permission name="允许查看个人资料"
                    checked={!!access.explore} disabled={working}
                    hint={wechat ? "控制个人资料和后台探索。你主动要求查看可见头像或朋友圈时无需开启。后台保存仍需开启私聊学习和自动探索。" : "控制个人资料和后台探索。你主动要求查看头像时无需开启。"}
                    onChange={() => updateAccess({explore: !access.explore})}/>}
                {thread.kind === 'direct' && <Permission name="从这段私聊中学习" checked={access.observeMemory} disabled={working}
                    hint="记住开启后对方发来的消息和助手已发送的回复。关闭或配对本人后，停用这些来源。"
                    onChange={() => updateAccess({observeMemory: !access.observeMemory})}/>}
                {thread.kind === 'group' && <Permission name="允许本群自然接话"
                    checked={access.naturalReplies} disabled={working || (!grants.receiveReplies && !access.naturalReplies)}
                    hint={grants.receiveReplies
                        ? '助手发言后会判断群成员的后续文字在问谁。点赞可以不回复，仍可继续追问。群友接手后，需重新 @ 或引用助手。'
                        : '需先开启「接待新消息」。关闭接待期间不会自然接话。'}
                    onChange={() => updateAccess({naturalReplies: !access.naturalReplies})}/>}
                {thread.kind === 'group' && <Permission name="允许本人在本群使用私人助手"
                    checked={access.ownerRequests} disabled={working || !status.ownerSubject}
                    hint={!status.ownerSubject ? '先在与 Agent 的好友私聊里完成本人配对。' :
                        (access.ownerRequests ? '' : '当前仅普通接待。查询其他群需开启此项，并授权目标群历史。') +
                        '你 @ 助手或原生引用本群助手的发言时，可使用已授权的个人工具，另发文字按发送账号的直发设置处理。' +
                        '同时开启自然接话后，交谈中你不用再 @，另发文字也沿用同一设置。' +
                        '回答直接发到本群，包括你要求查看的头像、朋友圈、邮件和其他群消息，所有成员可见。解绑后关闭。'}
                    onChange={() => updateAccess({ownerRequests: !access.ownerRequests})}/>}
                {thread.kind === 'group' && <Permission name="让关注事项接收普通群消息" checked={access.observeAll} disabled={working}
                    hint="仅对已关注本群的事项生效。此开关只允许观察，回复还需单独授权。"
                    onChange={() => updateAccess({observeAll: !access.observeAll})}/>}
                {thread.kind === 'group' && <Permission name="从本群日常交流中学习" checked={access.observeMemory}
                    disabled={working || (!grants.recordMemory && !access.observeMemory)}
                    hint={grants.recordMemory ? '助手可记住开启后收到的群消息，包括没人 @ 时的讨论。不自动发言，关闭后停用这部分记忆。'
                        : '请先开启账号的「允许从群聊提炼记忆」。'}
                    onChange={() => updateAccess({observeMemory: !access.observeMemory})}/>}
            </div>}
            <ChannelThreadSettings label={label} key={thread.id} thread={thread} enabled={status.enabled} onChanged={refresh}/>
        </>;
    }

    return <>
        {(telegram || clawbot) && status && <BotBinding key={application} status={status} refresh={refreshAll}/>}
        {((!telegram && !clawbot) || grants) && <>
        <h3>账号连接</h3>
        <div className="settings-card">
            <div className="settings-row">
                {account?.avatar && <ChannelAvatar preview faces={[account]}/>}
                <div className="settings-label">
                    <strong>{label}{wechat?'自动接待':'收发'}</strong>
                    <small>{status?.account ? 'Agent 账号 · ' + (account?.name || '本账号') : '扫码登录独立助手账号后可开启收发。'}</small>
                    {status?.ownerSubject && <small title={status.ownerSubject}>已验证本人 · {paired?.title || '已关联私聊'}</small>}
                    <small role="status">{working ? '正在保存…' : status ? !wechat && status.status === 'UNCONFIGURED' ? label+' 服务不可用' : statuses[status.status] || '请检查账号状态' : loadError ? '暂时无法读取状态' : '正在读取账号状态…'}</small>
                    {status?.status !== 'UNCONFIGURED' && status && !status.enabled && !choice &&
                        <small>选择可用模型后即可开启连接。</small>}
                </div>
                {status && (status.enabled || status.status !== 'UNCONFIGURED') &&
                    <button type="button" className="settings-switch" role="switch" aria-label={label + '收发'}
                        aria-checked={status.enabled} disabled={working || (!status.enabled && !choice)} onClick={() => void change(status.enabled ? 'disable' : 'enable', status.enabled ? {connection: grants?.connection, version: grants?.version} : binding)}/>}
            </div>
        </div>
        {clawbot && status?.threads[0] && pairing(status.threads[0])}
        </>}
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
                        <option value="">{replies.model ? '模型默认' : '跟随默认'}{defaultEffort && ' · ' + effortLabel(defaultEffort)}</option>
                        {replies.effort && !choice.reasoningEfforts?.includes(replies.effort) &&
                            <option value={replies.effort} disabled>{effortLabel(replies.effort)}（不可用）</option>}
                        {choice.reasoningEfforts?.map(value => <option key={value} value={value}>{effortLabel(value)}</option>)}
                    </select>
                </label>}
                <label className="settings-row">
                    <span className="settings-label"><strong>联网搜索</strong>
                        <small>{choice?.webSearch ? (clawbot ? '在本人私聊中按需搜索公开网页。' : '本人私聊或在已授权群聊中 @ 助手时，可按需搜索公开网页。') :
                            '搜索服务暂不可用。配置 DeepSeek 搜索后生效。'}</small>
                    </span>
                    <select aria-label="联网搜索" disabled={working} value={replies.search ? 'auto' : 'off'}
                        onChange={event => void updateReply({search: event.target.value === 'auto', participantSearch: false})}>
                        <option value="auto">自动</option><option value="off">关闭</option>
                    </select>
                </label>
                {!clawbot && replies.search && <Permission name="允许其他人联网搜索" checked={replies.participantSearch} disabled={working}
                    hint="接待群成员和好友时，可搜索公开网页，使用你的搜索额度。"
                    onChange={() => void updateReply({participantSearch: !replies.participantSearch})}/>}
            </div>
        </section>}
        {paired && grants && <section className="settings-block">
            <h3>私下请示</h3>
            <div className="settings-card">
                <label className="settings-row">
                    <span className="settings-label"><strong>通过{label}联系我</strong>
                        <small>{grants.canInitiate ? '自动选择时优先在使用中的网页提醒，其次参考本人近期私聊。请示始终可在「活动」答复。'
                            : '主动联系已关闭，请到「活动」查看待处理问题。'}</small></span>
                    <select value={status?.questionMode ?? 'AUTO'} disabled={working} aria-label={'通过' + label + '联系我'}
                        onChange={event => void change('question-mode', {connection: grants.connection, version: grants.version, mode: event.target.value})}>
                        <option value="AUTO">自动选择</option>
                        <option value="PREFER">优先使用</option>
                        <option value="MUTE">免打扰</option>
                    </select>
                </label>
            </div>
        </section>}
        {grants && <h3 className="channel-permissions">账号权限</h3>}
        {grants && <div className="settings-card">
            {wechat && grant('archiveRead', '读取账号全部聊天记录', '私人助手可按需查找此账号已保存的记录，包括接入前的消息。关闭后仍可逐个授权会话。')}
            {grant('mediaRead', wechat ? '读取媒体和文章' : '读取附件和语音', receivedMedia +
                (wechat ? '回查文章需要历史授权。头像和朋友圈按账号可见范围读取。'
                    : clawbot ? '优先使用微信提供的语音文字。'
                    : application==='douyin' ? '仅限本机缓存中仍有可用原件的消息。' : ''))}
            {!clawbot && grant('receiveReplies', wechat ? '接待新消息' : '自动回复新消息', wechat ? '接待好友私聊、群内 @ 和引用助手的消息。自然接话按群开启。本人配对和事项另按各自范围生效。' : '接待好友私信、群内原生 @ 和引用助手的消息。自然接话按群开启。本人配对与事项另按各自权限处理。')}
            {clawbot ? grant('canInitiate', '主动联系我', '允许助手在这段私聊里发送请示和通知。微信会话过期时，请先给 ClawBot 发一条消息。')
                : grant('canInitiate', '主动联系好友和群', '允许助手提出对外操作，默认每次由你核对。')}
            {grants.canInitiate && grant('directSend', '按本人指示直接执行', clawbot ? '你明确要求给本人微信 ClawBot 发文字时，助手可直接发送。' : '你在私聊或已授权群里明确要求发文字时，助手直接发送，无需再次确认。要求先看稿时会等你审核。' +
                (wechat ? '私下交代时还可直接转发和收藏。全体提醒、撤回和新发附件仍需确认。' : ''))}
            {!clawbot && grant('recordMemory', '允许从群聊提炼记忆', '可记住群内接待。日常交流需在对应群开启学习。关闭后停用这些来源。')}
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

function BotBinding({status, refresh}: {status: ChannelStatus; refresh: () => void}) {
    const clawbot=status.application==='clawbot';
    const local=usePolling<boolean>('/channel/telegram/local', !clawbot);
    const [pending,setPending]=useState(false);
    const [error,setError]=useState('');
    const [confirm,setConfirm]=useState(false);
    const binding=status.permissions;
    async function update(payload:object) {
        setPending(true);
        setError('');
        try {
            await api('/channel/'+(clawbot?'clawbot':'telegram')+'/'+(binding?'unbind':'bind'),{
                method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)
            },50000);
            setConfirm(false);
        } catch (e) { setError(errorMessage(e)); }
        finally { setPending(false); refresh(); }
    }
    return <section className="settings-block">
        <h3>{clawbot ? status.label : 'Telegram Bot'}</h3>
        <div className="settings-card">
            {binding ? <div className="settings-row">
                <span className="settings-label"><strong>{clawbot ? '已绑定微信 ClawBot' : '@'+status.account}</strong>
                    <small>{clawbot ? status.status==='LOGIN_REQUIRED' ? '登录已失效，请关闭收发，解除绑定后重新扫码。'
                        : '开启收发后，在下方完成本人配对。解绑前请先关闭收发。'
                        : '开启收发后，先给 Bot 发一条私聊，再回到会话配置完成本人配对。'}</small>
                    {confirm && <small>解绑会移除已保存的凭据和配对。重新连接需要重新授权。</small>}
                </span>
                {!status.enabled && <button type="button" className="settings-button" disabled={pending}
                    onClick={()=>confirm ? void update({connection:binding.connection,version:binding.version}) : setConfirm(true)}>
                    {confirm?'确认解除绑定':'解除绑定'}</button>}
                {confirm && <button type="button" className="settings-button" onClick={()=>setConfirm(false)}>取消</button>}
            </div> : clawbot ? <ClawBotLogin refresh={refresh}/> : <>
                {local.data && <div className="settings-row">
                    <span className="settings-label"><strong>使用本机 Bot</strong><small>已为当前账号配置 Token，无需再次填写。</small></span>
                    <button type="button" className="settings-button" disabled={pending} onClick={()=>void update({local:true})}>连接本机 Bot</button>
                </div>}
                <form className="settings-row" onSubmit={event=>{
                    event.preventDefault();
                    const token=new FormData(event.currentTarget).get('token');
                    event.currentTarget.reset();
                    void update({token});
                }}>
                    <label className="settings-label"><strong>{local.data?'或手动输入 Token':'Bot Token'}</strong>
                        <small>在 Telegram 的 @BotFather 创建独立 Bot，连接后再开启收发。</small>
                        <input required name="token" type="password" autoComplete="off" maxLength={160} aria-label="Bot Token"/>
                    </label>
                    <button type="submit" className="settings-button" disabled={pending}>验证并连接</button>
                </form>
            </>}
        </div>
        {!clawbot && <p className="settings-note">仅将 Bot 加入已获相关用户同意的会话。开启收发后，本机会留存 Bot 收到的消息供你查看。自动回复和历史读取需另行授权。离线超过 24 小时可能缺失消息。</p>}
        {pending && <p role="status">正在更新连接…</p>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </section>;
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

function ChannelOwnerLink({thread, enabled, onChanged, label, privateOnly}: {label: string; privateOnly?: boolean; thread: ChannelThread; enabled: boolean; onChanged: () => void}) {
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

    return <details className="settings-disclosure" open={privateOnly}>
        <summary>本人配对{thread.ownerLinked && <span className="settings-note">已关联</span>}</summary>
        <div className="settings-row">
            <div className="settings-label">
                <strong>关联我的{label}</strong>
                <small>{thread.ownerLinked ? '已连接你的私人助手。对话、记忆和委托事项与网页同步。'
                    : privateOnly ? '配对后，你发来的私聊将接入网页的私人助手。' : '关联后，助手能在群聊里识别你。这个私聊用于私人对话、请示和结果回送。'}</small>
            </div>
            {(enabled || thread.ownerLinked) && <button type="button" className={`settings-button${thread.ownerLinked ? ' danger' : ''}`}
                disabled={saving} onClick={() => void changeLink()}>
                {saving ? '正在处理…' : thread.ownerLinked ? '解除本人关联' : challenge ? '重新生成配对码' : '生成配对码'}
            </button>}
            {!enabled && !thread.ownerLinked && <small>开启连接即可配对。</small>}
        </div>
        {challenge && enabled && !thread.ownerLinked && <label className="settings-row">
            <span className="settings-label"><strong>配对码</strong>
                <small>{privateOnly ? '5 分钟内，把配对码单独发到手机微信的「微信 ClawBot」会话。'
                    : '5 分钟内，用你自己的'+label+'号把配对码发给 Agent。'}</small>
            </span>
            <input type="text" readOnly value={challenge.code} onFocus={event => event.currentTarget.select()}/>
        </label>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </details>;
}
