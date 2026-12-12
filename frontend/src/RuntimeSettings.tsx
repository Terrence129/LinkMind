import {useEffect, useId, useLayoutEffect, useRef, useState} from 'react';
import type {FormEvent, ReactNode} from 'react';
import {api, errorMessage, post} from './api';
import type {Choice} from './api';
import type {SettingsSection} from './SettingsDialog';

type Budget = {
    maxSteps: number; turnSeconds: number; idleSeconds: number; toolParallelism: number; costUsd: number;
};
type Context = {
    autoCompact: boolean; thresholdPercent: number; retainPercent: number; outputTokens: number;
    headroomTokens: number; summaryTokens: number; compactRetries: number; overflowRetries: number;
};
type View = {
    budget: Budget; context: Context;
    capacity: {window: number; maxOutput: number; inputPerMillion: number | null; outputPerMillion: number | null} | null;
    effective: {output: number; summaryOutput: number; hardInput: number; trigger: number; retain: number} | null;
};
type Scope = 'general' | 'context';
type NumberSetting<K extends string> = {
    key: K; label: string; min: number; max: number; step?: number; factor?: number; hint?: string;
};
type NumberDraft<K extends string> = Partial<Record<K, string>>;
type ContextNumber = Exclude<keyof Context, 'autoCompact'>;
type ContextDraft = {autoCompact?: boolean; numbers?: NumberDraft<ContextNumber>};

const budgetFields: NumberSetting<keyof Budget>[] = [
    {key: 'maxSteps', label: '最多决策步数', min: 1, max: 1000},
    {key: 'turnSeconds', label: '最长执行时间（分钟）', min: 1, max: 120, factor: 60},
    {key: 'idleSeconds', label: '最长等待响应（秒）', min: 10, max: 600},
    {key: 'toolParallelism', label: '安全工具并发数', min: 1, max: 16},
    {key: 'costUsd', label: '估算费用上限（美元，0 为关闭）', min: 0, max: 100, step: 0.01},
];
const outputFields: NumberSetting<ContextNumber>[] = [
    {key: 'outputTokens', label: '普通回复最大输出（token）', min: 256, max: 32768},
];
const compactFields: NumberSetting<ContextNumber>[] = [
    {key: 'thresholdPercent', label: '压缩触发阈值（%）', min: 50, max: 95, hint: '上下文占用达到此比例后触发压缩。'},
    {key: 'headroomTokens', label: '估算余量（token）', min: 256, max: 16384, hint: '为下一次模型请求预留空间。'},
    {key: 'retainPercent', label: '近期原文保留比例（%）', min: 5, max: 40, hint: '尽量保留这部分近期消息的原文。'},
    {key: 'summaryTokens', label: '摘要最大输出（token）', min: 256, max: 8192},
    {key: 'compactRetries', label: '压缩额外尝试次数', min: 0, max: 1},
    {key: 'overflowRetries', label: '超窗重组次数', min: 0, max: 1},
];

function NumberRows<K extends string>({fields, saved, draft, onChange, unpriced}: {
    fields: NumberSetting<K>[]; saved: Record<K, number>; draft?: NumberDraft<K>;
    onChange: (key: K, value: string) => void; unpriced?: boolean;
}) {
    const id = useId();
    return <>{fields.map(field => {
        const unavailable = unpriced && field.key === 'costUsd';
        const inputId = `${id}-${field.key}`;
        const hint = unavailable ? '此模型缺少计价配置。' : field.hint;
        return <div className="settings-row" key={field.key}>
            <div className="settings-label">
                <label htmlFor={inputId}>{field.label}</label>
                {hint && <small id={`${inputId}-hint`}>{hint}</small>}
            </div>
            <input id={inputId} type="number" required min={field.min} max={field.max} step={field.step ?? 1}
                disabled={unavailable} value={draft?.[field.key] ?? String(saved[field.key] / (field.factor ?? 1))}
                aria-describedby={hint ? `${inputId}-hint` : undefined}
                onChange={event => onChange(field.key, event.target.value)}/>
        </div>;
    })}</>;
}

function changedNumbers<K extends string>(fields: NumberSetting<K>[], draft: NumberDraft<K>) {
    return Object.fromEntries(fields.filter(field => draft[field.key] !== undefined)
        .map(field => [field.key, Number(draft[field.key]) * (field.factor ?? 1)]));
}

function SettingsActions({busy, message, error, onReset, resetLabel}: {
    busy: boolean; message: string; error: string; onReset: () => void; resetLabel: string;
}) {
    return <>
        <div className="settings-actions">
            {message && <span className="settings-note" role="status">{message}</span>}
            <button className="settings-button" type="button" onClick={onReset}>{resetLabel}</button>
            <button className="settings-button ink" type="submit">{busy ? '正在保存…' : '保存设置'}</button>
        </div>
        {error && <p className="settings-error" role="alert">{error}</p>}
    </>;
}

type Feedback = {scope: Scope; path: string; message: string; error: string};

export function RuntimeSettings({choice, section, active}: {choice?: Choice; section: SettingsSection; active: boolean}) {
    const [result, setResult] = useState<{path: string; view?: View; error?: string}>();
    const [budgetDraft, setBudgetDraft] = useState<NumberDraft<keyof Budget>>({});
    const [contextDrafts, setContextDrafts] = useState<Record<string, ContextDraft>>({});
    const [busy, setBusy] = useState(false);
    const [feedback, setFeedback] = useState<Feedback>();
    const [retry, reload] = useState(0);
    const mutation = useRef(false);
    const reading = useRef<AbortController | null>(null);
    const path = choice ? `/conversation-settings?${new URLSearchParams({provider: choice.provider, model: choice.model})}` : '';
    const latestPath = useRef(path);
    const displayed = result?.path === path ? result : undefined;
    const currentFeedback = feedback?.scope === section && (section === 'general' || feedback.path === path) ? feedback : undefined;
    const view = displayed?.view;
    const contextDraft = contextDrafts[path];

    useLayoutEffect(() => { latestPath.current = path; }, [path]);
    useEffect(() => {
        if (!active || !path) return;
        const controller = new AbortController();
        reading.current = controller;
        setResult({path});
        api<View>(path, {signal: controller.signal}).then(
            data => { if (!controller.signal.aborted) setResult({path, view: data}); },
            failure => { if (!controller.signal.aborted) setResult({path, error: errorMessage(failure)}); },
        );
        return () => {
            controller.abort();
            if (reading.current === controller) reading.current = null;
        };
    }, [active, path, retry]);

    async function change(scope: Scope, body: object, success: string) {
        if (mutation.current) return;
        mutation.current = true;
        setBusy(true);
        setFeedback(undefined);
        try {
            const updated = await api<View>(path, {
                method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body),
            });
            if (latestPath.current === path) {
                reading.current?.abort();
                setResult({path, view: updated});
            } else if (scope === 'general') reload(value => value + 1);
            if (scope === 'general') setBudgetDraft({});
            else setContextDrafts(previous => ({...previous, [path]: {}}));
            setFeedback({scope, path, message: success, error: ''});
        } catch (failure) {
            setFeedback({scope, path, message: '', error: errorMessage(failure)});
        } finally {
            mutation.current = false;
            setBusy(false);
        }
    }

    function editContext(draft: ContextDraft) {
        setFeedback(undefined);
        setContextDrafts(previous => ({...previous, [path]: {...previous[path], ...draft}}));
    }

    if (section !== 'general' && section !== 'context') return null;
    if (!choice) return <p className="settings-note">请在后端配置至少一个文本模型。</p>;
    if (!view) return displayed?.error ? <div>
        <p className="settings-error" role="alert">{displayed.error}</p>
        <button className="settings-button" type="button" onClick={() => reload(value => value + 1)}>重新加载</button>
    </div> : <p className="settings-note" role="status">正在加载设置…</p>;

    const priced = view.capacity?.inputPerMillion != null && view.capacity.outputPerMillion != null;
    const autoCompact = contextDraft?.autoCompact ?? view.context.autoCompact;
    const saving = {busy, message: currentFeedback?.message ?? '', error: currentFeedback?.error ?? ''};
    const saved = '已保存，将在新轮次生效。';

    if (section === 'general') {
        return <form className="settings-form" onSubmit={event => {
            event.preventDefault();
            const fields = priced ? budgetFields : budgetFields.filter(field => field.key !== 'costUsd');
            const budget = {...view.budget, ...changedNumbers(fields, budgetDraft)};
            void change(section, {budget}, saved);
        }}>
            <fieldset disabled={busy}>
                <legend>本人默认预算</legend>
                <div className="settings-card">
                    <NumberRows fields={budgetFields} saved={view.budget} draft={budgetDraft} unpriced={!priced}
                        onChange={(key, value) => {
                            setFeedback(undefined);
                            setBudgetDraft(previous => ({...previous, [key]: value}));
                        }}/>
                </div>
                <SettingsActions {...saving} onReset={() => void change(section, {resetBudget: true}, '已恢复部署默认预算。')}
                    resetLabel="恢复部署默认预算"/>
            </fieldset>
        </form>;
    }

    return <form className="settings-form" onSubmit={event => {
        event.preventDefault();
        const fields = autoCompact ? [...outputFields, ...compactFields] : outputFields;
        const context = {...view.context, ...changedNumbers(fields, contextDraft?.numbers ?? {}), autoCompact};
        void change(section, {context}, saved);
    }}>
        <h3>模型容量</h3>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label">
                    <strong>{choice.provider} · {choice.model}</strong>
                    {!view.capacity && <small>此模型需要在后端配置窗口和最大输出后才能启用。</small>}
                    {view.capacity && <small>模型窗口 {view.capacity.window.toLocaleString()} token ·
                        最大输出 {view.capacity.maxOutput.toLocaleString()} token</small>}
                    {view.effective && <small>当前生效阈值 {view.effective.trigger.toLocaleString()} token ·
                        近期保留目标 {view.effective.retain.toLocaleString()} token</small>}
                </div>
            </div>
        </div>
        <fieldset disabled={busy || !view.capacity}>
            <legend>输出与压缩</legend>
            <div className="settings-card">
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>自动压缩较早历史</strong>
                        <small>上下文接近阈值时，归纳较早的对话并保留近期原文。</small>
                    </div>
                    <button type="button" className="settings-switch" role="switch" aria-label="自动压缩较早历史"
                        aria-checked={autoCompact} onClick={() => editContext({autoCompact: !autoCompact})}/>
                </div>
                <NumberRows fields={outputFields} saved={view.context} draft={contextDraft?.numbers}
                    onChange={(key, value) => editContext({numbers: {...contextDraft?.numbers, [key]: value}})}/>
            </div>
            {autoCompact && <div className="settings-block">
                <h3>压缩参数</h3>
                <div className="settings-card">
                    <NumberRows fields={compactFields} saved={view.context} draft={contextDraft?.numbers}
                        onChange={(key, value) => editContext({numbers: {...contextDraft?.numbers, [key]: value}})}/>
                </div>
            </div>}
            <SettingsActions {...saving} onReset={() => void change(section, {resetContext: true}, '已恢复此模型的部署默认设置。')}
                resetLabel="恢复模型默认"/>
        </fieldset>
    </form>;
}

export function DraftAudienceForm() {
    const [label, setLabel] = useState('');
    const [pending, setPending] = useState(false);
    const [message, setMessage] = useState('');
    const [error, setError] = useState('');
    const request = useRef(false);
    const input = useRef<HTMLInputElement>(null);

    async function register(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        if (request.current) return;
        const name = label.trim();
        setMessage('');
        if (!name) {
            setError('请输入本地受众名称。');
            input.current?.focus();
            return;
        }
        request.current = true;
        setPending(true);
        setError('');
        try {
            const reader = await post<{label: string}>('/memory/draft-audiences', {label: name});
            setLabel('');
            setMessage(`已登记「${reader.label}」。可以在聊天中指定给这个受众起草。`);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            request.current = false;
            setPending(false);
        }
    }

    return <form className="settings-form" onSubmit={register}>
        <fieldset disabled={pending}>
            <legend>登记受众</legend>
            <div className="settings-card">
                <label className="settings-row">
                    <span className="settings-label"><strong>本地受众名称</strong></span>
                    <input ref={input} type="text" value={label} required maxLength={160} onChange={event => {
                        setLabel(event.target.value);
                        setError('');
                        setMessage('');
                    }}/>
                </label>
            </div>
            <div className="settings-actions">
                {message && <span className="settings-note" role="status">{message}</span>}
                <button className="settings-button ink" type="submit">{pending ? '正在登记…' : '登记受众'}</button>
            </div>
            {error && <p className="settings-error" role="alert">{error}</p>}
        </fieldset>
    </form>;
}
