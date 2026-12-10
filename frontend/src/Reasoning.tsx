import type {ReasoningPart} from './api';

const labels: Record<string, string> = {
    none: '关闭', low: '低', medium: '中', high: '高', xhigh: '很高', max: '最高',
};

export function effortLabel(effort?: string | null) {
    return effort ? labels[effort] ?? effort : '默认';
}

export function EffortPicker({options, value, change, disabled, label = '思考强度'}: {
    options: string[];
    value?: string | null;
    change: (value: string) => void;
    disabled?: boolean;
    label?: string;
}) {
    if (!options.length) return null;
    return <label className="model-picker effort-picker">{label}
        <select aria-label={label} value={value ?? ''} disabled={disabled} onChange={event => change(event.target.value)}>
            <option value="">默认</option>
            {options.map(effort => <option key={effort} value={effort}>{effortLabel(effort)}</option>)}
        </select>
    </label>;
}

const outcomes: Record<string, string> = {
    STEERED: '思考 · 已改向',
    CANCELLED_BY_USER: '思考 · 已停止',
    WORK_PAUSED: '思考 · 已暂停',
    WORK_REPLACED: '思考 · 已停止',
    WORK_WITHDRAWN: '思考 · 已停止',
    OUTPUT_TRUNCATED: '思考 · 达到输出上限',
    STREAM_CLOSED: '思考 · 连接中断',
    MODEL_CONNECTION_LOST: '思考 · 连接中断',
    MODEL_STEER_UNCERTAIN: '思考 · 改向送达待核对',
    STREAM_TIMEOUT: '思考 · 等待超时',
    TURN_TIMEOUT: '思考 · 达到时间上限',
};

export function ReasoningDetails({parts}: {parts: ReasoningPart[]}) {
    const byCall = new Map<string, ReasoningPart[]>();
    for (const part of parts) {
        const key = part.turnId + ':' + part.call;
        const group = byCall.get(key);
        if (group) group.push(part);
        else byCall.set(key, [part]);
    }
    return <>{[...byCall.entries()].map(([key, group]) => {
        const state = group.some(part => part.outcome === null) ? null : group.at(-1)?.outcome;
        const title = state ? outcomes[state] ?? '思考过程' : '正在思考';
        return <details className="reasoning-details" data-reasoning-call={key} key={key}>
            <summary>{title}</summary>
            {group.some(part => part.text)
                ? group.filter(part => part.text).map(part => <div className="message-text" key={part.block}>{part.text}</div>)
                : <p className="muted">此步骤没有可显示的思考内容。</p>}
        </details>;
    })}</>;
}
