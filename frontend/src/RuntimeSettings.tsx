import {useEffect, useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, errorMessage, post} from './api';
import type {Choice} from './api';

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

const budgetFields = [
    ['maxSteps', '最多决策步数', 1, 1000],
    ['turnSeconds', '最长执行时间（分钟）', 1, 120],
    ['idleSeconds', '最长等待响应（秒）', 10, 600],
    ['toolParallelism', '安全工具并发数', 1, 16],
    ['costUsd', '估算费用上限（美元，0 为关闭）', 0, 100, 0.01],
] as const;

const contextFields = [
    ['thresholdPercent', '压缩触发阈值（%）', 50, 95],
    ['retainPercent', '近期原文保留比例（%）', 5, 40],
    ['outputTokens', '普通回复最大输出（token）', 256, 32768],
    ['headroomTokens', '估算余量（token）', 256, 16384],
    ['summaryTokens', '摘要最大输出（token）', 256, 8192],
    ['compactRetries', '压缩额外尝试次数', 0, 1],
    ['overflowRetries', '超窗重组次数', 0, 1],
] as const;

function DraftAudienceForm() {
    const [label, setLabel] = useState('');
    const [state, setState] = useState({pending: false, message: ''});
    async function register(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        setState({pending: true, message: ''});
        try {
            const reader = await post<{label: string}>('/memory/draft-audiences', {label: label.trim()});
            setLabel('');
            setState({pending: false, message: `已登记「${reader.label}」。可以在聊天中指定给这个受众起草。`});
        } catch (failure) {
            setState({pending: false, message: errorMessage(failure)});
        }
    }
    return <details>
        <summary>草稿受众</summary>
        <form onSubmit={register}>
            <label>本地受众名称<input value={label} required maxLength={160} disabled={state.pending}
                onChange={event => setLabel(event.target.value)}/></label>
            <p className="muted">登记名称后，可在私聊中指定允许写进草稿的内容。</p>
            <button disabled={state.pending || !label.trim()}>登记受众</button>
            <p role="status">{state.message}</p>
        </form>
    </details>;
}

export function RuntimeSettings({choice, onClose}: {choice: Choice; onClose: () => void}) {
    const dialog = useRef<HTMLDialogElement>(null);
    const [view, setView] = useState<View>();
    const [budget, setBudget] = useState<Budget>();
    const [context, setContext] = useState<Context>();
    const [busy, setBusy] = useState(false);
    const [message, setMessage] = useState('');
    const [error, setError] = useState('');
    const [attempt, setAttempt] = useState(0);
    const path = `/conversation-settings?${new URLSearchParams({provider: choice.provider, model: choice.model})}`;

    function apply(data: View) {
        setView(data);
        setBudget(data.budget);
        setContext(data.context);
    }

    useEffect(() => { dialog.current?.showModal(); }, []);
    useEffect(() => {
        const controller = new AbortController();
        setError('');
        api<View>(path, {signal: controller.signal}).then(apply).catch(failure => {
            if (!controller.signal.aborted) setError(errorMessage(failure));
        });
        return () => controller.abort();
    }, [path, attempt]);

    async function change(body: object, success: string) {
        setBusy(true);
        setError('');
        setMessage('');
        try {
            apply(await api<View>(path, {method: 'PUT', headers: {'Content-Type': 'application/json'}, body: JSON.stringify(body)}));
            setMessage(success);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setBusy(false);
        }
    }

    function save(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        void change({budget, context: view?.capacity ? context : undefined}, '已保存，将在新轮次生效。');
    }

    const priced = view?.capacity?.inputPerMillion != null && view?.capacity?.outputPerMillion != null;
    return <dialog className="runtime-settings" ref={dialog} onClose={onClose} aria-labelledby="runtime-title">
        <header><h2 id="runtime-title">执行设置</h2><button type="button" onClick={() => dialog.current?.close()}>关闭</button></header>
        {view && budget && context ? <form onSubmit={save}>
            <fieldset disabled={busy}>
                <legend>本人默认预算</legend>
                <div className="settings-grid">
                    {budgetFields.map(([key, label, min, max, step]) => <label key={key}>{label}
                        <input type="number" required min={min} max={max} step={step ?? 1}
                            disabled={key === 'costUsd' && !priced}
                            value={key === 'turnSeconds' ? budget[key] / 60 : budget[key]}
                            onChange={event => setBudget({...budget, [key]: event.target.value === '' ? '' :
                                Number(event.target.value) * (key === 'turnSeconds' ? 60 : 1)})}/>
                    </label>)}
                </div>
                {!priced && <p className="muted">此模型缺少计价配置。</p>}
                <button type="button" onClick={() => void change({resetBudget: true}, '已恢复部署默认预算。')}>恢复部署默认预算</button>
            </fieldset>
            <fieldset disabled={busy || !view.capacity}>
                <legend>{choice.provider} · {choice.model} 的上下文</legend>
                {!view.capacity && <p className="muted">此模型需要在后端配置窗口和最大输出后才能启用。</p>}
                {view.capacity && <p className="muted">模型窗口 {view.capacity.window.toLocaleString()} token ·
                    最大输出 {view.capacity.maxOutput.toLocaleString()} token</p>}
                {view.effective && <p className="muted">当前生效阈值 {view.effective.trigger.toLocaleString()} token ·
                    近期保留目标 {view.effective.retain.toLocaleString()} token</p>}
                <label className="settings-checkbox">
                    <input type="checkbox" checked={context.autoCompact}
                        onChange={event => setContext({...context, autoCompact: event.target.checked})}/>自动压缩较早历史
                </label>
                <div className="settings-grid">
                    {contextFields.map(([key, label, min, max]) => <label key={key}>{label}
                        <input type="number" required min={min} max={max}
                            value={context[key]} onChange={event => setContext({...context,
                                [key]: event.target.value === '' ? '' : Number(event.target.value)})}/>
                    </label>)}
                </div>
                <button type="button" onClick={() => void change({resetContext: true}, '已恢复此模型的部署默认设置。')}>恢复模型默认</button>
            </fieldset>
            {message && <p role="status">{message}</p>}
            {error && <p className="form-error" role="alert">{error}</p>}
            <button type="submit" className="primary" disabled={busy}>{busy ? '正在保存…' : '保存设置'}</button>
        </form> : error ? <div className="form-error" role="alert">{error}
            <button type="button" onClick={() => setAttempt(next => next + 1)}>重新加载</button></div>
            : <p role="status">正在加载设置…</p>}
        <DraftAudienceForm/>
    </dialog>;
}
