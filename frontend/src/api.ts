export class ApiError extends Error {
    constructor(readonly status: number, message: string) {
        super(message);
    }
}

let currentOwner: string | undefined;

export function bindOwner(owner?: string) {
    currentOwner = owner;
}

export async function accountFetch(path: string, init: RequestInit) {
    const owner = currentOwner;
    const headers = new Headers(init.headers);
    if (owner) headers.set('X-LinkMind-Owner', owner);
    const response = await fetch('/api' + path, {...init, headers, cache: 'no-store'});
    if (response.status === 401 && owner && owner === currentOwner) {
        // An old poll may finish after a password change rotated the session cookie.
        const session = await fetch('/api/session', {
            headers: {'X-LinkMind-Owner': owner}, cache: 'no-store', signal: AbortSignal.timeout(4000),
        }).catch(() => null);
        if (!session?.ok && owner === currentOwner) window.dispatchEvent(new Event('linkmind-session-expired'));
    }
    return response;
}

export async function api<T>(path: string, init: RequestInit = {}, timeoutMs?: number): Promise<T> {
    return (await apiSnapshot<T>(path, init, timeoutMs)).data;
}

// Preserve the authorization marker from the same HTTP response, including empty lists.
export async function apiSnapshot<T>(path: string, init: RequestInit = {}, timeoutMs?: number) {
    const timeout = AbortSignal.timeout(timeoutMs ?? (init.body instanceof FormData ? 45000 : path.startsWith('/session') ? 30000 : 8000));
    const response = await accountFetch(path, {
        ...init,
        signal: init.signal ? AbortSignal.any([init.signal, timeout]) : timeout,
    });
    if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        throw new ApiError(response.status, typeof body.message === 'string' ? body.message : '请求失败，请重试');
    }
    const data = response.status === 204 || response.headers.get('content-length') === '0'
        ? undefined : await response.json();
    return {data: data as T, disclosure: response.headers.get('X-LinkMind-Work-Disclosure') ?? undefined};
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
export type WebSearchMode = 'AUTO' | 'SEARCH' | 'OFF';
export type WebSource = {site?: string; title: string; url: string; snippet: string; date?: string};
export type AvailableModel = Choice & {preferredEffort?: string | null; defaultEffort?: string | null; toolCalling?: boolean; webSearch?: boolean; cloud?: boolean; reasoningEfforts?: string[]};
export type Conversation = {id: string; entry: 'CHAT' | 'MAIN'; title: string; updatedAt?: string};
export type Delivery = 'STEER' | 'QUEUE' | 'INTERRUPT_AND_SEND';
export type WorkReference = {workId: string; version: number};
export type WorkTarget = WorkReference & {conversationId: string; renew?: boolean};
export type Submission = Choice & {
    workReference?: WorkReference;
    privateInputRefs?: string[]; resultSelection?: ResultSelection;
    clientMessageId: string; text: string; voiceClip?: string; attachments?: string[]; draftSelection?: {reader: string; start: number; end: number};
    webSearch?: WebSearchMode; requiredToolResult?: string; quote?: Quote;
    delivery?: Delivery; targetTurnId?: string; renderedThrough?: number; reasoningEffort?: string;
};
export type QueueItem = Choice & {messageId: string; turnId: string; version: number; text: string; reasoningEffort?: string | null};
export type Message = {
    id: string; turnId: string; sequence: number; role: 'user' | 'assistant';
    text: string; revision?: string; modelStep: number | null; clientMessageId: string | null;
};
export type Turn = Choice & {
    webSearch?: WebSearchMode | null; retryAttempt?: number;
    id: string; conversationId: string; state: 'QUEUED' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'INTERRUPTED';
    reason: string | null; cursor: number; resumedFrom?: string | null; reasoningEffort?: string | null;
};
export type ToolProgress = {
    operationId: string; turnId: string; step: number; tool: string;
    state: 'DISPATCHED' | 'SUCCEEDED' | 'SKIPPED' | 'FAILED' | 'UNKNOWN';
    reason: string | null;
    receipt: {query?: string; sources?: WebSource[]; truncated?: boolean; rooms?: {name: string; hour: number; seats: number}[]; reserved?: boolean; reader?: string; draft?: string;
        status?: string; detail?: string; revision?: number; importId?: string} | null;
    memoryActivity?: {kind: MemoryActivityKind; count: number} | null;
};
export type MemoryActivityKind = 'READ' | 'ADD' | 'UPDATE' | 'FORGET';
type MemoryCitation = {sourceId: string; quote: string; revision: number | null; pending: boolean};
export type MemoryActivityEntry = {id: string; operationId: string; kind: MemoryActivityKind;
    text: string; sources: MemoryCitation[]};
export type ReasoningPart = {turnId: string; call: number; block: string; text: string; outcome: string | null};
export type TurnView = {results?: ResultLink[]; turn: Turn; replies: Message[]; tools: ToolProgress[]; reasoning?: ReasoningPart[]};
export type EntryCapabilities = {
    send: boolean; fork: boolean; organize: boolean; delegate: boolean; work: boolean; notices: boolean;
    running: boolean; reason?: string | null;
};
export type History = {capabilities?: EntryCapabilities | null; results?: ResultLink[]; conversation: Conversation; messages: Message[]; turns: Turn[]; tools?: ToolProgress[]; externalRunningTurn?: string | null;
    queue?: QueueItem[]; reasoning?: ReasoningPart[]; archived?: boolean; parent?: {conversationId: string; messageId: string; cutoff: number} | null};
type Transition = Pick<Turn, 'state' | 'reason'>;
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

export type Quote = {messageId: string; revision: string; start: number; end: number; feedback?: true};

export type WorkAction = 'STEER' | 'QUEUE' | 'INTERRUPT_AND_SEND' | 'PAUSE' | 'RESUME';
export type WorkCommand = {operationId: string; version: number; action: WorkAction; text?: string; targetTurnId?: string};
export type WorkSource = {id?: string; application: string; label: string; observeAll: boolean; threadId: string; title: string; kind: 'direct' | 'group';
    available: boolean; replyScope: string | null};
export type WorkItem = {
    originConversationId?: string; originMessageId?: string | null; observation?: boolean;
    destinationKind?: 'OWNER_WEB' | 'CHANNEL'; goal?: string | null;
    scope?: {web: boolean; followUp: boolean; until: string | null; reads: string[]; current: boolean;
        quietStart?: string | null; quietEnd?: string | null; changesOnly?: boolean; events?: boolean; fixed?: boolean;
        confirmations?: {thread: string; senderId: string}[]; remindIfMissing?: boolean} | null;
    runs?: {id: string; scheduledFor: string | null; at: string; status: string; source: string}[];
    schedule?: import('./WorkSchedules').Schedule | null;
    wakeAt?: string | null;
    reading?: {from: string; until: string; batches: number; messages: number; finished: boolean; partial: boolean; current: boolean; awaitingReview: boolean} | null;
    id: string; title: string; state: 'ACTIVE' | 'WAITING' | 'PAUSED' | 'COMPLETED' | 'WITHDRAWN';
    version: number; question: string | null; eventKey: string | null; turnState: Turn['state'] | null; reason: string | null;
    activeTurnId?: string | null; provider: string; model: string; reasoningEffort?: string | null; reasoning?: ReasoningPart[];
    deliveries: {id: string; version: number; kind: 'QUESTION' | 'RESULT' | 'REPLY' | 'HAND_BACK'; text: string;
        createdAt?: string; result?: ResultLink | null}[];
    receipts: ToolProgress[];
    activity?: {id: string; turnId: string; text: string}[];
    inputs?: {sourceId: string; turnId: string | null; text: string; status: 'APPLIED' | 'QUEUED' | 'NOT_APPLIED' | 'RECEIVED'}[];
    queue?: QueueItem[];
    sources?: WorkSource[];
    questionSources?: {id: string; threadId: string; threadTitle: string}[];
};

type SearchHit = {
    conversationId: string; title: string; archived: boolean; messageId: string | null; snippet: string; hitAt: string;
};
export type SearchPage = {hits: SearchHit[]; next: {before: string; beforeId: string} | null};

export type ResultSelection = {resultId: string; rev: number; cellId?: {dataset: string; row: string; column: string}};
export type ResultLink = {
    messageId: string; messageRevision: string; turnId: string; resultId: string;
    boundRev: number; rev: number; headRev: number; status: 'base' | 'scenario' | 'ended' | 'expired';
    active: boolean; privacyEpoch: number; rightsEpoch: string; expiresAt: string; validUntil: string;
};
export type ResultColumn = {
    id: string; kind: 'text' | 'decimal' | 'date'; unit?: string; format: 'text' | 'decimal' | 'percent2' | 'date';
    label?: string; basis?: string;
};
export type ResultRow = {
    id: string; cells: Record<string, string | null>; missing?: Record<string, string>; evidence?: Record<string, string>;
};
export type ResultControl = {
    id: string; kind: 'number' | 'range' | 'select' | 'dateWindow' | 'action'; enabled: boolean;
    label?: string; unit?: string; value?: string; min?: string; max?: string; step?: string; choices?: string[]; reason?: string;
};
export type ResultNode = {id: string} & (
    | {kind: 'stack' | 'row' | 'disclosure'; children: string[]}
    | {kind: 'summary' | 'evidence'; bind: string}
    | {kind: 'table' | 'compare' | 'keyValue'; dataset: string; label: string; columns: string[]}
    | {kind: 'chart'; dataset: string; mark: 'line' | 'bar' | 'dot' | 'band' | 'rule'; x: string; y: string;
        group?: string; y2?: string; boundary?: string}
    | {kind: 'number' | 'range' | 'select' | 'dateWindow'; param: string; onInput: 'preview'; onCommit: 'apply'}
    | {kind: 'action'; action: 'apply' | 'end'}
);
export type ResultPlan = {version: 1; resultId: string; rev: number; root: string; nodes: ResultNode[]};
// Stable Row.id and Column.id within this authorized dataset and revision. Never indices.
export type ResultDataset = {columns: ResultColumn[]; rows: ResultRow[]; currentCell?: {row: string; column: string}};
export type Projection = {
    schemaVersion: 1; link: ResultLink; baseRef: string; asOf: string; freshness: string; hidden: boolean;
    sourceLabels: string[]; summaryMarkdown: string; copyText?: string;
    datasets: Record<string, ResultDataset>;
    controls: ResultControl[]; evidence: {id: string; label: string}[]; plan?: ResultPlan;
    research?: {researchId: string; expectedHead: number};
};
export type ResultInputs = {expectedRev: number; baseRef: string; privacyEpoch: number; inputs: Record<string, string>};
export type Command = ResultInputs & {
    commandId: string; kind: 'apply' | 'end' | 'refresh' | 'hide' | 'reveal' | 'save' | 'deleteResearch';
};
export type CommandReceipt = {
    commandId: string; state: 'registered' | 'running' | 'succeeded' | 'failed' | 'superseded' | 'unknown'; rev?: number;
};
export type ResultCheck = Pick<ResultLink, 'resultId' | 'rev' | 'messageId' | 'messageRevision' | 'privacyEpoch' | 'rightsEpoch'>;
export type ResultRecipient = {id: string; kind: 'direct' | 'group'; title: string};
export type ResultDetail = {
    id: string; text: string;
    breakdown?: {title: string; rows: {label: string; text: string}[]};
};
export type ResultOutput = {
    revision: number; privacyEpoch: number; purpose: 'copy' | 'print' | 'export' | 'sharePreview' | 'speech';
    format: 'text' | 'markdown'; destinationRef?: string;
};

function resultPath(link: ResultLink) {
    return '/turns/' + encodeURIComponent(link.turnId) + '/results/' + encodeURIComponent(link.resultId);
}

export const resultApi = {
    read: (link: ResultLink, signal?: AbortSignal) =>
        api<Projection>(resultPath(link) + '?revision=' + link.rev, {signal}),
    recipients: (link: ResultLink, signal?: AbortSignal) =>
        api<ResultRecipient[]>(resultPath(link) + '/recipients?revision=' + link.rev, {signal}),
    evidence: (link: ResultLink, item: string, signal?: AbortSignal) =>
        api<ResultDetail>(resultPath(link) + '/evidence/' + encodeURIComponent(item) + '?revision=' + link.rev, {signal}),
    preview: (link: ResultLink, change: ResultInputs & {requestSeq: number}, signal?: AbortSignal) =>
        post<{projection: Projection; requestSeq: number}>(resultPath(link) + '/preview', change, signal),
    command: (link: ResultLink, command: Command, signal?: AbortSignal) =>
        post<CommandReceipt>(resultPath(link) + '/commands', command, signal),
    status: async (link: ResultLink, commandId: string, signal?: AbortSignal) => {
        const owner = currentOwner;
        const path = resultPath(link) + '/commands/' + encodeURIComponent(commandId);
        const receipt = await api<CommandReceipt>(path, {signal});
        if (owner !== currentOwner) throw new DOMException('账号已切换', 'AbortError');
        // This endpoint only reconciles an existing local receipt. Never replay the original dispatch.
        return receipt.commandId === commandId && receipt.state === 'unknown' && !signal?.aborted
            ? post<CommandReceipt>(path, {}, signal) : receipt;
    },
    check: (conversationId: string, links: ResultCheck[], signal?: AbortSignal) =>
        post<ResultLink[]>('/conversations/' + encodeURIComponent(conversationId) + '/results/check',
            links.map(({resultId, rev, messageId, messageRevision, privacyEpoch, rightsEpoch}) =>
                ({resultId, rev, messageId, messageRevision, privacyEpoch, rightsEpoch})), signal),
    output: (link: ResultLink, request: ResultOutput, signal?: AbortSignal) =>
        post<{copyText: string}>(resultPath(link) + '/projections', request, signal),
};
