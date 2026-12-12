export class ApiError extends Error {
    constructor(readonly status: number, message: string) {
        super(message);
    }
}

export async function api<T>(path: string, init: RequestInit = {}, timeoutMs?: number): Promise<T> {
    const timeout = AbortSignal.timeout(timeoutMs ?? (init.body instanceof FormData ? 45000 : 8000));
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
export type AvailableModel = Choice & {cloud?: boolean; reasoningEfforts?: string[]};
export type Conversation = {id: string; entry: 'CHAT' | 'MAIN'; title: string; updatedAt?: string};
export type Delivery = 'STEER' | 'QUEUE' | 'INTERRUPT_AND_SEND';
export type Submission = Choice & {
    clientMessageId: string; text: string; draftSelection?: {reader: string; start: number; end: number};
    requiredToolResult?: string; quote?: Quote;
    delivery?: Delivery; targetTurnId?: string; renderedThrough?: number; reasoningEffort?: string;
};
export type QueueItem = Choice & {messageId: string; turnId: string; version: number; text: string; reasoningEffort?: string | null};
export type Message = {
    id: string; turnId: string; sequence: number; role: 'user' | 'assistant';
    text: string; revision?: string; modelStep: number | null; clientMessageId: string | null;
};
export type Turn = Choice & {
    retryAttempt?: number;
    id: string; conversationId: string; state: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'INTERRUPTED';
    reason: string | null; cursor: number; resumedFrom?: string | null; reasoningEffort?: string | null;
};
export type ToolProgress = {
    operationId: string; turnId: string; step: number; tool: string;
    state: 'DISPATCHED' | 'SUCCEEDED' | 'SKIPPED' | 'FAILED' | 'UNKNOWN';
    reason: string | null;
    receipt: {rooms?: {name: string; hour: number; seats: number}[]; reserved?: boolean; reader?: string; draft?: string;
        status?: string; revision?: number; importId?: string} | null;
    memoryActivity?: {kind: MemoryActivityKind; count: number} | null;
};
export type MemoryActivityKind = 'READ' | 'ADD' | 'UPDATE' | 'FORGET';
export type MemoryCitation = {sourceId: string; quote: string; revision: number | null; pending: boolean};
export type MemoryActivityEntry = {id: string; operationId: string; kind: MemoryActivityKind;
    text: string; sources: MemoryCitation[]};
export type ReasoningPart = {turnId: string; call: number; block: string; text: string; outcome: string | null};
export type TurnView = {turn: Turn; replies: Message[]; tools: ToolProgress[]; reasoning?: ReasoningPart[]};
export type History = {conversation: Conversation; messages: Message[]; turns: Turn[]; tools?: ToolProgress[];
    queue?: QueueItem[]; reasoning?: ReasoningPart[]; archived?: boolean; parent?: {conversationId: string; messageId: string; cutoff: number} | null};
export type Transition = Pick<Turn, 'state' | 'reason'>;
export type StreamEvent = {sequence: number} & (
    | {kind: 'message'; payload: Message}
    | {kind: 'delta'; payload: {messageId: string; sequence: number; text: string}}
    | {kind: 'retry'; payload: {attempt: number; delayMs: number}}
    | {kind: 'accepted'; payload: {step: number; messageIds: string[]}}
    | {kind: 'tool'; payload: ToolProgress}
    | {kind: 'reasoning'; payload: ReasoningPart}
    | {kind: 'reasoningEnd'; payload: {call: number; outcome: string}}
    | {kind: 'state' | 'terminal'; payload: Transition}
);

export type Quote = {messageId: string; revision: string; start: number; end: number};

export type WorkAction = 'STEER' | 'QUEUE' | 'INTERRUPT_AND_SEND' | 'PAUSE' | 'RESUME';
export type WorkCommand = {operationId: string; version: number; action: WorkAction; text?: string; targetTurnId?: string};
export type WorkSource = {application: string; label: string; observeAll: boolean; threadId: string; title: string; kind: 'direct' | 'group';
    available: boolean; replyScope: string | null};
export type WorkItem = {
    wakeAt?: string | null;
    reading?: {from: string; until: string; batches: number; messages: number; finished: boolean; partial: boolean; current: boolean; awaitingReview: boolean} | null;
    id: string; title: string; state: 'ACTIVE' | 'WAITING' | 'PAUSED' | 'COMPLETED' | 'WITHDRAWN';
    version: number; question: string | null; eventKey: string | null; turnState: Turn['state']; reason: string | null;
    activeTurnId?: string | null; provider: string; model: string; reasoningEffort?: string | null; reasoning?: ReasoningPart[];
    deliveries: {id: string; version: number; kind: 'QUESTION' | 'RESULT' | 'REPLY' | 'HAND_BACK'; text: string}[];
    receipts: ToolProgress[];
    activity?: {id: string; turnId: string; text: string}[];
    inputs?: {sourceId: string; turnId: string | null; text: string; status: 'APPLIED' | 'QUEUED' | 'NOT_APPLIED' | 'RECEIVED'}[];
    queue?: QueueItem[];
    sources?: WorkSource[];
    questionSources?: {id: string; threadId: string; threadTitle: string}[];
};

export type SearchHit = {
    conversationId: string; title: string; archived: boolean; messageId: string | null; snippet: string; hitAt: string;
};
export type SearchPage = {hits: SearchHit[]; next: {before: string; beforeId: string} | null};
