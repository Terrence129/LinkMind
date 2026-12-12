import {memo, useId, useRef, useState} from 'react';
import {errorMessage, post} from './api';
import type {WorkItem} from './api';
import './work-schedules.css';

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
    ASKED: '已向你提问', QUIET: '本轮未向你发送消息', RESULT: '已交付结果', HAND_BACK: '已交回私人助手',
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
    const zoneId = useId();
    const [editor, edit] = useState<Editor>();
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const sending = useRef(false);
    const schedule = item.schedule;
    if (!schedule || item.state === 'WITHDRAWN' || item.state === 'COMPLETED') return null;
    const paused = item.state === 'PAUSED';
    const active = item.state === 'ACTIVE';
    const blocked = busy || disabled;

    function begin(action: Editor['action']) {
        setError('');
        edit({action, version: item.version, days: schedule!.days, time: schedule!.time, zone: schedule!.zone});
    }

    async function submit(action: Action) {
        if (sending.current) return;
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
