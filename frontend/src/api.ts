export class ApiError extends Error {
    constructor(readonly status: number, message: string) {
        super(message);
    }
}

export async function api<T>(path: string, init: RequestInit = {}): Promise<T> {
    const timeout = AbortSignal.timeout(8000);
    const response = await fetch('/api' + path, {
        ...init,
        cache: 'no-store',
        signal: init.signal ? AbortSignal.any([init.signal, timeout]) : timeout,
    });
    if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        throw new ApiError(response.status, typeof body.message === 'string' ? body.message : '请求失败，请重试');
    }
    if (response.status === 204 || response.headers.get('content-length') === '0') {
        return undefined as T;
    }
    return response.json() as Promise<T>;
}

export function post<T>(path: string, body?: unknown, signal?: AbortSignal) {
    return api<T>(path, {
        method: 'POST',
        headers: body === undefined ? undefined : {'Content-Type': 'application/json'},
        body: body === undefined ? undefined : JSON.stringify(body),
        signal,
    });
}

export function errorMessage(failure: unknown) {
    return failure instanceof ApiError ? failure.message : '连接中断，请重试';
}

export type Choice = {provider: string; model: string};
export type AvailableModel = Choice & {cloud?: boolean};
export type Conversation = {id: string; entry: 'CHAT' | 'MAIN'; title: string};
export type Submission = Choice & {clientMessageId: string; text: string; requiredToolResult?: string};
export type Message = {
    id: string; turnId: string; sequence: number; role: 'user' | 'assistant';
    text: string; modelStep: number | null; clientMessageId: string | null;
};
export type Turn = Choice & {
    id: string; conversationId: string; state: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'INTERRUPTED';
    reason: string | null; cursor: number; resumedFrom?: string | null;
};
export type ToolProgress = {
    operationId: string; turnId: string; step: number; tool: string;
    state: 'DISPATCHED' | 'SUCCEEDED' | 'SKIPPED' | 'FAILED' | 'UNKNOWN';
    reason: string | null;
    receipt: {rooms?: {name: string; hour: number; seats: number}[]; reserved?: boolean} | null;
};
export type History = {conversation: Conversation; messages: Message[]; turns: Turn[]; tools?: ToolProgress[]};
export type Transition = Pick<Turn, 'state' | 'reason'>;
export type StreamEvent = {sequence: number} & (
    | {kind: 'message'; payload: Message}
    | {kind: 'delta'; payload: {messageId: string; sequence: number; text: string}}
    | {kind: 'accepted'; payload: {step: number; messageIds: string[]}}
    | {kind: 'tool'; payload: ToolProgress}
    | {kind: 'state' | 'terminal'; payload: Transition}
);
