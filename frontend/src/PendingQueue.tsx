import {useState} from 'react';
import type {QueueItem, Turn} from './api';
import {effortLabel} from './Reasoning';

export type QueueRequest = (path: string, body: unknown, onSuccess: () => void, onConflict: () => void) => void;
type Props = {queue: QueueItem[]; busy: boolean; request: QueueRequest} & (
    {work: true; disabled: boolean; target?: string | null} |
    {work?: false; running?: Turn; turns: ReadonlyMap<string, Turn>}
);

export function PendingQueue(props: Props) {
    const [editing, setEditing] = useState<QueueItem | null>(null);
    const {queue, busy, work, request} = props;
    if (!queue.length) return null;
    const disabled = work ? props.disabled : busy;
    const title = work ? '事项待发队列' : '待发送队列';
    const target = work ? props.target : props.running?.id;

    function change(row: QueueItem, action: 'EDIT' | 'UP' | 'DOWN' | 'REMOVE' | 'STEER', neighborId?: string) {
        request(`queue/${row.messageId}`, {
            action, version: row.version, neighborId, text: action === 'EDIT' ? row.text : undefined,
            targetTurnId: action === 'STEER' ? target : undefined,
        }, () => {
            if (editing?.messageId === row.messageId) setEditing(null);
        }, () => setEditing(null));
    }

    return <section className="pending-queue" aria-label={title}>
        {work ? <h3>{title}</h3> : <h2>{title}</h2>}
        <ol>{queue.map((row, index) => {
            const info = <span className="muted">{row.model} · {effortLabel(row.reasoningEffort)}</span>;
            const steer = target && <button type="button" onClick={() => change(row, 'STEER')}
                disabled={disabled || (!work && props.turns.get(row.turnId)?.webSearch !== props.running?.webSearch)}
                title={work ? '沿用正在运行轮次的档位' : `沿用当前轮的 ${props.running?.model} · ${effortLabel(props.running?.reasoningEffort)}`}>
                转为当轮改向</button>;
            return <li key={row.messageId} data-work-queue={work ? row.messageId : undefined} data-queue-message-id={work ? undefined : row.messageId}>
                {editing?.messageId === row.messageId ? <>
                    <textarea aria-label={work ? '编辑事项排队消息' : '编辑排队消息'} value={editing.text} rows={2}
                        maxLength={work ? 6000 : 20000} disabled={work && disabled}
                        onChange={event => setEditing({...editing, text: event.target.value})}/>
                    <div className="queue-actions">
                        <button type="button" disabled={disabled || !editing.text.trim()} onClick={() => change(editing, 'EDIT')}>保存</button>
                        <button type="button" disabled={work && busy} onClick={() => setEditing(null)}>取消编辑</button>
                    </div>
                </> : <>
                    <div className="message-text">{row.text}</div>
                    {work && info}
                    <div className="queue-actions">
                        {!work && info}{!work && steer}
                        <button type="button" disabled={disabled} onClick={() => setEditing(row)}>编辑</button>
                        <button type="button" disabled={disabled || index === 0} onClick={() => change(row, 'UP', queue[index - 1]?.messageId)}>上移</button>
                        <button type="button" disabled={disabled || index === queue.length - 1} onClick={() => change(row, 'DOWN', queue[index + 1]?.messageId)}>下移</button>
                        {work && steer}
                        <button type="button" disabled={disabled} onClick={() => change(row, 'REMOVE')}>{work ? '撤回排队' : '撤回'}</button>
                    </div>
                </>}
            </li>;
        })}</ol>
    </section>;
}
