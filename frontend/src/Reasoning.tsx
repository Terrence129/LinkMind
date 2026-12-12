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
    return <label className="model-picker">{label}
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

export function reasoningTitle(parts: ReasoningPart[]) {
    const state = parts.some(part => part.outcome === null) ? null : parts.at(-1)?.outcome;
    return state ? outcomes[state] ?? '思考过程' : '正在思考';
}

export function ReasoningText({parts}: {parts: ReasoningPart[]}) {
    return <>{parts.map(part => <div className="message-text" key={part.block}>{part.text}</div>)}</>;
}

// A reasoning start event carries no text. Keep it in the stream, never create an empty disclosure.
export function visibleReasoning(parts: ReasoningPart[]) {
    const byCall = new Map<string, ReasoningPart[]>();
    for (const part of parts) {
        if (!part.text?.trim()) continue;
        const key = part.turnId + ':' + part.call;
        const group = byCall.get(key);
        if (group) group.push(part);
        else byCall.set(key, [part]);
    }
    return [...byCall.values()].sort((a, b) => a[0].call - b[0].call);
}

export function ReasoningDetails({groups}: {groups: ReasoningPart[][]}) {
    return <>{groups.map(group => {
        const key = group[0].turnId + ':' + group[0].call;
        return <details className="reasoning-details" data-reasoning-call={key} key={key}>
            <summary>{reasoningTitle(group)}</summary>
            <ReasoningText parts={group}/>
        </details>;
    })}</>;
}
