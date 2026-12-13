import {useState} from 'react';
import {errorMessage, post} from './api';
import {usePolling} from './usePolling';

const status = {
    REVIEW: '待你核对', QUESTION: '等你答复', RUNNING: '目标会话正在处理', READY: '等待派发',
    DISPATCHED: '已提交，等待回执', UNKNOWN: '结果待核对，不会自动重发', ACCEPTED: '平台已接受，未核实对方实收',
    FAILED: '未完成，请检查后重新发起', CANCELLED: '已取消或授权已变化', DRAFT: '私人草稿 · 未发送',
    ASSESS: '评估完成 · 未发送', SKIPPED: '已决定不发送',
};
const modes = {SEND: '结合目标会话转述并发送', EXACT: '逐字发送', DRAFT: '仅拟稿', ASSESS: '仅评估'};
const operations: Record<string,string> = {FORWARD: '逐条转发', COMBINE: '合并转发', RECALL: '撤回消息',
    MARK_READ: '标记微信已读', FAVORITE: '收藏到微信', SHARE: '分享链接', CONTACT: '分享联系人', IMAGE: '发送图片', FILE: '发送文件',
    VIDEO: '发送视频', VOICE: '发送语音', STICKER: '发送表情'};
type Source = {id: string; author: string; preview: string};
type Evidence = {detail?: string; statusCode?: number; checkCode?: number; httpStatus?: number; localRead?: boolean; phoneReceipt?: boolean; partial?: boolean; remoteOutcome?: string;
    items?: {index: number; state: string; serverId?: string; sourceMessageIds: string[]; errorCode?: string}[]};
type Composition = Partial<Source> & {auto?: boolean; evidence?: Evidence; kind?: string; replyTo?: string; mentions?: string[]; sources?: Source[];
    sourceThread?: string; title?: string; value?: string; fileName?: string; byteLength?: number; sha256?: string};
type Notice = {
    label: string; composition: string; kind: string; failureReason?: string;
    id: string; version: number; title: string; threadId: string; mode: keyof typeof modes;
    material: string; output?: string; state: keyof typeof status; serverId?: string; sendId?: string;
};

function NoticeCard({item, refresh}: {item: Notice; refresh: () => void}) {
    const [answer, setAnswer] = useState('');
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const details: Composition = JSON.parse(item.composition);
    const evidence = details.evidence;
    const operation = details.kind && operations[details.kind];
    const automatic = item.state === 'REVIEW' && details.auto;
    const review = item.state === 'REVIEW' && !automatic;
    const question = item.state === 'QUESTION';
    const canSend = item.mode === 'SEND' || item.mode === 'EXACT';
    async function act(action: 'APPROVE' | 'CANCEL' | 'ANSWER') {
        setSaving(true);
        setError('');
        try {
            await post('/channel/notices/' + item.id, {version: item.version, action, answer: action === 'ANSWER' ? answer : null});
            refresh();
        } catch (e) { setError(errorMessage(e)); refresh(); }
        finally { setSaving(false); }
    }
    return <article className="work-item" data-notice={item.id}>
        <header><strong>{item.label} · {item.title}</strong><span role="status">{automatic ? '等待直接执行' : item.state === 'ACCEPTED' && details.kind === 'FAVORITE'
            ? '已收藏到微信' : item.state === 'ACCEPTED' && (details.kind === 'MARK_READ' || details.kind === 'RECALL')
                ? '平台已接受操作' : status[item.state]}</span></header>
        <div className="muted">{operation || modes[item.mode]} · {item.kind === 'group' ? '群聊' : '私聊'} ID {item.threadId}</div>
        {details.replyTo && <div className="work-delivery message-text">引用 {details.author} · {details.replyTo}{'\n'}{details.preview}</div>}
        {details.mentions?.length && <div className="message-text">提醒 {details.mentions.map(id => id === '*' ? '所有人' : '@' + id).join('、')}</div>}
        {details.sources?.map(source => <div className="work-delivery message-text" key={source.id}>
            {details.sourceThread} · {source.author} · {source.id}{'\n'}{source.preview}</div>)}
        {operation ? <div className="message-text">{details.title || details.fileName} {details.value}</div>
            : <div className="message-text">{item.material}</div>}
        {details.sha256 && <details><summary>附件 · {details.byteLength} 字节</summary>
            <div className="message-text">SHA-256 {details.sha256}</div></details>}
        {item.failureReason && <div className="muted">未执行 · {item.failureReason}</div>}
        {item.output && !operation && <div className="work-delivery"><div className="message-text">{item.output}</div></div>}
        {(review || question) && <p className="muted">只提供允许目标会话使用的信息。{operation ? '确认后将执行上述操作。' : canSend
            ? '确认后，助手可按上述要求向此会话发送一次。' : '结果仅你可见。'}</p>}
        {question && <textarea aria-label="本次通知的公开答复" maxLength={2000} value={answer}
            onChange={e => setAnswer(e.target.value)} placeholder="仅用于这次通知的决定"/>}
        {evidence?.localRead && <p className="muted">本地已读 · {evidence.phoneReceipt ? '手机回执已发送' : '手机回执未确认'}</p>}
        {evidence?.partial && <p role="status">{details.kind==='VOICE'?'只核实了部分语音，请逐段核对。':'部分转发已被接受，请逐条核对。'}不会自动重发。</p>}
        {evidence?.items?.map(step => <div className="message-text" key={step.index}>
            {details.kind==='VOICE' ? '第 '+(step.index+1)+' 段 · '+(step.serverId?'平台已接受':'待核对')
                : step.sourceMessageIds?.join('、')+' · '+step.state} {step.serverId} {step.errorCode}
        </div>)}
        {evidence?.detail && <p role="status">{evidence.detail}</p>}
        {evidence?.statusCode != null && <div className="muted">平台状态码 {evidence.statusCode}</div>}
        {evidence?.checkCode != null && <div className="muted">平台检查码 {evidence.checkCode}</div>}
        {evidence?.httpStatus != null && <div className="muted">接口状态码 {evidence.httpStatus}</div>}
        {item.sendId && <details><summary>发送凭证</summary>
            <div className="message-text">发送编号 {item.sendId}</div>
            {item.serverId && <div className="message-text">平台消息编号 {item.serverId}</div>}
        </details>}
        {(review || automatic || question || item.state === 'READY' || item.state === 'RUNNING') && <div className="work-actions">
            {(review || question) && <button disabled={saving || (question && !answer.trim())}
                onClick={() => act(question ? 'ANSWER' : 'APPROVE')}>{operation ? '确认本次操作' : canSend ? '授权本次发送' : '交给目标会话处理'}</button>}
            <button disabled={saving} onClick={() => act('CANCEL')}>撤回指令</button>
        </div>}
        {error && <p role="alert">{error}</p>}
    </article>;
}

export function noticeState(state: string | null) {
    return state && Object.hasOwn(status,state) ? status[state as keyof typeof status] : '对外操作';
}

export function NoticeDetail({id, onChanged}: {id: string; onChanged: () => void}) {
    const {data, refresh, error} = usePolling<Notice>('/channel/notices/' + id, true, 3000);
    if (error) return <p role="alert">{error}</p>;
    return data ? <NoticeCard key={data.version} item={data} refresh={() => {refresh(); onChanged();}}/> : null;
}

export function Notices({main}: {main: string}) {
    const {data = [], refresh, error} = usePolling<Notice[]>('/channel/notices?main=' + main, true, 2000);
    if (!data.length && !error) return null;
    const current = data.filter(n => ['REVIEW','QUESTION','READY','RUNNING','UNKNOWN','DISPATCHED'].includes(n.state));
    const previous = data.filter(n => !current.includes(n));
    const card = (n: Notice) => <NoticeCard key={n.id + '-' + n.version} item={n} refresh={refresh}/>;
    return <section className="work-items" aria-label="对外操作">
        {error && <p role="alert">{error}</p>}
        {current.map(card)}
        {previous.slice(0,1).map(card)}
        {previous.length > 1 && <details><summary>更早的对外操作</summary>{previous.slice(1).map(card)}</details>}
    </section>;
}
