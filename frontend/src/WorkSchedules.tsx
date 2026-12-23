import {memo, useContext, useId, useRef, useState} from 'react';
import {ApiError, errorMessage, post} from './api';
import {usePolling} from './usePolling';
import type {Conversation, WorkItem} from './api';
import './work-schedules.css';
import {AssistantStopped} from './AssistantSettings';

export type Schedule = {
    revision: number; days: number[]; time: string; zone: string; nextAt: string | null;
    lastAt: string | null; lastScheduledFor: string | null; lastStatus: string | null;
};
type Props = {item: WorkItem; update: (item: WorkItem) => void};
type Action = 'PAUSE' | 'RESUME' | 'CANCEL' | 'RUN' | 'SKIP' | 'EDIT' | 'MOVE';
type Editor = {action: 'EDIT' | 'MOVE' | 'CANCEL'; version: number; days: number[]; time: string; zone: string};
const weekdays = ['一','二','三','四','五','六','日'];
const outcomes: Record<string, string> = {
    SKIPPED: '已跳过', BUSY: '任务忙，跳过', MISSED: '错过时刻，未补发', QUESTION: '等待答复，跳过',
    TRIGGERED: '已触发', MANUAL: '已请求检查', QUEUED: '已排队', RUNNING: '执行中',
    ASKED: '已向你提问', QUIET: '本轮未向你发送消息', RESULT: '已交付结果', HAND_BACK: '已交回原对话',
    CANCELLED: '已取消', FAILED: '执行失败', INTERRUPTED: '已中断',
};

function localTime(value: string, zone: string) {
    const options = {dateStyle: 'short', timeStyle: 'short', hour12: false} as const;
    try {
        return new Date(value).toLocaleString('zh-CN', {...options, timeZone: zone});
    } catch {
        return new Date(value).toISOString();
    }
}

function rule({days, time, zone, nextAt}: Schedule) {
    const frequency = days.length === 7 ? '每天' : days.join(',') === '1,2,3,4,5'
        ? '周一至周五' : '每周' + days.map(day => weekdays[day - 1]).join('、');
    return frequency + ' ' + time + ' · ' + zone + (nextAt ? ' · 下次 ' + localTime(nextAt, zone) : ' · 已暂停');
}

const TimeZones = memo(({id}: {id: string}) => <datalist id={id}>
    {Intl.supportedValuesOf?.('timeZone').map(zone => <option key={zone} value={zone}/>)}
</datalist>);

export function WorkSchedules({items, update, open}: {
    items: WorkItem[]; update: Props['update']; open: (id: string) => void;
}) {
    const scheduled = items.filter(item => item.schedule);
    if (!scheduled.length) return null;
    return <section className="work-items work-schedules" aria-label="周期任务">
        <h2>周期任务 <span className="muted">{scheduled.length}</span></h2>
        {scheduled.map(item => <details className="activity-question" key={item.id}>
            <summary>
                <strong>{item.title}</strong>
                <span className="muted">{rule(item.schedule!)}</span>
            </summary>
            <ScheduleControls item={item} update={update} open={() => open(item.id)}/>
        </details>)}
    </section>;
}

export function ScheduleControls({item, update, open, disabled}: Props & {open?: () => void; disabled?: boolean}) {
    const stopped = useContext(AssistantStopped);
    const zoneId = useId();
    const [editor, edit] = useState<Editor>();
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const sending = useRef(false);
    const schedule = item.schedule;
    if (!schedule || item.state === 'WITHDRAWN' || item.state === 'COMPLETED') return null;
    const paused = item.state === 'PAUSED';
    const active = item.state === 'ACTIVE';
    const blocked = busy || disabled || stopped;

    function begin(action: Editor['action']) {
        setError('');
        edit({action, version: item.version, days: schedule!.days, time: schedule!.time, zone: schedule!.zone});
    }

    async function submit(action: Action) {
        if (blocked || sending.current) return;
        sending.current = true;
        setBusy(true);
        setError('');
        try {
            const changes = action === 'EDIT' ? {days: editor?.days, time: editor?.time, zone: editor?.zone}
                : action === 'MOVE' ? {time: editor?.time} : {};
            const result = await post<WorkItem>('/work/' + item.id + '/schedule', {
                action, operationId: crypto.randomUUID(), version: editor?.version ?? item.version, ...changes,
            });
            update(result);
            edit(undefined);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            sending.current = false;
            setBusy(false);
        }
    }

    return <section className="schedule-controls" aria-label={'管理周期任务 ' + item.title}>
        {open && stopped && <p className="muted">助手当前不可用，安排已停止执行。</p>}
        {!open && <p>周期任务 · {rule(schedule)} · 在网页内提醒</p>}
        {schedule.lastStatus && schedule.lastScheduledFor && <p className="muted" role="status">
            上次安排 {localTime(schedule.lastScheduledFor, schedule.zone)} · {outcomes[schedule.lastStatus] ?? schedule.lastStatus}
        </p>}
        {!editor ? <div className="work-actions">
            {open && <button type="button" className="work-activity-link" onClick={open}>查看事项</button>}
            <button type="button" disabled={blocked || active} onClick={() => begin('EDIT')}>修改周期</button>
            {!paused && <>
                <button type="button" disabled={blocked || active} onClick={() => begin('MOVE')}>仅改下次</button>
                <button type="button" disabled={blocked || active} onClick={() => void submit('SKIP')}>跳过下次</button>
                <button type="button" disabled={blocked || active || !!item.question} onClick={() => void submit('RUN')}>立即检查</button>
            </>}
            {open && <button type="button" disabled={blocked} onClick={() => void submit(paused ? 'RESUME' : 'PAUSE')}>
                {paused ? '恢复' : '暂停'}
            </button>}
            {open && <button type="button" disabled={blocked} onClick={() => begin('CANCEL')}>取消周期任务</button>}
        </div> : <form className="activity-source-editor" onSubmit={event => {event.preventDefault(); void submit(editor.action);}}>
            {editor.action === 'CANCEL' ? <p>将撤回整个事项并停止后续执行，已完成的操作会保留。</p> : <>
                {editor.action === 'EDIT' ? <>
                    <div className="settings-segments" role="group" aria-label="每周执行日期">
                        {weekdays.map((name, index) => {
                            const day = index + 1;
                            const selected = editor.days.includes(day);
                            return <button className="settings-segment" key={day} type="button" aria-pressed={selected} disabled={blocked}
                                onClick={() => edit({...editor, days: selected
                                    ? editor.days.filter(value => value !== day) : [...editor.days, day]})}>周{name}</button>;
                        })}
                    </div>
                    <label>时区 <input list={zoneId} value={editor.zone} maxLength={100} required disabled={blocked}
                        onChange={event => edit({...editor, zone: event.target.value.trim()})}/></label>
                    <TimeZones id={zoneId}/>
                </> : <p>仅修改下次执行当天的时间，按 {editor.zone} 计算。</p>}
                <label>执行时间 <input type="time" value={editor.time} required disabled={blocked}
                    onChange={event => edit({...editor, time: event.target.value})}/></label>
                <small className="muted">夏令时跳过的时刻顺延至首个有效时刻，重复时刻只执行一次。</small>
            </>}
            {item.version !== editor.version && <p role="alert">事项已变化，请返回后重试。</p>}
            <div className="work-actions">
                <button type="submit" disabled={blocked || !editor.days.length || item.version !== editor.version}>
                    {editor.action === 'CANCEL' ? '确认撤回' : '保存安排'}
                </button>
                <button type="button" disabled={blocked} onClick={() => {edit(undefined); setError('');}}>返回</button>
            </div>
        </form>}
        {error && <p className="activity-error" role="alert">{error}</p>}
    </section>;
}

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
