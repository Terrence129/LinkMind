import {memo, useContext, useId, useLayoutEffect, useRef, useState} from 'react';
import {ApiError, errorMessage, post} from './api';
import {usePolling} from './usePolling';
import type {Conversation, WorkItem, WorkTarget} from './api';
import {ActionMenu, type MenuAction} from './WorkspaceControls';
import './work-schedules.css';
import {AssistantStopped} from './AssistantSettings';

type Trigger = {start: string; rrule: string | null; except: string[]};
export type Schedule = {
    revision: number; days: number[]; time: string | null; zone: string; nextAt: string | null;
    lastAt: string | null; lastScheduledFor: string | null; lastStatus: string | null;
    triggers: Trigger[]; moves: {from: string; to: string | null}[]; paused: boolean; upcoming: string[];
};
type Action = 'PAUSE' | 'RESUME' | 'CANCEL' | 'RUN' | 'STOP' | 'SKIP' | 'MOVE' | 'PAUSE_TRIGGER' | 'RESUME_TRIGGER';
type Change = {version: number; action: Action; targetAt?: string; moveTo?: string};
type Request = Change & {operationId: string};
const outcomes: Record<string, string> = {
    SKIPPED: '已跳过', BUSY: '上次尚未结束，本次跳过', MISSED: '错过时刻，未补发', QUESTION: '待答复，本次跳过',
    TRIGGERED: '已触发', MANUAL: '已请求运行', QUEUED: '已排队', RUNNING: '执行中', ASKED: '待你决定',
    WAITING: '等待下一次跟进或输入', COMPLETED: '该次运行已结束',
    QUIET: '已检查，未提醒', RESULT: '已在原对话交付', HAND_BACK: '已交回原对话', MUTED: '免打扰，未发送',
    CANCELLED: '已取消', FAILED: '执行失败', INTERRUPTED: '已中断', PARTIAL: '仅核对了部分来源',
    ACCEPTED: '渠道已接受', DISPATCHED: '已提交，等待回执', UNKNOWN: '回执未知，请勿重发',
    NO_ACCESS: '无权限，未完成', PENDING: '结果已生成，待发送', GENERATED: '已生成，尚未送达',
    DELIVERY_FAILED: '结果已生成，发送失败', TOO_CLOSE: '间隔过短，未重复检查',
    BACKOFF: '连续失败，稍后再查', BUDGET: '今日自动检查已达上限',
};
const sources: Record<string, string> = {schedule: '定时', recheck: '漏检后复核', manual: '手动', alarm: '主动跟进', channel: '会话事件',
    connector: '应用变化', notice: '通知回执', event: '事件'};

function outcome(status: string) {
    return outcomes[status] ?? '结果待核对';
}

// Display the server's instants in the schedule's zone. Local start values already use that wall clock.
const clocks = new Map<string, Intl.DateTimeFormat>();
function wallTime(value: string, zone: string) {
    const suffix = value.slice(10);
    if (!suffix.includes('+') && !suffix.includes('-') && !value.endsWith('Z')) return value.slice(0, 19);
    try {
        if (!clocks.has(zone)) clocks.set(zone, new Intl.DateTimeFormat('sv-SE', {timeZone: zone, year: 'numeric', month: '2-digit',
            day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23'}));
        return clocks.get(zone)!.format(new Date(value)).replace(' ', 'T');
    } catch {
        return value;
    }
}

export function localTime(value: string, zone: string) {
    const time = wallTime(value, zone).replace('T', ' ');
    return time.length === 19 && time.endsWith(':00') ? time.slice(0, 16) : time;
}

// Elapsed-time schedules can have two distinct occurrences with the same wall time during a DST fold.
function occurrence(value: string, zone: string) {
    const local = localTime(value, zone);
    try {
        const clock = new Intl.DateTimeFormat('en', {timeZone: zone, timeZoneName: 'shortOffset'});
        const offset = clock.formatToParts(new Date(value)).find(part => part.type === 'timeZoneName');
        return offset ? local + ' ' + offset.value : local;
    } catch {
        return value;
    }
}

const units: Record<string, string> = {SECONDLY: '秒', MINUTELY: '分钟', HOURLY: '小时', DAILY: '天',
    WEEKLY: '周', MONTHLY: '个月', YEARLY: '年'};
const weekdays: Record<string, string> = {MO: '周一', TU: '周二', WE: '周三', TH: '周四', FR: '周五', SA: '周六', SU: '周日'};
const position = (value: string) => Number(value) < 0 ? '倒数第 ' + -Number(value) : '第 ' + Number(value);

// Describe the saved fields only. Recurrence expansion, DST and exceptions belong to the server.
function describe({start, rrule, except}: Trigger, zone: string) {
    const when = localTime(start, zone);
    if (!rrule) return '仅一次 · ' + when + (except.length ? ' · 跳过 ' + except.join('、') : '');
    const rule: Record<string, string> = Object.fromEntries(rrule.split(';').map(field => field.split('=')));
    const interval = Number(rule.INTERVAL ?? 1);
    const frequency = rule.FREQ === 'MONTHLY' && interval === 3 ? '每季度' :
        interval > 1 ? '每 ' + interval + ' ' + units[rule.FREQ] : '每' + (rule.FREQ === 'MONTHLY' ? '月' : units[rule.FREQ]);
    const labels = [frequency];
    if (rule.BYMONTH) labels.push(rule.BYMONTH.split(',').map(n => n + ' 月').join('、'));
    if (rule.BYMONTHDAY) labels.push(rule.BYMONTHDAY.split(',').map(n =>
        n === '-1' ? '月末' : Number(n) < 0 ? position(n) + ' 天' : n + ' 日').join('、'));
    if (rule.BYDAY) labels.push(rule.BYDAY.split(',').map(day =>
        (day.length > 2 ? position(day.slice(0, -2)) + ' 个' : '') + weekdays[day.slice(-2)]).join('、'));
    if (rule.BYSETPOS) labels.push('取' + rule.BYSETPOS.split(',').map(position).join('、') + ' 个');
    if (rule.WKST) labels.push(weekdays[rule.WKST] + '为一周开始');
    labels.push('从 ' + when + ' 起');
    if (rule.COUNT) labels.push('共 ' + rule.COUNT + ' 次');
    if (rule.UNTIL) {
        const s = rule.UNTIL;
        const day = s.slice(0, 4) + '-' + s.slice(4, 6) + '-' + s.slice(6, 8);
        labels.push('截至 ' + (s.length === 8 ? day : localTime(day + 'T' + s.slice(9, 11) + ':' + s.slice(11, 13) + ':' + s.slice(13), zone)));
    }
    if (except.length) labels.push('跳过 ' + except.join('、'));
    return labels.join(' · ');
}

function plan(item: WorkItem, zone: string) {
    const schedule = item.schedule;
    if (!schedule) return [];
    const lines = schedule.triggers?.map(t => describe(t, zone)) ?? [];
    if (!lines.length && schedule.days.length) {
        const days = schedule.days.length === 7 ? '每天' : schedule.days.map(i => Object.values(weekdays)[i - 1]).join('、');
        lines.push(days + ' ' + schedule.time);
    }
    for (const move of schedule.moves ?? []) {
        lines.push(localTime(move.from, zone) + (move.to ? ' 改为 ' + localTime(move.to, zone) : ' 跳过'));
    }
    return lines;
}

export function nextCheck(item: WorkItem) {
    const zone = item.schedule?.zone ?? Intl.DateTimeFormat().resolvedOptions().timeZone;
    if (item.state === 'COMPLETED' || item.state === 'WITHDRAWN') return '';
    if (item.scope && !item.scope.current) return '来源或授权已失效';
    if (item.state === 'PAUSED') return '恢复后继续，暂停期间不补发';
    if (item.question) return '等待你答复';
    const at = item.schedule?.nextAt;
    if (item.wakeAt && (!at || Date.parse(item.wakeAt) < Date.parse(at))) return '下次跟进 ' + localTime(item.wakeAt, zone) + ' ' + zone;
    if (at) return '下次 ' + localTime(at, zone) + ' ' + zone;
    if (item.scope?.events || item.sources?.length || item.eventKey)
        return item.schedule?.paused ? '仍在等待来源变化' : '等待来源变化';
    if (item.schedule?.paused) return '';
    return item.schedule ? '暂无后续安排' : '';
}

export function RunHistory({item}: {item: WorkItem}) {
    const rows = item.runs ?? [];
    if (!rows.length) return null;
    const zone = item.schedule?.zone ?? Intl.DateTimeFormat().resolvedOptions().timeZone;
    return <details className="work-runs">
        <summary>最近运行 · {rows.length} 次</summary>
        <small className="muted">按 {zone} 显示</small>
        <ol>{rows.map(row => {
            const source = row.source.toLowerCase();
            const at = occurrence(row.at, zone);
            const planned = source !== 'manual' && row.scheduledFor && occurrence(row.scheduledFor, zone);
            return <li key={row.id}>
                <span>{sources[source] ?? '跟进'} · {outcome(row.status)}</span>
                <time className="muted" dateTime={row.at}>{at}</time>
                {planned && planned !== at && <small className="muted">原定 {planned}</small>}
            </li>;
        })}</ol>
    </details>;
}

function ScheduleDetails({item}: {item: WorkItem}) {
    const {schedule, scope, goal, destinationKind} = item;
    if (!schedule) return null;
    const zone = schedule.zone;
    const lines = plan(item, zone);
    return <div className="schedule-details">
        <dl>
            {lines.length > 0 && <><dt>时间</dt><dd>{zone}{schedule.paused && ' · 定时已暂停'}
                {lines.map((line, i) => <div key={i}>{line}</div>)}</dd></>}
            {destinationKind && <><dt>提醒到</dt><dd>{destinationKind === 'CHANNEL'
                ? '原渠道会话，若为群聊则群内成员可见' : '原网页对话，仅你可见'}</dd></>}
            {scope && <>
                <dt>授权范围</dt><dd>{!scope.current
                    ? <span role="status">请核对应用和来源权限后重新委托。</span>
                    : <>{scope.fixed ? '仅发送固定提醒' : scope.reads.length ? scope.reads.join('、') : '未指定应用读取'}
                    {scope.events && ' · 已订阅来源变化'}
                    {scope.web && ' · 允许联网'}{scope.followUp && ' · 可自行安排跟进'}
                    {scope.until && ' · 截至 ' + localTime(scope.until, zone) + ' ' + zone}</>}
                </dd>
            </>}
            {scope?.quietStart && scope.quietEnd && <><dt>免打扰</dt><dd>{scope.quietStart} 至 {scope.quietEnd} {zone}</dd></>}
            {scope?.changesOnly && <><dt>通知条件</dt><dd>仅从不满足变为满足时提醒</dd></>}
            {scope?.current && !!scope.confirmations?.length && <><dt>成员确认</dt><dd>
                要求以下渠道成员 ID 全部确认
                {scope.confirmations.map(({thread, senderId}) => <div key={thread + ':' + senderId}>
                    {item.sources?.find(source => source.threadId === thread && source.available)?.title ?? '指定会话'} · <bdi>{senderId}</bdi>
                </div>)}
                {scope.remindIfMissing && <p>到期时若仍未收齐可核实的回复，仅私下提醒或拟稿。</p>}
            </dd></>}
            {scope?.current !== false && item.wakeAt && <><dt>主动跟进</dt><dd>{localTime(item.wakeAt, zone)} {zone}</dd></>}
        </dl>
        {goal && <details className="work-origin">
            <summary>原始委托</summary>
            <p className="message-text">{goal}</p>
        </details>}
        <RunHistory item={item}/>
    </div>;
}

type Props = {item: WorkItem; update: (item: WorkItem) => void; amend: (target: WorkTarget) => void;
    disabled?: boolean; open?: () => void; detail?: boolean; list?: boolean; status: string};

function savedRequest(key: string): Request | null {
    try { return JSON.parse(sessionStorage.getItem(key) ?? 'null'); }
    catch { return null; }
}

export function ScheduleControls({item, update, amend, open, disabled, status, detail, list}: Props) {
    const stopped = useContext(AssistantStopped);
    const storage = 'linkmind.schedule.' + item.id;
    const [editor, edit] = useState<Change>();
    const [error, setError] = useState('');
    const [notice, announce] = useState('');
    const [busy, setBusy] = useState(false);
    const sending = useRef(false);
    const root = useRef<HTMLDivElement>(null);
    const schedule = item.schedule!;
    const closed = item.state === 'COMPLETED' || item.state === 'WITHDRAWN';
    const paused = item.state === 'PAUSED';
    const active = item.state === 'ACTIVE';
    const pending = savedRequest(storage);
    const menuVersion = useRef<number>(item.version);
    const blocked = busy || disabled || stopped;
    const previous = item.runs?.[0]?.status ?? schedule.lastStatus;
    const upcoming = schedule.upcoming?.length ? schedule.upcoming : schedule.nextAt ? [schedule.nextAt] : [];

    // A menu is unmounted during submission. Restore only after the replacement control commits.
    const restore = useRef(false);
    useLayoutEffect(() => {
        if (!restore.current || blocked) return;
        const area = root.current;
        if (!area || area.closest('[hidden]')) return;
        restore.current = false;
        if (document.activeElement !== document.body && !area.contains(document.activeElement)) return;
        const selector = pending ? '.work-actions button' : editor ? 'form button[type="button"]' : '[aria-haspopup="menu"]';
        (area.querySelector<HTMLElement>(selector) ?? area.querySelector<HTMLElement>('.schedule-summary'))?.focus();
    });

    useLayoutEffect(() => {
        if (editor) root.current?.querySelector<HTMLElement>('form :is(input,select,button[type="button"]):enabled')?.focus();
    }, [editor?.action]);

    function close() {
        restore.current = true;
        edit(undefined);
        setError('');
    }

    function begin(action: Action) {
        const targetAt = upcoming[0];
        setError('');
        announce('');
        edit({action, version: item.version, ...((action === 'MOVE' || action === 'SKIP') &&
            {targetAt, moveTo: action === 'MOVE' ? wallTime(targetAt, schedule.zone) : undefined})});
    }

    async function submit(change: Change) {
        if (blocked || sending.current) return;
        const pendingRequest = savedRequest(storage);
        if (pendingRequest && (!('operationId' in change) || pendingRequest.operationId !== change.operationId)) {
            setError('请先核对上一次操作。');
            return;
        }
        const request = pendingRequest ?? {...change, operationId: crypto.randomUUID()};
        function clearRequest() {
            // The same tab may have reopened this task and already started a different operation.
            if (savedRequest(storage)?.operationId === request.operationId) sessionStorage.removeItem(storage);
        }
        try {
            sessionStorage.setItem(storage, JSON.stringify(request));
        } catch {
            setError('当前浏览器无法保存操作编号，未提交。');
            return;
        }
        sending.current = true;
        setBusy(true);
        setError('');
        announce('');
        try {
            const result = await post<WorkItem>('/work/' + item.id + '/schedule', request);
            clearRequest();
            if (!root.current?.isConnected) return;
            if (list && ['WITHDRAWN', 'COMPLETED'].includes(result.state))
                document.getElementById('activity-title')?.focus({preventScroll: true});
            update(result);
            close();
            announce(request.action === 'RUN' ? '已收到运行请求，请按实际回执核对结果。' : '任务已更新');
        } catch (failure) {
            if (failure instanceof ApiError && failure.status < 500 && ![408, 429].includes(failure.status)) {
                clearRequest();
                setError(errorMessage(failure));
            }
        } finally {
            sending.current = false;
            restore.current = true;
            setBusy(false);
        }
    }

    const actions: MenuAction[] = [];
    if (!closed && !stopped) {
        const origin = item.originConversationId;
        if (origin && item.destinationKind === 'OWNER_WEB') actions.push({label: '在对话中修改', icon: 'pencil', run: () =>
            amend({workId: item.id, version: item.version, conversationId: origin, renew: item.scope?.current === false})});
        if (active && (item.turnState === 'RUNNING' || item.turnState === 'QUEUED'))
            actions.push({label: '停止本次运行', icon: 'stop', run: () => void submit({version: item.version, action: 'STOP'})});
        if (!paused && !active && !item.question && item.scope?.current !== false && previous !== 'UNKNOWN')
            actions.push({label: '立即运行', icon: 'send', run: () => void submit({version: item.version, action: 'RUN'})});
        if (!paused && !active && upcoming.length) actions.push(
            {label: '仅改一次', icon: 'pencil', run: () => begin('MOVE')},
            {label: '跳过一次', icon: 'forward', run: () => begin('SKIP')});
        if (!paused && (schedule.paused || schedule.nextAt)) actions.push({label: schedule.paused ? '恢复定时' : '仅暂停定时',
            icon: 'sliders', run: () => void submit({version: item.version, action: schedule.paused ? 'RESUME_TRIGGER' : 'PAUSE_TRIGGER'})});
        actions.push({label: paused ? '恢复任务' : '暂停任务', icon: 'stop',
            run: () => void submit({version: item.version, action: paused ? 'RESUME' : 'PAUSE'})});
        actions.push({label: '结束任务', icon: 'trash', danger: true, run: () => begin('CANCEL')});
    }

    const next = stopped ? '' : nextCheck(item);
    const summary = <><strong>{item.title}</strong>
        <span data-work-state={item.state}>{stopped && !closed ? '助手不可用' : status}</span>
        <small>{next && <span>{next}</span>}<span>{previous ? '最近 · ' + outcome(previous) : '尚未运行'}</span></small></>;
    return <div className="schedule-controls" ref={root}>
        <div className="schedule-head" onClickCapture={event => {
            if (!(event.target instanceof Element)) return;
            if (event.target.closest('[aria-haspopup="menu"]')) menuVersion.current = item.version;
            if (event.target.closest('[role="menuitem"]') && menuVersion.current !== item.version) {
                event.stopPropagation();
                root.current?.querySelector<HTMLElement>(':popover-open')?.hidePopover();
                setError('任务有更新，请重新选择操作。');
                root.current?.querySelector<HTMLButtonElement>('[aria-haspopup="menu"]')?.focus();
            }
        }}>
            {list && open ? <button type="button" className="schedule-summary" onClick={open}>{summary}</button>
                : <div className="schedule-summary" tabIndex={closed ? -1 : undefined}>{summary}</div>}
            {actions.length > 0 && !editor && !pending && !blocked &&
                <ActionMenu label={'管理任务 ' + item.title} actions={actions}/>}
        </div>
        {detail && <ScheduleDetails item={item}/>}
        {busy ? <p role="status">正在提交…</p> : pending ? <div className="work-actions" role="alert">
            操作结果尚未确认。<button type="button" disabled={blocked} onClick={() => void submit(pending)}>核对原操作</button>
        </div> : editor && <form className="activity-source-editor"
            onKeyDown={event => {if (event.key === 'Escape') {event.preventDefault(); close();}}}
            onSubmit={event => {event.preventDefault(); void submit(editor);}}>
            {editor.action === 'CANCEL' ? <p>结束后停止后续执行。已发出的操作和迟到的回执仍会保留。</p> : <>
                <label>选择一次安排（{schedule.zone}）
                    <select value={editor.targetAt} onChange={event => edit({...editor, targetAt: event.target.value,
                        moveTo: editor.action === 'MOVE' ? wallTime(event.target.value, schedule.zone) : undefined})}>
                        {upcoming.map(value => <option key={value} value={value}>{occurrence(value, schedule.zone)}</option>)}
                    </select>
                </label>
                {editor.action === 'MOVE' && <label>改到（{schedule.zone}）
                    <input type="datetime-local" step="1" required value={editor.moveTo}
                        onChange={event => edit({...editor, moveTo: event.target.value})}/>
                </label>}
                <small className="muted">其他安排不变。</small>
            </>}
            {editor.version !== item.version && <p role="alert">任务有更新，请返回后重新选择。</p>}
            <div className="work-actions">
                <button type="submit" disabled={blocked || editor.version !== item.version}>
                    {editor.action === 'MOVE' ? '确认改期' : editor.action === 'SKIP' ? '确认跳过' : '确认结束'}
                </button>
                <button type="button" onClick={close}>返回</button>
            </div>
        </form>}
        {error && <p className="activity-error" role="alert">{error}</p>}
        {notice && <p className="muted" role="status">{notice}</p>}
    </div>;
}

const TimeZones = memo(({id}: {id: string}) => <datalist id={id}>
    {Intl.supportedValuesOf?.('timeZone').map(zone => <option key={zone} value={zone}/>)}
</datalist>);

const triggers = {CHANGE: '有新变化', GT: '高于', GTE: '不低于', LT: '低于', LTE: '不高于'};
const cadences = {DAILY: '每天', MONTHLY: '每月末', QUARTERLY: '每季末'};
type Target = {targetRef: string; label: string; unit: string | null; coverage: string; expiresAt?: string | null};
type Scope = {
    targetRef: string; operator: keyof typeof triggers; threshold: string | null; periods: number;
    cadence: keyof typeof cadences; time: string; zone: string; expiresAt: string;
    researchId: string | null; rev: number | null;
};
type Observation = {
    workId: string; version: number; scopeGrantId: string | null; scopeGrantRev: number | null;
    coverage: string; nextDue: string | null; latest?: string | null; spec: Scope;
};
type Saved = (id: string) => void;

export function NewObservation({conversations, current, saved}: {
    conversations: Conversation[]; current: string | null; saved: Saved;
}) {
    const [editing, edit] = useState(false);
    const [id, select] = useState('');
    const [busy, setBusy] = useState(false);
    const destination = conversations.find(item => item.id === id);
    if (!editing) return <div className="activity-links">
        <button type="button" onClick={() => {select(current ?? ''); edit(true);}}>添加只读观察</button>
    </div>;
    return <section className="activity-sources">
        <header><h2>添加只读观察</h2>
            <button type="button" disabled={busy} onClick={() => edit(false)}>取消</button></header>
        <label className="activity-source-editor">私下提醒到
            <select value={destination?.id ?? ''} disabled={busy} onChange={event => select(event.target.value)}>
                <option value="">选择已有对话</option>
                {conversations.map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
            </select>
        </label>
        {destination && <ObservationSettings key={destination.id} conversation={destination.id} saved={saved} setBusy={setBusy}/>}
    </section>;
}

export function ObservationSettings({conversation, work, saved, setBusy}: {
    conversation: string; work?: WorkItem; saved: Saved; setBusy?: (value: boolean) => void;
}) {
    const path = '/conversations/' + conversation + '/observations';
    const stopped = useContext(AssistantStopped);
    const [editing, edit] = useState(!work);
    const {data, error, refresh} = usePolling<{targets: Target[]; active: Observation[]}>(path, !stopped, work ? 15000 : 0);
    if (stopped) return <p className="muted">助手当前不可用，已停止检查观察条件。</p>;
    if (error) return <div className="activity-error"><p role="alert">{error}</p><button type="button" onClick={refresh}>重新读取范围</button></div>;
    if (!data) return <p className="muted" role="status">正在核对已授权的来源…</p>;
    const item = work && data.active.find(row => row.workId === work.id);
    const target = item && data.targets.find(row => row.targetRef === item.spec.targetRef);
    if (work && !item) return <p className="muted">观察已结束或授权已失效。</p>;
    if (item && !editing) {
        const spec = item.spec;
        return <section className="activity-sources">
            <header><h2>{item.scopeGrantId ? '观察范围' : '委托的观察条件'}</h2>
                {target && work?.state !== 'PAUSED' &&
                    <button type="button" onClick={() => edit(true)}>修改范围</button>}
            </header>
            {target ? <p>{target.label} · {triggers[spec.operator]}{spec.threshold !== null &&
                <> {spec.threshold} {target.unit} · 连续 {spec.periods} 期</>}</p> : <p role="status">当前来源不可用。</p>}
            <p>{cadences[spec.cadence]} {spec.time} · {spec.zone} · 截至 {localTime(spec.expiresAt, spec.zone)}</p>
            <p className="muted">{item.coverage}{item.nextDue && <> · 下次 {localTime(item.nextDue, spec.zone)}</>}</p>
            {item.latest && target && <p className="message-text">{item.latest}</p>}
        </section>;
    }
    if (!data.targets.length) return <p role="status">此对话暂无可观察的已授权来源。仅连接应用或保存资料不会开始观察。</p>;
    return <ObservationForm path={path} item={item} targets={data.targets} saved={saved}
        setBusy={setBusy} close={() => edit(false)}/>;
}

function localInput(value: string) {
    const date = new Date(value);
    return new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 16);
}

function ObservationForm({path, item, targets, saved, setBusy, close}: {
    path: string; targets: Target[]; item?: Observation; saved: Saved; setBusy?: (value: boolean) => void; close: () => void;
}) {
    const localZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
    const zoneId = useId();
    const stopped = useContext(AssistantStopped);
    const [spec, setSpec] = useState<Scope>(item?.spec ?? {
        targetRef: '', operator: 'CHANGE', threshold: null, periods: 1, cadence: 'DAILY',
        time: '', zone: localZone, expiresAt: '', researchId: null, rev: null,
    });
    const [until, setUntil] = useState(item ? localInput(item.spec.expiresAt) : '');
    const [error, setError] = useState('');
    const [sending, setSending] = useState(false);
    const pending = useRef<string | null>(null);
    const target = targets.find(row => row.targetRef === spec.targetRef);
    const blocked = stopped || sending || !!pending.current;
    function change(delta: Partial<Scope>) {
        setSpec({...spec, ...delta});
        setError('');
    }
    async function submit() {
        if (stopped || sending || !target) return;
        setSending(true);
        setBusy?.(true);
        setError('');
        pending.current ??= crypto.randomUUID();
        try {
            const expiresAt = item && until === localInput(item.spec.expiresAt)
                ? item.spec.expiresAt : new Date(until).toISOString();
            const result = await post<Observation>(path, {
                operationId: pending.current, confirmation: 'OBSERVE_PRIVATELY', workId: item?.workId,
                version: item?.version, spec: {...spec, expiresAt},
            });
            saved(result.workId);
        } catch (failure) {
            if (failure instanceof ApiError && failure.status < 500) pending.current = null;
            setError(pending.current ? '提交结果未确认。请用同一请求核对，避免重复添加。' : errorMessage(failure));
        } finally {
            setSending(false);
            setBusy?.(false);
        }
    }
    return <form className="activity-source-editor" style={{gridTemplateColumns: 'minmax(0, 1fr)'}}
        onSubmit={event => {event.preventDefault(); void submit();}}>
        <label>来源、对象和字段<select value={spec.targetRef} disabled={blocked} required
            onChange={event => change({targetRef: event.target.value, operator: 'CHANGE', periods: 1, threshold: null})}>
            <option value="">选择已授权的范围</option>
            {targets.map(row => <option key={row.targetRef} value={row.targetRef}>{row.label}</option>)}
        </select></label>
        {target && <>
            <p className="muted">{target.label} · {target.coverage}</p>
            <label>提醒条件<select value={spec.operator} disabled={blocked} onChange={event => {
                const operator = event.target.value as Scope['operator'];
                change(operator === 'CHANGE' ? {operator, periods: 1, threshold: null} : {operator});
            }}>
                {Object.entries(triggers).filter(([key]) => key === 'CHANGE' || target.unit)
                    .map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </select></label>
            {spec.operator !== 'CHANGE' && <>
                <label>阈值（{target.unit}）<input type="text" inputMode="decimal" maxLength={64}
                    pattern="-?[0-9]+([.][0-9]+)?" required disabled={blocked} value={spec.threshold ?? ''}
                    onChange={event => change({threshold: event.target.value})}/></label>
                <label>连续满足期数<input type="number" min={1} max={36} required disabled={blocked} value={spec.periods || ''}
                    onChange={event => change({periods: Number(event.target.value)})}/></label>
            </>}
            <label>检查频率<select value={spec.cadence} disabled={blocked}
                onChange={event => change({cadence: event.target.value as Scope['cadence']})}>
                {Object.entries(cadences).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </select></label>
            <label>检查时间<input type="time" value={spec.time} required disabled={blocked}
                onChange={event => change({time: event.target.value})}/></label>
            <label>检查时区<input list={zoneId} value={spec.zone} maxLength={100} required disabled={blocked}
                onChange={event => change({zone: event.target.value.trim()})}/></label>
            <TimeZones id={zoneId}/>
            <label>观察截止时间（{localZone}）<input type="datetime-local" required disabled={blocked}
                value={until} max={target.expiresAt ? localInput(target.expiresAt) : undefined}
                onChange={event => setUntil(event.target.value)}/></label>
            {item && <p>确认后会停止原观察，按新范围重新授权。</p>}
            <p className="muted">仅核对本机有权保留的资料，不付费。变化仅在所选对话中私下提醒，不对外发送。可随时暂停或停止。</p>
        </>}
        {error && <p className="activity-error" role="alert">{error}</p>}
        <div className="activity-actions">
            <button type="submit" disabled={!target || sending || stopped}>
                {sending ? '正在确认…' : pending.current ? '核对提交结果' : item ? '确认修改观察范围' : '确认授权并开始观察'}
            </button>
            {item && <button type="button" disabled={sending} onClick={close}>取消修改</button>}
        </div>
    </form>;
}
