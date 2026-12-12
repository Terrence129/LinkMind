import {useId, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {EffortPicker, effortLabel, ReasoningDetails} from './Reasoning';
import type {AvailableModel, QueueItem, WorkAction, WorkCommand, WorkItem} from './api';
import {usePolling} from './usePolling';
import {Icon} from './WorkspaceControls';

export function workStateLabel(item: WorkItem) {
    if (item.reading && !item.reading.current) return '来源已失效';
    if (item.state === 'COMPLETED') return '已交付';
    if (item.state === 'PAUSED') return '已暂停';
    if (item.state === 'WITHDRAWN') return '已撤回';
    if (item.reading?.awaitingReview) return '等待应用操作确认';
    if (item.state === 'WAITING' && item.wakeAt && !item.question)
        return '将在 ' + new Date(item.wakeAt).toLocaleString('zh-CN', {hour12: false}) + ' 继续';
    if (item.state === 'WAITING') return item.question ? '等你答复' : '等待后续事件';
    if (item.turnState === 'RUNNING') {
        if (item.receipts.some(receipt => receipt.turnId === item.activeTurnId && receipt.state === 'DISPATCHED')) return '正在执行工具';
        if (item.reasoning?.some(part => part.turnId === item.activeTurnId && !part.outcome)) return '正在思考';
        return item.activity?.some(entry => entry.turnId === item.activeTurnId) ? '正在生成' : '等待模型';
    }
    if (item.turnState === 'QUEUED') return '已接单 · 排队中';
    if (item.reason === 'WORK_REPORT_MISSING') return '执行已结束，尚未提交结果';
    if (item.reason === 'MODEL_STEER_UNCERTAIN') return '改向送达待核对';
    if (item.reason === 'OUTPUT_TRUNCATED') return '达到输出上限，可调低强度后继续';
    return '处理未完成';
}

const deliveryLabel = {QUESTION: '待你决定', RESULT: '交付结果', REPLY: '你的答复', HAND_BACK: '已交回主助手'};

const inputLabel = {APPLIED: '已纳入模型请求', QUEUED: '排队中', NOT_APPLIED: '本轮未采用', RECEIVED: '已收到 · 等待当前事项处理'};

function readCommand(key: string): WorkCommand | null {
    try {
        return JSON.parse(sessionStorage.getItem(key) ?? 'null');
    } catch {
        return null;
    }
}

export function WorkCard({item, model, update, openActivity}: {
    item: WorkItem; model?: AvailableModel; update: (item: WorkItem) => void; openActivity?: (workId: string) => void;
}) {
    const storage = `linkmind.work.control.${item.id}`;
    const answerId = useId();
    const [command, setCommand] = useState(() => readCommand(storage));
    const [draft, setDraft] = useState(() => command?.text ?? '');
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const [editing, setEditing] = useState<{item: QueueItem; text: string} | null>(null);
    const running = useRef(false);
    const pending = useRef<{version: number; text: string; operationId: string} | undefined>(undefined);
    const paused = item.state === 'PAUSED';
    const canWithdraw = ['WAITING', 'ACTIVE', 'PAUSED'].includes(item.state);
    const canRecover = item.state === 'ACTIVE' && ['FAILED', 'INTERRUPTED', 'COMPLETED'].includes(item.turnState);
    const disabled = busy || command !== null;
    const hasDraft = Boolean(draft.trim());
    const queue = item.queue ?? [];
    const inputs = (item.inputs ?? []).filter(input => !queue.some(row => row.turnId === input.turnId));

    function postWork(path: string, payload: unknown) {
        return post<WorkItem>(`/work/${item.id}/${path}`, payload);
    }

    async function pause(input: WorkCommand): Promise<WorkItem> {
        try {
            return await postWork('control', input);
        } catch (failure) {
            if (!(failure instanceof ApiError) || failure.status !== 409) throw failure;
            // A worker can publish a question or result between the last poll and the click.
            const current = await api<WorkItem>(`/work/${item.id}`);
            if (current.state === 'PAUSED') return current;
            if (!['ACTIVE', 'WAITING'].includes(current.state)) throw failure;
            const retry = {...input, version: current.version};
            sessionStorage.setItem(storage, JSON.stringify(retry));
            setCommand(retry);
            return postWork('control', retry);
        }
    }

    async function request(path: string, payload: unknown, onSuccess: () => void) {
        if (running.current) return;
        running.current = true;
        setBusy(true);
        setError('');
        try {
            const pauseInput = path === 'control' && (payload as WorkCommand).action === 'PAUSE';
            const result = pauseInput ? await pause(payload as WorkCommand) : await postWork(path, payload);
            update(result);
            onSuccess();
        } catch (failure) {
            if (path === 'control' && failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(storage);
                setCommand(null);
            }
            if (path.startsWith('queue/') && failure instanceof ApiError && failure.status === 409) setEditing(null);
            setError(errorMessage(failure));
        } finally {
            running.current = false;
            setBusy(false);
        }
    }

    function control(action?: WorkAction) {
        if (!action && !command) return;
        if (running.current) return;
        const input = command ?? {
            operationId: crypto.randomUUID(), version: item.version, action: action!,
            text: action !== 'PAUSE' && hasDraft ? draft : undefined,
            targetTurnId: action === 'INTERRUPT_AND_SEND' ? item.activeTurnId ?? undefined : undefined,
        };
        sessionStorage.setItem(storage, JSON.stringify(input));
        setCommand(input);
        void request('control', input, () => {
            sessionStorage.removeItem(storage);
            setCommand(null);
            if (input.text !== undefined) setDraft('');
        });
    }

    function reply(event: FormEvent) {
        event.preventDefault();
        if (!hasDraft || disabled) return;
        if (!item.question || paused) {
            control(paused ? 'RESUME' : 'STEER');
            return;
        }
        const input = pending.current?.text === draft ? pending.current
            : {version: item.version, text: draft, operationId: crypto.randomUUID()};
        pending.current = input;
        void request('reply', input, () => {
            pending.current = undefined;
            setDraft('');
        });
    }

    function changeQueue(row: QueueItem, action: 'EDIT' | 'UP' | 'DOWN' | 'REMOVE' | 'STEER', neighborId?: string) {
        void request(`queue/${row.messageId}`, {
            action, version: row.version, neighborId, text: action === 'EDIT' ? editing?.text : undefined,
            targetTurnId: action === 'STEER' ? item.activeTurnId : undefined,
        }, () => {
            if (editing?.item.messageId === row.messageId) setEditing(null);
        });
    }

    return <article className="work-item" data-work-id={item.id} data-work-version={item.version}>
        <header><strong>{item.title}</strong><span className="muted" data-work-state={item.state} role="status">{workStateLabel(item)}</span></header>
        {item.reading && <p className="muted" data-reading-progress>
            {new Date(item.reading.from).toLocaleString('zh-CN')} 至 {new Date(item.reading.until).toLocaleString('zh-CN')}
            {' · '}{item.reading.finished ? '扫描结束' : '已获取'} {item.reading.messages} 条 · {item.reading.batches} 批
            {item.reading.partial && ' · 存在记录缺口'} · 仅本次读取
        </p>}
        {openActivity && <button type="button" className="work-activity-link" onClick={() => openActivity(item.id)}>在活动中查看<Icon name="chevron"/></button>}
        <ReasoningDetails parts={item.reasoning ?? []}/>
        {item.deliveries.map(delivery => <div key={delivery.id} className="work-delivery" data-work-delivery={delivery.kind}
            data-delivery-id={delivery.id}>
            <span className="muted">{deliveryLabel[delivery.kind]}</span>
            <div className="message-text">{delivery.text}</div>
        </div>)}
        {!!item.activity?.length && <details className="work-activity">
            <summary>查看执行进展</summary>
            {[...item.activity].reverse().map(entry => <div key={entry.id} className="message-text" data-work-activity-turn={entry.turnId}>
                {entry.text}
            </div>)}
        </details>}
        {item.receipts.filter(receipt => ['DISPATCHED', 'SUCCEEDED', 'UNKNOWN'].includes(receipt.state)).map(receipt =>
            <p key={receipt.operationId} className="muted" data-work-operation={receipt.operationId}>
                {receipt.state === 'DISPATCHED' ? '正在执行工具' : receipt.state === 'SUCCEEDED' ? '已取得回执' : '结果待核对'}
                {receipt.receipt?.rooms?.map(room => ` · ${room.name}（${room.seats} 座）`).join('')}
            </p>)}
        {!!inputs.length && <details className="work-activity" open={inputs.some(input => input.status === 'RECEIVED') || undefined}>
            <summary>事项指令</summary>
            {[...inputs].reverse().map(input => <div key={input.sourceId} data-work-input={input.sourceId} data-input-status={input.status}>
                <div className="message-text">{input.text}</div>
                <span className="muted">{inputLabel[input.status]}</span>
            </div>)}
        </details>}
        {queue.length > 0 && <section className="pending-queue" aria-label="事项待发队列">
            <h3>事项待发队列</h3>
            <ol>{queue.map((row, index) => <li key={row.messageId} data-work-queue={row.messageId}>
                {editing?.item.messageId === row.messageId ? <>
                    <textarea aria-label="编辑事项排队消息" value={editing.text} maxLength={6000} rows={2}
                        onChange={event => setEditing({...editing, text: event.target.value})} disabled={disabled}/>
                    <div className="queue-actions">
                        <button type="button" disabled={disabled || !editing.text.trim()}
                            onClick={() => changeQueue(editing.item, 'EDIT')}>保存</button>
                        <button type="button" disabled={busy} onClick={() => setEditing(null)}>取消编辑</button>
                    </div>
                </> : <>
                    <div className="message-text">{row.text}</div>
                    <span className="muted">{row.model} · {effortLabel(row.reasoningEffort)}</span>
                    <div className="queue-actions">
                        <button type="button" disabled={disabled} onClick={() => setEditing({item: row, text: row.text})}>编辑</button>
                        <button type="button" disabled={disabled || index === 0}
                            onClick={() => changeQueue(row, 'UP', queue[index - 1]?.messageId)}>上移</button>
                        <button type="button" disabled={disabled || index === queue.length - 1}
                            onClick={() => changeQueue(row, 'DOWN', queue[index + 1]?.messageId)}>下移</button>
                        {item.activeTurnId && <button type="button" disabled={disabled} title="沿用正在运行轮次的档位"
                            onClick={() => changeQueue(row, 'STEER')}>转为当轮改向</button>}
                        <button type="button" disabled={disabled} onClick={() => changeQueue(row, 'REMOVE')}>撤回排队</button>
                    </div>
                </>}
            </li>)}</ol>
        </section>}
        {item.state !== 'WITHDRAWN' && <form onSubmit={reply}>
            <label htmlFor={answerId}>{item.question && !paused ? '答复事项' : '补充事项要求'}</label>
            <textarea id={answerId} rows={2} value={draft} maxLength={6000}
                onChange={event => setDraft(event.target.value)} disabled={disabled}/>
            <div className="work-actions">
                {canWithdraw && <EffortPicker label="下一轮思考强度" options={model?.reasoningEfforts ?? []}
                    value={item.reasoningEffort} disabled={disabled}
                    change={value => void request('reasoning', {version: item.version, reasoningEffort: value || null}, () => {})}/>}
                {paused
                    ? <button type="button" disabled={disabled} onClick={() => control('RESUME')}>继续事项</button>
                    : <button type="submit" disabled={disabled || !hasDraft}>
                        {item.question ? '提交答复' : item.activeTurnId ? '当轮改向' : '发送要求'}
                    </button>}
                {canWithdraw && <button type="button" disabled={disabled || !hasDraft} onClick={() => control('QUEUE')}>排队发送</button>}
                {item.activeTurnId && <button type="button" disabled={disabled || !hasDraft}
                    onClick={() => control('INTERRUPT_AND_SEND')}>打断后发送</button>}
            </div>
        </form>}
        {draft && item.state === 'WITHDRAWN' && <details><summary>保留的答复草稿</summary><p>{draft}</p></details>}
        {error && <p role="alert">{error}</p>}
        {command && <div className="work-actions" role="status">
            {busy ? '正在确认事项操作…' : <button type="button" onClick={() => control()}>重试事项操作</button>}
        </div>}
        {canWithdraw && <div className="work-actions">
            {!paused && <button type="button" disabled={disabled} onClick={() => control('PAUSE')}>暂停事项</button>}
            {canRecover && <button type="button" disabled={disabled}
                onClick={() => void request('resume', {version: item.version}, () => {})}>继续事项</button>}
            <button type="button" disabled={disabled}
                onClick={() => void request('withdraw', {version: item.version}, () => {})}>撤回事项</button>
        </div>}
    </article>;
}

export function WorkItems({conversationId, models, openActivity}: {
    conversationId: string; models: AvailableModel[]; openActivity: (workId: string) => void;
}) {
    const {data: items = [], setData: setItems, error} = usePolling<WorkItem[]>(`/conversations/${conversationId}/work`, true, 1000);

    function update(item: WorkItem) {
        setItems(previous => previous?.map(current => current.id === item.id && current.version <= item.version ? item : current));
    }

    if (!items.length && !error) return null;
    return <section className="work-items" aria-label="委托事项">
        <h2>委托事项</h2>
        {error && <p role="status">{error}，正在重新读取事项。</p>}
        {items.map(item => <WorkCard key={item.id} item={item}
            model={models.find(model => model.provider === item.provider && model.model === item.model)}
            update={update} openActivity={openActivity}/>)}
    </section>;
}
