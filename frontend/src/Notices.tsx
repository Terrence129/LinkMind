import {PreviewImage} from './PreviewImage';
import {useContext, useState} from 'react';
import {AssistantStopped} from './AssistantSettings';
import {errorMessage, post} from './api';
import {usePrivatePolling} from './usePolling';

const status = {
    REVIEW: '待你核对', QUESTION: '等你答复', RUNNING: '目标会话正在处理', READY: '等待派发',
    DISPATCHED: '正在派发，等待回执', UNKNOWN: '回执未确认，无需审批', ACCEPTED: '已发送',
    FAILED: '执行失败，未自动重试', CANCELLED: '已取消或授权已变化', DRAFT: '私人草稿 · 未发送',
    ASSESS: '评估完成 · 未发送', SKIPPED: '已决定不发送',
};
const modes = {SEND: '发送正文', EXACT: '逐字发送', DRAFT: '仅拟稿', ASSESS: '仅评估'};
const operations: Record<string,string> = {FORWARD: '逐条转发', COMBINE: '合并转发', RECALL: '撤回消息',
    MARK_READ: '标记微信已读', FAVORITE: '收藏到微信', SHARE: '分享链接', CONTACT: '分享联系人', IMAGE: '发送图片', FILE: '发送文件',
    VIDEO: '发送视频', VOICE: '发送语音', STICKER: '发送表情'};
type Source = {id: string; author: string; preview: string};
type Evidence = {matchingOutgoing?: boolean; detail?: string; statusCode?: number; checkCode?: number; httpStatus?: number; localRead?: boolean; phoneReceipt?: boolean; partial?: boolean; remoteOutcome?: string;
    items?: {index: number; state: string; serverId?: string; sourceMessageIds: string[]; errorCode?: string}[]};
type Composition = Partial<Source> & {withheld?: boolean; generated?: boolean;auto?: boolean; evidence?: Evidence; kind?: string; replyTo?: string; mentions?: string[]; sources?: Source[];
    sourceThread?: string; title?: string; value?: string; fileName?: string; byteLength?: number; sha256?: string};
type Notice = {
    mainId: string; sourceTurn: string; sourceMessage?: string | null; label: string; composition: string; kind: string; failureReason?: string;
    id: string; version: number; title: string; threadId: string; mode: keyof typeof modes;
    material: string; output?: string; state: keyof typeof status; serverId?: string; sendId?: string;
};

function noticeSummary(item: Notice) {
    const details: Composition = JSON.parse(item.composition);
    if (details.withheld && item.state === 'REVIEW') return '无法批准分享 · 可撤回';
    if (details.withheld && item.state === 'QUESTION') return '无法答复 · 可撤回';
    if (item.state === 'UNKNOWN' && details.evidence?.matchingOutgoing) return '已查到同文发出记录，原回执未关联';
    if (item.state === 'FAILED') return item.failureReason || details.evidence?.detail || status.FAILED;
    if (item.state === 'REVIEW' && details.auto) return '等待直接执行';
    return noticeState(item.state, details.kind);
}

function NoticeCard({item, refresh, pending}: {item: Notice; pending?: boolean; refresh: () => void}) {
    const stopped = useContext(AssistantStopped);
    const [answer, setAnswer] = useState('');
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const details: Composition = JSON.parse(item.composition);
    const evidence = details.evidence;
    const summary = noticeSummary(item);
    const operation = details.kind && operations[details.kind];
    const automatic = item.state === 'REVIEW' && details.auto;
    const review = item.state === 'REVIEW' && !automatic && !details.withheld;
    const question = item.state === 'QUESTION' && !details.withheld;
    const canSend = item.mode === 'SEND' || item.mode === 'EXACT';
    const body = canSend && !question && !operation ? item.output ?? item.material : item.material;
    async function act(action: 'APPROVE' | 'CANCEL' | 'ANSWER' | 'ACKNOWLEDGE') {
        if (saving || ((stopped || details.withheld) && (action === 'APPROVE' || action === 'ANSWER'))) return;
        setSaving(true);
        setError('');
        try {
            if (action === 'ACKNOWLEDGE') {
                await post('/activity/records/' + item.id + '/acknowledge', {version: item.version, state: item.state});
            } else await post('/channel/notices/' + item.id, {version: item.version, action, answer: action === 'ANSWER' ? answer : null});
            refresh();
        } catch (e) { setError(errorMessage(e)); refresh(); }
        finally { setSaving(false); }
    }
    return <article className="work-item" data-notice={item.id}>
        <header><strong>{item.label} · {item.title}</strong><span role="status">{summary}</span></header>
        <div className="muted">{operation || modes[item.mode]} · {item.kind === 'group' ? '群聊' : '私聊'} {!item.sendId && <>ID {item.threadId}</>}</div>
        {details.replyTo && <div className="work-delivery message-text">引用 {details.author}{!item.sendId && <> · {details.replyTo}</>}{'\n'}{details.preview}</div>}
        {details.mentions?.length && <div className="message-text">提醒 {details.mentions.map(id => id === '*' ? '所有人' : '@' + id).join('、')}</div>}
        {details.sources?.map(source => <div className="work-delivery message-text" key={source.id}>
            {details.sourceThread} · {source.author} · {source.id}{'\n'}{source.preview}</div>)}
        {operation ? <div className="message-text">{details.title || details.fileName} {details.value}</div>
            : <div className="message-text">{details.withheld ? '分享内容当前不可查看' : body}</div>}
        {!details.withheld && body !== item.material && <details><summary>查看原始委托</summary>
            <div className="message-text">{item.material}</div></details>}
        {details.generated && details.kind==='IMAGE' && <PreviewImage className="channel-thumbnail"
            src={'/api/conversations/'+item.mainId+'/media/'+details.value+'?preview=true'}
            download={'/api/conversations/'+item.mainId+'/media/'+details.value} alt={details.fileName || '待发送图片'}/>}
        {details.generated && <a href={'/api/conversations/'+item.mainId+'/media/'+details.value} download={details.fileName}>下载核对后再发送</a>}
        {details.sha256 && <details><summary>附件 · {details.byteLength} 字节</summary>
            <div className="message-text">SHA-256 {details.sha256}</div></details>}
        {!details.withheld && item.output && item.output !== body && !operation && <div className="work-delivery"><div className="message-text">{item.output}</div></div>}
        {(review || question) && <p className="muted">只提供允许目标会话使用的信息。{operation ? '确认后将执行上述操作。' : canSend
            ? '确认后，助手可按上述要求向此会话发送一次。' : '结果仅你可见。'}</p>}
        {(review || question) && stopped && <p role="status">助手当前不可用，不能继续派发。</p>}
        {question && <textarea disabled={stopped} aria-label="本次通知的公开答复" maxLength={2000} value={answer}
            onChange={e => setAnswer(e.target.value)} placeholder="仅用于这次通知的决定"/>}
        {item.state==='UNKNOWN' && <p className="muted">{evidence?.matchingOutgoing ? evidence.detail :
            '系统会核对原操作，不会重复发送。新消息可独立发送。'}</p>}
        {evidence?.localRead && <p className="muted">本地已读 · {evidence.phoneReceipt ? '手机回执已发送' : '手机回执未确认'}</p>}
        {evidence?.partial && <p role="status">{details.kind==='VOICE'?'只核实了部分语音，请逐段核对。':'部分消息已发送，请逐条核对。'}不会自动重发。</p>}
        {evidence?.items?.map(step => <div className="message-text" key={step.index}>
            {details.kind==='VOICE' ? '第 '+(step.index+1)+' 段 · '+(step.serverId?'已发送':'待核对')
                : step.sourceMessageIds?.join('、')+' · '+(step.state==='accepted' ? (step.serverId?'已发送':'待核对') : step.state)} {step.serverId} {step.errorCode}
        </div>)}
        {evidence?.detail && evidence.detail !== summary && !evidence.matchingOutgoing && <p role="status">{evidence.detail}</p>}
        {evidence?.statusCode != null && <div className="muted">平台状态码 {evidence.statusCode}</div>}
        {evidence?.checkCode != null && <div className="muted">平台检查码 {evidence.checkCode}</div>}
        {evidence?.httpStatus != null && <div className="muted">接口状态码 {evidence.httpStatus}</div>}
        {item.sendId && <details><summary>发送凭证</summary>
            <div className="message-text">会话 ID {item.threadId}</div>
            {details.replyTo && <div className="message-text">引用消息编号 {details.replyTo}</div>}
            <div className="message-text">发送编号 {item.sendId}</div>
            {item.serverId && <div className="message-text">平台消息编号 {item.serverId}</div>}
        </details>}
        {pending && (item.state === 'FAILED' || item.state === 'UNKNOWN') &&
            <button disabled={saving} onClick={() => act('ACKNOWLEDGE')}>已知晓</button>}
        {(item.state === 'REVIEW' || item.state === 'QUESTION' || item.state === 'READY' || item.state === 'RUNNING') && <div className="work-actions">
            {(review || question) && <button disabled={stopped || saving || (question && !answer.trim())}
                onClick={() => act(question ? 'ANSWER' : 'APPROVE')}>{operation ? '确认本次操作' : canSend ? '授权本次发送' : '交给目标会话处理'}</button>}
            <button disabled={saving} onClick={() => act('CANCEL')}>撤回指令</button>
        </div>}
        {error && <p role="alert">{error}</p>}
    </article>;
}

export function noticeState(state: string | null, kind?: string | null) {
    if (state === 'ACCEPTED') {
        if (kind === 'FAVORITE') return '已收藏到微信';
        if (kind === 'MARK_READ') return '已标记为已读';
        if (kind === 'RECALL') return '已提交撤回请求';
    }
    return state && Object.hasOwn(status,state) ? status[state as keyof typeof status] : '对外操作';
}

export function NoticeDetail({id, onChanged, pending, onChat}: {
    pending?: boolean; id: string; onChanged: () => void; onChat: (id: string, message?: string | null) => void;
}) {
    const {data, refresh, error} = usePrivatePolling<Notice>('/channel/notices/' + id, true, 3000);
    if (error) return <p role="alert">{error}</p>;
    return data ? <>
        {data.sourceMessage && <div className="activity-links"><button type="button"
            onClick={() => onChat(data.mainId, data.sourceMessage)}>打开原对话</button></div>}
        <NoticeCard pending={pending} key={data.version} item={data} refresh={() => {refresh(); onChanged();}}/>
    </> : null;
}

export function useNotices(conversationId: string, enabled: boolean, open: (id: string) => void) {
    const {data = [], refresh, error} = usePrivatePolling<Notice[]>('/channel/notices?main=' + conversationId, enabled, 2000);
    const pending = [];
    const byTurn = new Map<string, Notice[]>();
    for (const item of data) {
        if (!enabled || error || item.mainId !== conversationId) continue;
        if (item.state === 'QUESTION' || (item.state === 'REVIEW' && !JSON.parse(item.composition).auto)) {
            pending.push(item);
            continue;
        }
        const group = byTurn.get(item.sourceTurn) ?? [];
        group.push(item);
        byTurn.set(item.sourceTurn, group);
    }
    return {
        prompts: (pending.length > 0 || error) && <section className="work-items" aria-label="对外操作">
            {error && <p role="alert">{error}</p>}
            {pending.map(item => <NoticeCard key={item.id + '-' + item.version} item={item} refresh={refresh}/>)}
        </section>,
        receipts: (turn: string) => byTurn.get(turn)?.map(item => {
            const processing = ['REVIEW', 'READY', 'RUNNING', 'DISPATCHED'].includes(item.state);
            return <button type="button" key={item.id} className="notice-receipt" data-notice={item.id}
                onClick={() => open(item.id)}>
                <span>{item.label} · {item.title}</span>
                <span>{noticeSummary(item)}</span>
                <span>{processing ? '查看进度' : '查看回执'} ›</span>
            </button>;
        }),
    };
}
