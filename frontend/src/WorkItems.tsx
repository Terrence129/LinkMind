import {lazy, Suspense, useContext, useId, useLayoutEffect, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {EffortPicker, ReasoningDetails, visibleReasoning} from './Reasoning';
import type {AvailableModel, WorkAction, WorkCommand, WorkItem, WorkTarget} from './api';
import {usePrivatePolling} from './usePolling';
import {RefreshSearch} from './HistorySearch';
import {Icon} from './WorkspaceControls';
import {PendingQueue} from './PendingQueue';
import {localTime, ObservationSettings, RunHistory, ScheduleControls} from './WorkSchedules';
import {AssistantStopped} from './AssistantSettings';
import {MessageBody} from './WebSearch';
import {formatDateTime} from './dateTime';
import {validLink} from './results/schema';
import {useResultSession, type ResultSession} from './results/session';

const MessageResult = lazy(() => import('./results/MessageResult'));

export function workStateLabel(item: WorkItem) {
    if (item.reading && !item.reading.current) return '来源已失效';
    if (item.state === 'COMPLETED') return '已结束';
    if (item.state === 'PAUSED') return '已暂停';
    if (item.state === 'WITHDRAWN') return '已撤回';
    if (item.scope && !item.scope.current) return '待授权';
    if (item.schedule && item.state === 'WAITING')
        return item.question ? '待你决定' : item.schedule.paused ? '定时已暂停' : '等待触发';
    if (item.observation) return '只读观察中';
    if (item.reading?.awaitingReview) return '等待应用操作确认';
    if (item.state === 'WAITING' && item.wakeAt && !item.question)
        return '将在 ' + formatDateTime(item.wakeAt) + ' 继续';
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

const deliveryLabel = {QUESTION: '待你决定', RESULT: '交付结果', REPLY: '你的答复', HAND_BACK: '已交回原对话'};

const inputLabel = {APPLIED: '已纳入模型请求', QUEUED: '排队中', NOT_APPLIED: '本轮未采用', RECEIVED: '已收到 · 等待当前事项处理'};

function readCommand(key: string): WorkCommand | null {
    try {
        return JSON.parse(sessionStorage.getItem(key) ?? 'null');
    } catch {
        return null;
    }
}

export function WorkCard({item, model, update, openActivity, openChat, results, amend, detail, focusDelivery, drafts}: {
    item: WorkItem; model?: AvailableModel; update: (item: WorkItem) => void; openActivity?: (workId: string) => void;
    amend: (target: WorkTarget) => void; detail?: boolean; focusDelivery?: string | null;
    openChat?: (conversation: string, message: null, delivery: string) => void; results?: ResultSession;
    drafts?: Map<string, string>;
}) {
    const stopped = useContext(AssistantStopped);
    const storage = `linkmind.work.control.${item.id}`;
    const answerId = useId();
    const [command, setCommand] = useState(() => readCommand(storage));
    const [draft, editDraft] = useState(() => command?.text ?? drafts?.get(item.id) ?? '');
    function setDraft(value: string) {
        if (value) drafts?.set(item.id, value);
        else drafts?.delete(item.id);
        editDraft(value);
    }
    const [busy, setBusy] = useState(false);
    const [showScope, setShowScope] = useState(false);
    const [earlier, showEarlier] = useState(false);
    const [error, setError] = useState('');
    const running = useRef(false);
    const pending = useRef<{version: number; text: string; operationId: string} | undefined>(undefined);
    const paused = item.state === 'PAUSED';
    const canWithdraw = ['WAITING', 'ACTIVE', 'PAUSED'].includes(item.state);
    const canRecover = item.state === 'ACTIVE' && item.turnState != null &&
        ['FAILED', 'INTERRUPTED', 'COMPLETED'].includes(item.turnState);
    const disabled = busy || command !== null || stopped;
    const hasDraft = Boolean(draft.trim());
    const queue = item.queue ?? [];
    const inputs = (item.inputs ?? []).filter(input => !queue.some(row => row.turnId === input.turnId));
    const automated = !!item.schedule;
    const origin = item.originConversationId;
    const deliveries = automated && !(detail && earlier)
        ? item.deliveries.filter((d, i) => i === item.deliveries.length - 1 || d.id === focusDelivery) : item.deliveries;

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

    async function request(path: string, payload: unknown, onSuccess: () => void, onConflict?: () => void) {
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
            if (failure instanceof ApiError && failure.status === 409) onConflict?.();
            setError(errorMessage(failure));
        } finally {
            running.current = false;
            setBusy(false);
        }
    }

    function control(action?: WorkAction) {
        if (stopped || (!action && !command)) return;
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

    return <article className={automated ? 'work-item automated-work' : 'work-item'} data-work-id={item.id} data-work-version={item.version}>
        {automated ? <ScheduleControls item={item} update={update} disabled={disabled} amend={amend} status={workStateLabel(item)} detail={detail}/>
            : <header><strong>{item.title}</strong><span className="muted" data-work-state={item.state} role="status">{workStateLabel(item)}</span></header>}
        {stopped && canWithdraw && <p className="muted" role="status">助手当前不可用。请在设置中查看助手状态。</p>}
        {item.observation && <p className="muted">仅你可见 · 只观察已授权的来源，不代为执行操作。</p>}
        {item.observation && canWithdraw && item.originConversationId && openActivity &&
            <details className="work-activity" onToggle={event => setShowScope(event.currentTarget.open)}>
                <summary>观察条件与最近变化</summary>
                {showScope && <ObservationSettings key={item.version} conversation={item.originConversationId}
                    work={item} saved={openActivity}/>}
            </details>}
        {!automated && detail && <RunHistory item={item}/>}
        {item.reading && <p className="muted" data-reading-progress>
            {new Date(item.reading.from).toLocaleString('zh-CN')} 至 {new Date(item.reading.until).toLocaleString('zh-CN')}
            {' · '}{item.reading.finished ? '扫描结束' : '已获取'} {item.reading.messages} 条 · {item.reading.batches} 批
            {item.reading.partial && ' · 存在记录缺口'} · 仅本次读取
        </p>}
        {openActivity && <button type="button" className="work-activity-link" onClick={() => openActivity(item.id)}>在活动中查看<Icon name="chevron"/></button>}
        {!automated && !item.observation && canWithdraw && origin && item.destinationKind === 'OWNER_WEB' &&
            <button type="button" className="work-activity-link" disabled={disabled || item.reading?.current === false}
                onClick={() => amend({workId: item.id, version: item.version, conversationId: origin})}>
                在对话中修改<Icon name="pencil"/>
            </button>}
        {!automated && <ReasoningDetails groups={visibleReasoning(item.reasoning ?? [])}/>}
        {automated && detail && item.deliveries.length > 1 && <button type="button"
            className="work-activity-link" aria-expanded={earlier} onClick={() => showEarlier(!earlier)}>
            {earlier ? '收起先前交付' : '查看先前交付'}</button>}
        {deliveries.map(delivery => <div key={delivery.id} className="work-delivery" data-work-delivery={delivery.kind}
            data-delivery-id={delivery.id} tabIndex={-1}>
            <span className="muted">{delivery.kind === 'RESULT' && item.destinationKind === 'CHANNEL'
                ? '生成结果' : deliveryLabel[delivery.kind]}{delivery.createdAt &&
                <> · <time dateTime={delivery.createdAt}>{item.schedule
                    ? localTime(delivery.createdAt, item.schedule.zone) + ' ' + item.schedule.zone
                    : formatDateTime(delivery.createdAt)}</time></>}</span>
            <div className="message-text message-markdown"><MessageBody text={delivery.text}/></div>
            {delivery.result && validLink(delivery.result) && item.originConversationId && (results
                ? <Suspense fallback={<p role="status">正在打开结果…</p>}>
                    <MessageResult link={delivery.result} session={results} canSelect={false} onSelect={() => {}}/>
                </Suspense>
                : openChat && <button type="button" className="work-activity-link"
                    onClick={() => openChat(item.originConversationId!, null, delivery.id)}>在原对话中查看结果<Icon name="chevron"/></button>)}
        </div>)}
        {!automated && !!item.activity?.length && <details className="work-activity">
            <summary>查看执行进展</summary>
            {[...item.activity].reverse().map(entry => <div key={entry.id} className="message-text" data-work-activity-turn={entry.turnId}>
                {entry.text}
            </div>)}
        </details>}
        {!automated && item.receipts.filter(receipt => ['DISPATCHED', 'SUCCEEDED', 'UNKNOWN'].includes(receipt.state)).map(receipt =>
            <p key={receipt.operationId} className="muted" data-work-operation={receipt.operationId}>
                {receipt.state === 'DISPATCHED' ? '正在执行工具' : receipt.state === 'SUCCEEDED' ? '已取得回执' : '结果待核对'}
                {receipt.receipt?.rooms?.map(room => ` · ${room.name}（${room.seats} 座）`).join('')}
            </p>)}
        {!automated && !!inputs.length && <details className="work-activity" open={inputs.some(input => input.status === 'RECEIVED') || undefined}>
            <summary>事项指令</summary>
            {[...inputs].reverse().map(input => <div key={input.sourceId} data-work-input={input.sourceId} data-input-status={input.status}>
                <div className="message-text">{input.text}</div>
                <span className="muted">{inputLabel[input.status]}</span>
            </div>)}
        </details>}
        {!automated && <PendingQueue work queue={queue} busy={busy} disabled={disabled} target={item.activeTurnId} request={request}/>}
        {item.question && !paused && canWithdraw && <form onSubmit={reply}>
            <label htmlFor={answerId}>答复事项</label>
            <textarea id={answerId} rows={2} value={draft} maxLength={6000}
                onChange={event => setDraft(event.target.value)} disabled={disabled}/>
            <div className="work-actions"><button type="submit" disabled={disabled || !hasDraft}>提交答复</button></div>
        </form>}
        {!automated && !item.observation && canWithdraw && (!item.question || paused) &&
            <details className="work-activity">
                <summary>直接控制执行</summary>
                <form onSubmit={reply}>
                    <label htmlFor={answerId}>补充事项要求</label>
                    <textarea id={answerId} rows={2} value={draft} maxLength={6000}
                        onChange={event => setDraft(event.target.value)} disabled={disabled}/>
                    <div className="work-actions">
                        <EffortPicker label="下一轮思考强度" options={model?.reasoningEfforts ?? []}
                            value={item.reasoningEffort} disabled={disabled}
                            change={value => void request('reasoning', {version: item.version, reasoningEffort: value || null}, () => {})}/>
                        {(!paused || hasDraft) && <button type="submit" disabled={disabled || !hasDraft}>
                            {paused ? '继续事项' : item.activeTurnId ? '当轮改向' : '发送要求'}
                        </button>}
                        <button type="button" disabled={disabled || !hasDraft} onClick={() => control('QUEUE')}>排队发送</button>
                        {item.activeTurnId && <button type="button" disabled={disabled || !hasDraft}
                            onClick={() => control('INTERRUPT_AND_SEND')}>打断后发送</button>}
                    </div>
                </form>
            </details>}
        {draft && item.state === 'WITHDRAWN' && <details><summary>保留的答复草稿</summary><p>{draft}</p></details>}
        {error && <p role="alert">{error}</p>}
        {command && <div className="work-actions" role="status">
            {busy ? '正在确认事项操作…' : <button type="button" disabled={stopped} onClick={() => control()}>重试事项操作</button>}
        </div>}
        {canRecover && automated && <button type="button" disabled={disabled}
            onClick={() => void request('resume', {version: item.version}, () => {})}>继续事项</button>}
        {canWithdraw && !automated && <div className="work-actions">
            {!paused && <button type="button" disabled={disabled} onClick={() => control('PAUSE')}>暂停事项</button>}
            {paused && !hasDraft && <button type="button" disabled={disabled} onClick={() => control('RESUME')}>
                {item.observation ? '恢复观察' : '继续事项'}
            </button>}
            {canRecover && !item.observation && <button type="button" disabled={disabled}
                onClick={() => void request('resume', {version: item.version}, () => {})}>继续事项</button>}
            <button type="button" disabled={busy || !!command}
                onClick={() => void request('withdraw', {version: item.version}, () => {})}>{item.observation ? '停止观察' : '撤回事项'}</button>
        </div>}
    </article>;
}

// Authorization can change independently of the work version. Remember identifiers only.
// Activity and older servers also expose visible source, delivery and result identities.
type ObserveDisclosure = (revision: string | undefined, lost: boolean) => void;
export function useWorkDisclosure(data: WorkItem[] | WorkItem | undefined, error?: string,
                                  observe?: ObserveDisclosure, revision?: string) {
    const refreshSearch = useContext(RefreshSearch);
    const previous = useRef<{ids: Set<string>; revision?: string} | undefined>(undefined);
    useLayoutEffect(() => {
        const before = previous.current;
        if (!data && !error) {
            previous.current = undefined;
            return;
        }
        const ids = new Set<string>();
        for (const item of !data ? [] : Array.isArray(data) ? data : [data]) {
            if (item.scope?.current !== false && item.reading?.current !== false) ids.add(item.id);
            for (const source of item.sources ?? []) {
                if (source.available) ids.add([item.id, source.id, source.threadId, source.observeAll].join('/'));
            }
            for (const row of item.deliveries) {
                ids.add(row.id);
                if (row.result) ids.add(row.result.resultId);
            }
        }
        previous.current = {ids, revision};
        const lost = !!before && Array.from(before.ids).some(id => !ids.has(id));
        const changed = !!before && before.revision !== revision;
        if (lost || changed) refreshSearch?.();
        if (lost || changed || !before) observe?.(revision, lost);
    }, [data, error, revision, observe, refreshSearch]);
}

export function WorkItems({owner, conversationId, models, openActivity, focusDelivery, focusRevision, onLocate, amend,
    reference, invalidate, title, recheckHistory}: {
    owner: string; conversationId: string; models: AvailableModel[]; openActivity: (workId: string) => void;
    amend: (target: WorkTarget) => void;
    focusDelivery: string | null; focusRevision: number; onLocate: () => void;
    reference?: WorkTarget & {stale?: boolean}; invalidate: () => void; title: (value: string) => void; recheckHistory: ObserveDisclosure;
}) {
    const {data, accept, error, refresh, disclosure, suspended} = usePrivatePolling<WorkItem[]>(
        `/conversations/${conversationId}/work`, true, 1000);
    const items = data?.filter(item => !item.originConversationId || item.originConversationId === conversationId) ?? [];
    // Only user-entered drafts survive card unmounts while switching panels, never report text.
    const drafts = useRef(new Map<string, string>());
    const section = useRef<HTMLElement>(null);
    const located = useRef<number | null>(null);
    // The conversation endpoint caps its list. Only look up a selected item outside a full page.
    const listed = reference && items.find(item => item.id === reference.workId);
    const outside = !!reference && !reference.stale && !listed && (data?.length ?? 0) >= 100;
    const detail = usePrivatePolling<WorkItem>('/work/' + encodeURIComponent(reference?.workId ?? ''), outside, 2000);
    const selected = listed ?? detail.data;
    useLayoutEffect(() => {
        if (!reference || reference.stale) return;
        if (!data || (outside && !selected && !detail.error) || (selected && selected.version < reference.version)) {
            title('');
            return;
        }
        if (!selected || selected.id !== reference.workId || selected.version !== reference.version ||
            selected.originConversationId !== conversationId || selected.destinationKind !== 'OWNER_WEB' ||
            selected.state === 'WITHDRAWN' || selected.state === 'COMPLETED' || selected.reading?.current === false ||
            Boolean(reference.renew) !== (selected.scope?.current === false)) {
            title('');
            invalidate();
            return;
        }
        title(reference.renew ? '重新委托原任务' : selected.title);
    }, [reference, selected, invalidate, data, conversationId, title, outside, detail.error]);

    // Offline/pagehide already suspend the chat. Do not start a request while the tab is closing.
    useWorkDisclosure(data, suspended ? undefined : error, recheckHistory, disclosure);
    const [all, showAll] = useState(false);
    const linked = !error && items.some(item => item.originConversationId === conversationId &&
        item.deliveries.some(d => d.result && validLink(d.result)));
    const results = useResultSession(owner, conversationId, linked, refresh);

    useLayoutEffect(() => {
        if (!focusDelivery || located.current === focusRevision) return;
        const target = section.current?.querySelector<HTMLElement>(`[data-delivery-id="${CSS.escape(focusDelivery)}"]`);
        if (!target) return;
        located.current = focusRevision;
        onLocate();
        target.scrollIntoView({block: 'center'});
        target.focus({preventScroll: true});
    }, [items, focusDelivery, focusRevision, onLocate]);

    function update(item: WorkItem) {
        accept(previous => previous.map(current => current.id === item.id && current.version <= item.version ? item : current));
    }

    if (error) return <p role="alert">{error}，正在重新读取事项。</p>;
    if (!items.length) return null;
    const latest = items.find(item => item.schedule);
    const recent = items.filter(item => !item.schedule || item === latest || item.question ||
        item.deliveries.some(row => row.id === focusDelivery));
    return <section ref={section} className="work-items" aria-label="委托事项">
        <h2>委托事项</h2>
        {recent.length < items.length && <button type="button" className="work-activity-link work-expand"
            aria-expanded={all} onClick={() => showAll(!all)}>
            {all ? '收起其他安排' : '另有 ' + (items.length - recent.length) + ' 项安排'}<Icon name="down"/></button>}
        {(all ? items : recent).map(item => <WorkCard key={item.id} item={item} amend={amend}
            focusDelivery={focusDelivery} drafts={drafts.current}
            results={item.originConversationId === conversationId ? results : undefined}
            model={models.find(model => model.provider === item.provider && model.model === item.model)}
            update={update} openActivity={item.id === reference?.workId ? undefined : openActivity}/>)}
    </section>;
}
