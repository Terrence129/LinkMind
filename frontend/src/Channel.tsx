import {useRef, useState} from 'react';
import {errorMessage, post} from './api';

export type Grants = {connection: string; version: number; archiveRead: boolean; receiveReplies: boolean;
    canInitiate: boolean; mediaRead: boolean; directSend: boolean; recordMemory: boolean};
export type ResourceAccess = {id: string; history: boolean; observeAll: boolean; observeMemory: boolean; explore?: boolean; ownerRequests: boolean; naturalReplies: boolean};
export type ChannelThread = {id: string; title: string; kind: 'direct' | 'group'; guidance: string; guidanceRevision: number; ownerLinked: boolean};
export type ChannelReplies = {connection: string; revision: number; provider: string; model: string;
    effort: string | null; search: boolean; participantSearch: boolean};
export type ChannelStatus = {application?: string; label: string; replies: ChannelReplies | null; status: string; enabled: boolean; directoryStatus: 'LOADING' | 'READY' | 'PARTIAL' | 'UNAVAILABLE' | 'UNCONFIGURED';
    permissions: Grants | null; overrides: ResourceAccess[]; account: string | null; ownerSubject: string | null; questionMode?: 'AUTO' | 'PREFER' | 'MUTE' | null; threads: ChannelThread[]};
export type ChannelRecord = {id: string; turn: string; text: string; decision: string | null; decisionText: string | null;
    noticeKind?: string | null; sendDetail?: string | null; reason?: string | null; retries?: number; voiceVerified?: number | null; voiceTotal?: number | null; sendState: string | null; turnState: string; canAnswer: boolean; receivedAt: string; application: string; label: string;
    threadId: string; threadTitle: string; threadKind: ChannelThread['kind']; workId: string | null; workTitle: string | null};

const receipts: Record<string, string> = {
    QUEUED: '待发送', DISPATCHED: '已提交，等待回执', ACCEPTED: '已发送',
    FAILED: '发送失败', UNKNOWN: '发送结果未知', CANCELLED: '已取消',
};

export function channelRecordStatus(item: ChannelRecord) {
    const status = deliveryStatus(item);
    if (!item.voiceTotal) return status;
    return status + ' · 语音已核实 ' + (item.voiceVerified ?? 0) + '/' + item.voiceTotal + ' 段';
}

function deliveryStatus(item: ChannelRecord) {
    if (item.decision === 'ASK') return item.canAnswer ? '等待你的答复' : '请示已失效';
    if (item.decision === 'PRIVATE') {
        if (item.sendState) return '仅回本人私聊 · ' + (receipts[item.sendState] ?? '等待核对');
        return ['FAILED','INTERRUPTED','CANCELLED'].includes(item.turnState) ? '私下处理未完成' : '已转交私人助手';
    }
    if (item.sendState && ['FAILED', 'INTERRUPTED'].includes(item.turnState)) {
        const status = item.turnState === 'INTERRUPTED' ? '任务中断' : '任务未完成';
        const delivery = item.sendState === 'ACCEPTED' ? '提示消息已发送'
            : '进度通知' + (receipts[item.sendState] ?? '等待核对');
        return status + ' · ' + delivery;
    }
    if (item.decision === 'OWNER' && item.sendState) return '回复原群 · ' + (receipts[item.sendState] ?? '等待核对');
    if (item.sendState) return receipts[item.sendState] ?? '等待核对';
    if (item.decision === 'OBSERVE') return '仅记录来件';
    if (item.decision === 'ACK') return '本条不回复，可继续接话';
    if (item.decision === 'IGNORE') return item.turnState === 'FAILED' ? '未获得有效回复决定，未发送' : '已略过';
    if (item.turnState === 'QUEUED') return '排队中';
    if (item.turnState === 'RUNNING') return '正在处理';
    if (item.turnState === 'CANCELLED') return '已取消';
    if (item.turnState === 'FAILED' || item.turnState === 'INTERRUPTED') return '处理未完成';
    return '未生成发送动作';
}

export function DirectoryStatus({status, thread}: {status: ChannelStatus; thread?: ChannelThread}) {
    if (status.directoryStatus === 'LOADING') return <p role="status">正在同步应用会话…</p>;
    if (status.directoryStatus === 'PARTIAL') return <p role="status">应用目录同步不完整，保留已知会话。</p>;
    if (status.directoryStatus === 'UNAVAILABLE') return <p role="status">{thread
        ? '应用目录暂时无法同步，正在显示上次记录。'
        : '应用目录暂时无法同步，请确认对应账号已登录。'}</p>;
    if (status.directoryStatus === 'READY' && !thread) return <p>当前账号没有可用的好友私聊或群聊。</p>;
    return null;
}

export function ChannelQuestion({item, onAnswered}: {item: ChannelRecord; onAnswered: () => void}) {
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
            await post('/channel/questions/' + encodeURIComponent(item.id), {turn: item.turn, text: answer});
            onAnswered();
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            mutation.current = false;
            setSending(false);
        }
    }

    return <form onSubmit={event => { event.preventDefault(); void respond(); }}>
        <label>答复助手，可用于本次对外回复
            <textarea rows={2} maxLength={2000} value={answer} onChange={event => setAnswer(event.target.value)}/>
        </label>
        <button type="submit" disabled={!answer.trim() || sending}>{sending ? '正在提交…' : '提交答复'}</button>
        {error && <p role="alert">{error}</p>}
    </form>;
}

const day = new Intl.DateTimeFormat('zh-CN', {month: 'numeric', day: 'numeric'});
const time = new Intl.DateTimeFormat('zh-CN', {hour: '2-digit', minute: '2-digit', hour12: false});

export function ChannelTime({iso, full = false}: {iso?: string; full?: boolean}) {
    if (!iso || !Number.isFinite(Date.parse(iso))) return null;
    const date = new Date(iso);
    const today = date.toDateString() === new Date().toDateString();
    const label = today ? time.format(date) : full ? date.toLocaleString('zh-CN', {dateStyle: 'medium', timeStyle: 'short'}) : day.format(date);
    return <time dateTime={iso} title={date.toLocaleString('zh-CN')}>{label}</time>;
}
