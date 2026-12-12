import {useState} from 'react';
import {errorMessage, post} from './api';
import {usePolling} from './usePolling';

const status = {
    REVIEW: '待你核对', QUESTION: '等你答复', RUNNING: '群会话正在处理', READY: '等待派发',
    DISPATCHED: '已提交，等待回执', UNKNOWN: '结果待核对，不会自动重发', ACCEPTED: '平台已接受，未核实群成员实收',
    FAILED: '未完成，请检查后重新发起', CANCELLED: '已取消或授权已变化', DRAFT: '私人草稿 · 未发送',
    ASSESS: '评估完成 · 未发送', SKIPPED: '已决定不发送',
};
const modes = {SEND: '结合群聊转述并发送', EXACT: '逐字发送', DRAFT: '仅拟稿', ASSESS: '仅评估'};
type Notice = {
    id: string; version: number; title: string; threadId: string; mode: keyof typeof modes;
    material: string; output?: string; state: keyof typeof status; serverId?: string; sendId?: string;
};

function NoticeCard({item, refresh}: {item: Notice; refresh: () => void}) {
    const [answer, setAnswer] = useState('');
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const review = item.state === 'REVIEW';
    const question = item.state === 'QUESTION';
    const canSend = item.mode === 'SEND' || item.mode === 'EXACT';
    async function act(action: 'APPROVE' | 'CANCEL' | 'ANSWER') {
        setSaving(true);
        setError('');
        try {
            await post('/wechat/notices/' + item.id, {version: item.version, action, answer: action === 'ANSWER' ? answer : null});
            refresh();
        } catch (e) { setError(errorMessage(e)); refresh(); }
        finally { setSaving(false); }
    }
    return <article className="work-item" data-notice={item.id}>
        <header><strong>微信 · {item.title}</strong><span role="status">{status[item.state]}</span></header>
        <div className="muted">{modes[item.mode]} · 群 ID {item.threadId}</div>
        <div className="message-text">{item.material}</div>
        {item.output && <div className="work-delivery"><div className="message-text">{item.output}</div></div>}
        {(review || question) && <p className="muted">只提供允许群会话使用的信息。{canSend
            ? '确认后，助手可按上述要求向这个群发送一次。' : '结果仅你可见。'}</p>}
        {question && <textarea aria-label="本次通知的公开答复" maxLength={2000} value={answer}
            onChange={e => setAnswer(e.target.value)} placeholder="仅用于这次通知的决定"/>}
        {item.sendId && <details><summary>平台回执</summary><div className="message-text">{item.sendId} {item.serverId}</div></details>}
        {(review || question || item.state === 'READY' || item.state === 'RUNNING') && <div className="work-actions">
            {(review || question) && <button disabled={saving || (question && !answer.trim())}
                onClick={() => act(question ? 'ANSWER' : 'APPROVE')}>{canSend ? '授权本次发送' : '交给群会话处理'}</button>}
            <button disabled={saving} onClick={() => act('CANCEL')}>撤回指令</button>
        </div>}
        {error && <p role="alert">{error}</p>}
    </article>;
}

export function noticeState(state: string | null) {
    return state && Object.hasOwn(status,state) ? status[state as keyof typeof status] : '群通知';
}

export function NoticeDetail({id, onChanged}: {id: string; onChanged: () => void}) {
    const {data, refresh, error} = usePolling<Notice>('/wechat/notices/' + id, true, 3000);
    if (error) return <p role="alert">{error}</p>;
    return data ? <NoticeCard key={data.version} item={data} refresh={() => {refresh(); onChanged();}}/> : null;
}

export function Notices({main}: {main: string}) {
    const {data = [], refresh, error} = usePolling<Notice[]>('/wechat/notices?main=' + main, true, 2000);
    if (!data.length && !error) return null;
    const current = data.filter(n => ['REVIEW','QUESTION','READY','RUNNING','UNKNOWN','DISPATCHED'].includes(n.state));
    const previous = data.filter(n => !current.includes(n));
    const card = (n: Notice) => <NoticeCard key={n.id + '-' + n.version} item={n} refresh={refresh}/>;
    return <section className="work-items" aria-label="微信通知">
        {error && <p role="alert">{error}</p>}
        {current.map(card)}
        {previous.slice(0,1).map(card)}
        {previous.length > 1 && <details><summary>更早的微信通知</summary>{previous.slice(1).map(card)}</details>}
    </section>;
}
