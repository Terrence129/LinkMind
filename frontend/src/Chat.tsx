import {useMedia} from './Media';
import {useResultSession} from './results/session';
import {validLink} from './results/schema';
import {alternateShortcut, followUpLabels, modifiedEnter, type ComposerPreferences} from './followUp';
import {Brand} from './Brand';
import {usePollingVisible, usePrivateVisible} from './usePolling';
import {Welcome, type AssistantState} from './AssistantSettings';
import {Player, ReadAloud, VoiceComposer, useVoice} from './Voice';
import type {Transcript} from './Voice';
import {reasons} from './turnReasons';
import {lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import type {FormEvent, KeyboardEvent, ReactNode} from 'react';
import {api, apiSnapshot, ApiError, errorMessage, post} from './api';
import {effortLabel} from './Reasoning';
import {PendingQueue, type QueueRequest} from './PendingQueue';
import {WorkItems} from './WorkItems';
import {TurnProcess} from './TurnProcess';
import {QuoteSelection} from './QuoteSelection';
import {useNotices} from './Notices';
import {ConnectorRequests, useConnectorReceipts} from './Connectors';
import {isWebTool, useWebSearch, WebActivity, MessageBody, WebSearchControl} from './WebSearch';
import {ModelControl} from './ModelControl';
import {MemoryIndicator} from './MemoryIndicator';
import {ActionMenu, CopyButton, Icon} from './WorkspaceControls';
import type {SettingsSection} from './SettingsDialog';
import type {AvailableModel, Choice, Delivery, EntryCapabilities, History, Message, Quote, ReasoningPart, StreamEvent, Submission, ToolProgress, Turn, TurnView, WorkTarget} from './api';

const MessageResult = lazy(() => import('./results/MessageResult'));

function mergeTools(previous: ToolProgress[], updates: ToolProgress[]) {
    const rows = new Map(previous.map(tool => [tool.operationId, tool]));
    for (const tool of updates) {
        const current = rows.get(tool.operationId);
        if (tool.state === 'DISPATCHED' && current && current.state !== 'DISPATCHED') continue;
        rows.set(tool.operationId, tool);
    }
    return [...rows.values()];
}

function mergeEvent(history: History, turnId: string, event: StreamEvent): History {
    const turn = history.turns.find(item => item.id === turnId);
    if (!turn || event.sequence <= turn.cursor) return history;
    let messages = history.messages;
    let tools = history.tools ?? [];
    let reasoning = history.reasoning ?? [];
    let transition = {};
    switch (event.kind) {
        case 'message':
            if (!messages.some(message => message.id === event.payload.id)) {
                messages = [...messages, event.payload];
            }
            break;
        case 'retry':
            transition = {retryAttempt: event.payload.attempt};
            break;
        case 'accepted': {
            transition = {retryAttempt: undefined};
            const {step, messageIds} = event.payload;
            messages = messages.map(message => messageIds.includes(message.id) ? {...message, modelStep: step} : message);
            break;
        }
        case 'delta': {
            const {messageId, sequence, text} = event.payload;
            const saved = messages.find(message => message.id === messageId);
            if (saved) {
                messages = messages.map(message => message.id === messageId ? {...message, text: message.text + text, revision: undefined} : message);
            } else {
                messages = [...messages, {id: messageId, turnId, sequence, role: 'assistant', text,
                    modelStep: null, clientMessageId: null}];
            }
            break;
        }
        case 'tool':
            tools = mergeTools(tools, [event.payload]);
            break;
        case 'reasoning': {
            const part = event.payload;
            const match = reasoning.find(item => item.turnId === turnId && item.call === part.call && item.block === part.block);
            reasoning = match ? reasoning.map(item => item === match ? {...item, text: item.text + part.text, outcome: null} : item)
                : [...reasoning, part];
            break;
        }
        case 'reasoningEnd': {
            const {call, outcome} = event.payload;
            reasoning = reasoning.map(item => item.turnId === turnId && item.call === call ? {...item, outcome} : item);
            break;
        }
        case 'terminal': {
            const outcome = event.payload.reason ?? event.payload.state;
            reasoning = reasoning.map(item => item.turnId === turnId && !item.outcome ? {...item, outcome} : item);
            transition = event.payload;
            break;
        }
        case 'state':
            transition = event.payload;
            break;
    }
    return {
        ...history,
        messages,
        tools,
        reasoning,
        turns: history.turns.map(item => item.id === turnId ? {...item, ...transition, cursor: event.sequence} : item),
    };
}

// Only a change to the restricted set needs another history request.
// Attaching the first, still readable receipt to an active stream is not a revocation.
function restricted(revision?: string) {
    return revision === 'clear' || revision === 'none' ? undefined : revision;
}

function useHistory(owner: string, conversationId: string) {
    const [history, setHistory] = useState<(History & {disclosure?: string}) | null>(null);
    const [error, setError] = useState('');
    const [reconnecting, setReconnecting] = useState(false);
    const [revision, setRevision] = useState(0);
    const generation = useRef(0);
    const channel = useRef<BroadcastChannel | null>(null);
    const turns = useMemo(() => new Map(history?.turns.map(turn => [turn.id, turn])), [history?.turns]);
    const observed = useRef<string | undefined>(undefined);
    const loaded = !!history;
    const disclosure = history?.disclosure;
    // An SSE tool may settle after the snapshot, before the next full response.
    const tracked = (!!disclosure && disclosure !== 'none') || !!history?.tools?.some(t =>
        t.state === 'SUCCEEDED' && ['read_work', 'accept_recurring_work', 'manage_work', 'manage_schedule'].includes(t.tool));
    const {active: visible} = usePrivateVisible(true);
    const suspended = tracked && !visible;
    const [checking, setChecking] = useState(false);
    const settlingTurns = [...new Set((history?.tools ?? []).filter(tool => {
        const turn = turns.get(tool.turnId);
        return tool.state === 'DISPATCHED' && turn && turn.state !== 'RUNNING' && turn.state !== 'QUEUED';
    }).map(tool => tool.turnId))].join(',');

    const reload = useCallback(() => {
        setRevision(++generation.current);
    }, []);

    const recheckHistory = useCallback((next: string | undefined, lost: boolean) => {
        const prior = observed.current;
        observed.current = next;
        if (!loaded || suspended) return;
        const changed = next !== undefined && restricted(next) !== restricted(checking ? prior : disclosure);
        if (!changed && !(lost && tracked)) return;
        // A second withdrawal while a read is pending must invalidate that read too.
        setChecking(true);
        reload();
    }, [loaded, disclosure, tracked, checking, suspended, reload]);

    useLayoutEffect(() => {
        if (!suspended) return;
        setChecking(true);
        reload();
    }, [suspended, reload]);

    useEffect(() => {
        if (typeof BroadcastChannel !== 'function') return;
        const broadcast = new BroadcastChannel(`linkmind.conversation.${owner}.${conversationId}`);
        broadcast.onmessage = reload;
        channel.current = broadcast;
        return () => {
            channel.current = null;
            broadcast.close();
        };
    }, [owner, conversationId]);

    function changed() {
        channel.current?.postMessage('changed');
        reload();
    }

    useEffect(() => {
        if (suspended) return;
        const initial = observed.current;
        const controller = new AbortController();
        const stale = () => controller.signal.aborted || revision !== generation.current;
        let source: EventSource | undefined;
        let retry: number | undefined;
        setError('');
        setReconnecting(false);

        async function open() {
            try {
                const {data: snapshot, disclosure} = await apiSnapshot<History>(
                    `/conversations/${conversationId}/messages`, {signal: controller.signal});
                if (stale() || snapshot.conversation.id !== conversationId) return;
                // The first work poll may have overtaken an older initial history request.
                if (disclosure && observed.current && initial !== observed.current &&
                    restricted(observed.current) !== restricted(disclosure)) {
                    reload();
                    return;
                }
                setHistory(previous => stale() ? previous : {...snapshot, disclosure});
                setChecking(previous => stale() ? previous : false);
                const active = snapshot.turns.find(turn => turn.state === 'RUNNING');
                if (!active) {
                    // An earlier submission may have moved behind another queue item.
                    if (snapshot.turns.some(turn => turn.state === 'QUEUED')) retry = window.setTimeout(reload, 350);
                    return;
                }
                let received = active.cursor;
                source = new EventSource(`/api/turns/${active.id}/events?after=${active.cursor}`);
                source.onopen = () => {
                    window.clearTimeout(retry);
                    retry = undefined;
                    if (!stale()) setReconnecting(false);
                };
                source.onerror = () => {
                    if (stale()) return;
                    setReconnecting(true);
                    // A lost terminal event may leave EventSource reconnecting forever.
                    retry ??= window.setTimeout(reload, source?.readyState === EventSource.CLOSED ? 1000 : 5000);
                };
                source.onmessage = ({data}) => {
                    if (stale()) return;
                    const event: StreamEvent = JSON.parse(data);
                    if (event.sequence <= received) return;
                    if (event.sequence !== received + 1) {
                        source?.close();
                        reload();
                        return;
                    }
                    received = event.sequence;
                    setHistory(previous => previous && !stale() ? mergeEvent(previous, active.id, event) : previous);
                    if (event.kind === 'terminal') {
                        source?.close();
                        reload();
                    }
                };
            } catch (failure) {
                if (!stale()) setError(errorMessage(failure));
            }
        }

        void open();
        return () => {
            controller.abort();
            source?.close();
            window.clearTimeout(retry);
        };
    }, [conversationId, revision, suspended, reload]);

    const pollingVisible = usePollingVisible();
    useEffect(() => {
        if (!pollingVisible || !settlingTurns || checking || suspended || revision !== generation.current) return;
        const controller = new AbortController();
        const stale = () => controller.signal.aborted || revision !== generation.current;
        let interval: number | undefined;
        async function readReceipts() {
            const results = await Promise.allSettled(settlingTurns.split(',').map(id =>
                api<{tools: ToolProgress[]}>(`/turns/${id}`, {signal: controller.signal})));
            if (stale()) return;
            const receipts = results.flatMap(result => result.status === 'fulfilled' ? result.value.tools : []);
            setHistory(previous => previous && !stale() ? {
                ...previous, tools: mergeTools(previous.tools ?? [], receipts),
            } : previous);
            interval = window.setTimeout(readReceipts, 900);
        }
        void readReceipts();
        return () => {
            controller.abort();
            window.clearTimeout(interval);
        };
    }, [conversationId, settlingTurns, pollingVisible, checking, suspended, revision]);

    const turnReads = useRef(new Map<string, number>());
    async function replaceTurn(id: string) {
        if (checking || suspended) return;
        const expected = revision;
        const n = (turnReads.current.get(id) ?? 0) + 1;
        turnReads.current.set(id, n);
        const view = await api<TurnView>('/turns/' + id);
        const stale = () => expected !== generation.current || n !== turnReads.current.get(id);
        if (stale() || view.turn.id !== id || view.turn.conversationId !== conversationId) return;
        setHistory(previous => !previous || stale() || previous.turns.some(t => t.id === id && t.cursor > view.turn.cursor) ? previous : ({
            ...previous,
            messages: [...previous.messages.filter(message => message.turnId !== view.turn.id || message.role !== 'assistant'),
                ...view.replies],
            results: [...(previous.results ?? []).filter(link => link.turnId !== id),
                ...(view.results ?? []).filter(link => link.turnId === id)],
            tools: [...(previous.tools ?? []).filter(t => t.turnId !== id), ...view.tools],
            reasoning: [...(previous.reasoning ?? []).filter(part => part.turnId !== view.turn.id), ...(view.reasoning ?? [])],
            turns: previous.turns.map(turn => turn.id === view.turn.id ? view.turn : turn),
        }));
    }

    // Only the server can determine which later replies depend on a withdrawn work read.
    // While rechecking, retain the user's messages and draft without reusing derived text or files.
    const masked = checking || suspended;
    const display = useMemo(() => history && masked ? {
        ...history, messages: history.messages.filter(message => message.role === 'user'),
        tools: [], reasoning: [], results: [],
    } : history, [history, masked]);
    return {history: display, masked, turns, error, reconnecting, reload, replaceTurn, changed, recheckHistory};
}

function readPending(key: string): Submission | null {
    try {
        const input: Submission | null = JSON.parse(sessionStorage.getItem(key) ?? 'null');
        return input?.privateInputRefs || input?.resultSelection ? null : input;
    } catch {
        return null;
    }
}

function messageStatus(message: Message, turn?: Turn) {
    if (message.modelStep === null && turn?.reason === 'MODEL_STEER_UNCERTAIN') return '送达待核对';
    if (message.modelStep !== null) return `已进入模型请求 · 第 ${message.modelStep} 步`;
    if (turn?.state === 'QUEUED') return '已收到 · 排队中';
    if (turn?.state === 'CANCELLED' || turn?.state === 'FAILED' || turn?.state === 'INTERRUPTED') return '已收到 · 模型未确认接收';
    return '已收到 · 等待模型';
}

export type ChatModelContext = {conversationId: string; main: boolean; choice?: AvailableModel; locked: boolean};

// The workspace supplies capabilities for the selected conversation. Only legacy
// histories rely on the old entry defaults; the server rechecks every action.
export type ChatAccess = Pick<EntryCapabilities, 'send' | 'fork' | 'organize' | 'work' | 'notices' | 'reason'>;

export function Chat({composerPreferences, access, assistant, releaseIntro, releasePrompt, clearPrompt, conversationId, owner, models, onActivity, navigate, focusMessage, focusRevision, focusDelivery, sidebarButton,
    openSettings, selectedModel, onSelectModel, onModelContext, organize, organizationVersion, openWorkActivity, openReceipt, workTarget, clearTarget}: {
    composerPreferences: ComposerPreferences; access?: ChatAccess;
    assistant: AssistantState;
    releaseIntro: ReactNode; releasePrompt?: string; clearPrompt: () => void;
    conversationId: string; owner: string; models: AvailableModel[]; onActivity: () => void;
    openReceipt: (id: string) => void;
    openWorkActivity: (workId: string) => void;
    focusDelivery: string | null;
    workTarget?: WorkTarget; clearTarget: () => void;
    navigate: (conversation: string, message?: string | null) => void; focusMessage: string | null; focusRevision: number; sidebarButton: ReactNode;
    openSettings: (section: SettingsSection) => void;
    selectedModel?: Choice; onSelectModel: (choice: Choice) => void; onModelContext: (context: ChatModelContext) => void;
    organize: (action: 'archive' | 'unarchive' | 'delete') => void; organizationVersion: number;
}) {
    const storageKey = `linkmind.pending.${owner}.${conversationId}`;
    const {history, masked, turns, error, reconnecting, reload, replaceTurn, changed, recheckHistory} = useHistory(owner, conversationId);
    const results = useResultSession(owner, conversationId, !!history?.results?.length, reload);
    const [pending, setPending] = useState(() => readPending(storageKey));
    const web = useWebSearch(owner, conversationId);
    const webMode = pending?.webSearch ?? web.mode;
    const [draft, setDraft] = useState(() => pending?.text ?? '');
    const [selectedRange, setSelectedRange] = useState<{start: number; end: number}>();
    const [draftReader, setDraftReader] = useState('');
    const [quote, setQuote] = useState<Quote | null>(pending?.quote ?? null);
    const [reference, setReference] = useState<(WorkTarget & {stale?: boolean}) | undefined>(() => pending?.workReference &&
        {...pending.workReference, conversationId});
    const [referenceTitle, setReferenceTitle] = useState('');
    const [editing, setEditing] = useState<{message: Message; text: string} | null>(null);
    const [forking, setForking] = useState(false);
    const forkRequest = useRef<{signature: string; operationId: string} | null>(null);
    const didFocus = useRef<number | null>(null);
    const [requiredToolResult, setRequiredToolResult] = useState<string | undefined>(pending?.requiredToolResult);
    const [sending, setSending] = useState(false);
    const stopKey = `linkmind.stop.${owner}.${conversationId}`;
    const [pendingStop, setPendingStop] = useState<{turnId: string; renderedThrough: number} | null>(() => {
        try { return JSON.parse(sessionStorage.getItem(stopKey) ?? 'null'); } catch { return null; }
    });
    const [frozen, setFrozen] = useState<Message[] | null>(null);
    const [queueBusy, setQueueBusy] = useState(false);
    const queueLock = useRef(false);
    const [stopping, setStopping] = useState(false);
    const [resuming, setResuming] = useState<string | null>(null);
    const rendered = useRef<History | null>(null);
    const stopLock = useRef(false);
    const [feedback, setFeedback] = useState('');
    const voice = useVoice(conversationId,history,setFeedback);
    const [recording,setRecording] = useState(false);
    const submitLock = useRef(false);
    const protectedBinding = useRef<Pick<Submission, 'privateInputRefs' | 'resultSelection'>>({});
    const scroller = useRef<HTMLDivElement>(null);
    const thread = useRef<HTMLElement>(null);
    const editor = useRef<HTMLTextAreaElement>(null);
    useEffect(() => {
        if (!releasePrompt || pending || draft.trim()) return;
        setDraft(releasePrompt);
        clearPrompt();
        editor.current?.focus();
    }, [releasePrompt, pending, draft]);
    const followTail = useRef(true);
    const [showLatest, setShowLatest] = useState(false);
    const receipts = useConnectorReceipts(conversationId, reload);
    const latestTurn = history?.turns.at(-1);
    const previousChoice = models.findIndex(model => latestTurn?.model === model.model && latestTurn?.provider === model.provider);
    const preferredChoice = models.findIndex(model => selectedModel?.model === model.model && selectedModel.provider === model.provider);
    const selected = preferredChoice >= 0 ? preferredChoice : Math.max(0, previousChoice);
    const choice = models[selected];
    const [effortChoice, setEffortChoice] = useState<Record<string, string>>({});
    const modelKey = choice ? choice.provider + '/' + choice.model : '';
    const preferredEffort = effortChoice[modelKey] ?? (previousChoice === selected ? latestTurn?.reasoningEffort : null)
        ?? (previousChoice < 0 && preferredChoice < 0 ? choice?.preferredEffort : null) ?? choice?.defaultEffort ?? '';
    const effort = choice?.reasoningEfforts?.includes(preferredEffort) ? preferredEffort : '';
    const sendingChoice = pending
        ? models.find(model => model.provider === pending.provider && model.model === pending.model) : choice;
    const frozenTurn = pendingStop?.turnId ?? (pending?.delivery === 'INTERRUPT_AND_SEND' ? pending.targetTurnId : undefined);
    const {messages, byTurn, bindings, active, notices, queue, queuedIds, resumed} = useMemo(() => {
        const queue = (history?.queue ?? []).filter(item => turns.get(item.turnId)?.state === 'QUEUED');
        const queuedIds = new Set(queue.map(item => item.turnId));
        const saved = history?.messages ?? [];
        const visible = frozenTurn && frozen ? [...saved.filter(m => m.turnId !== frozenTurn || m.role !== 'assistant'),
            ...frozen.filter(m => saved.some(row => row.id === m.id && row.text.startsWith(m.text)))] : saved;
        const messages = visible.filter(m => m.text && !queuedIds.has(m.turnId)).sort((a, b) => a.sequence - b.sequence);
        const byTurn = new Map<string, {first?: string; last?: string; reply?: string; tools: ToolProgress[]; thinking: ReasoningPart[]}>();
        for (const turn of turns.values()) byTurn.set(turn.id, {tools: [], thinking: []});
        for (const message of messages) {
            const row = byTurn.get(message.turnId);
            if (!row) continue;
            row.first ??= message.id;
            row.last = message.id;
            if (message.role === 'assistant') row.reply = message.id;
        }
        for (const tool of history?.tools ?? []) byTurn.get(tool.turnId)?.tools.push(tool);
        for (const part of history?.reasoning ?? []) byTurn.get(part.turnId)?.thinking.push(part);
        const bindings = new Map<string, NonNullable<History['results']>>();
        for (const link of history?.results ?? []) {
            if (!validLink(link)) continue;
            const links = bindings.get(link.messageId) ?? [];
            if (!links.some(l => l.resultId === link.resultId)) links.push(link);
            bindings.set(link.messageId, links);
        }
        const active = history?.turns.filter(t => t.state === 'QUEUED' || t.state === 'RUNNING') ?? [];
        const notices = history?.turns.filter(t => t.state === 'FAILED' || t.state === 'CANCELLED' || t.state === 'INTERRUPTED') ?? [];
        const resumed = new Set(history?.turns.map(t => t.resumedFrom));
        return {messages, byTurn, bindings, active, notices, queue, queuedIds, resumed};
    }, [history, turns, frozenTurn, frozen]);
    const running = active.find(turn => turn.state === 'RUNNING');
    const empty = !messages.length && !active.length && !notices.length;
    const steerChoice = models.find(model => model.provider === running?.provider && model.model === running.model);
    const externalRunning = running && history?.externalRunningTurn === running.id;
    const mainEntry = history?.conversation.entry === 'MAIN';
    const chatEntry = history?.conversation.entry === 'CHAT';
    const allowed: ChatAccess = access ?? history?.capabilities ?? {send: true, fork: chatEntry, organize: chatEntry, work: mainEntry, notices: mainEntry};
    const media = useMedia(conversationId, masked ? null : messages.length+':'+(history?.tools?.length??0),
        !allowed.send || !!pending || recording, setFeedback, results.revoked, focusComposer);
    const chosen = results.selection;
    const selection = chosen && history?.results?.some(link => validLink(link) && link.resultId === chosen.resultId
        && link.rev === chosen.rev && link.status !== 'expired' && Date.parse(link.expiresAt) > Date.now()) ? chosen : undefined;
    const localConflict = media.privateRefs && (media.ids || quote || reference || requiredToolResult || selectedRange && draftReader.trim());
    const quotedMessage = quote && messages.find(message => message.id === quote.messageId && message.revision === quote.revision);
    const referenceBlocked = reference && (!allowed.work || !referenceTitle || reference.stale) || quote && !quotedMessage;
    const hasInput = !referenceBlocked && !localConflict && (draft.trim() || !media.privateRefs && media.has);
    const canChooseDelivery = Boolean(hasInput && choice && !pending && !pendingStop && !sending);
    const {followUp, enter} = composerPreferences;
    const canSteer = !reference && !selection && !media.has && running && !externalRunning && steerChoice && running.webSearch === webMode;
    const primary = canSteer ? followUp : active.length ? 'QUEUE' : undefined;
    const alternate = canSteer ? (followUp === 'STEER' ? 'QUEUE' : 'STEER') : undefined;
    const requiresModifier = enter === 'always' || (enter === 'multiline' && draft.includes('\n'));
    const sendKey = requiresModifier ? modifiedEnter : 'Enter';
    const stoppingToSend = pending?.delivery === 'INTERRUPT_AND_SEND';
    const sendLabel = stoppingToSend ? (sending ? '正在确认停止并发送…' : '重试打断后发送')
        : sending ? '发送中…' : pending ? '重试发送' : primary ? followUpLabels[primary] : '发送';
    const stopMode = Boolean(running && !hasInput && !pending && !pendingStop);
    const canSend = allowed.send && !media.blocked && !sending && !pendingStop && Boolean(pending || (choice && hasInput));
    const isChoiceLocked = pending !== null;
    const outbound = useNotices(conversationId, allowed.notices, openReceipt);
    const displayTitle = (mainEntry && assistant.profile?.displayName) || history?.conversation.title;

    function invalidateReference() {
        if (pending || !reference || reference.stale) return;
        setReference(draft || media.has ? {...reference, stale: true} : undefined);
        setFeedback('任务已更新或结束，请重新选择。');
    }

    function amend(target: WorkTarget) {
        if (target.conversationId !== conversationId || !allowed.send) return;
        if (pending || media.privateRefs || quote || selection) {
            setFeedback('请先处理输入框中的引用、材料或待发送消息，再修改任务。');
        } else {
            setReferenceTitle('');
            setReference(target);
            setFeedback('');
        }
        focusComposer();
    }

    useEffect(() => {
        if (!workTarget || !allowed.send || !history) return;
        amend(workTarget);
        clearTarget();
    }, [workTarget, allowed.send, history]);

    useLayoutEffect(() => {
        onModelContext({conversationId, main: mainEntry, choice: sendingChoice ?? choice, locked: isChoiceLocked});
    }, [conversationId, mainEntry, choice, sendingChoice, isChoiceLocked, onModelContext]);

    useEffect(() => {
        if (organizationVersion) reload();
    }, [organizationVersion]);

    useEffect(() => {
        const confirmed=pending && history?.messages.find(message => message.clientMessageId === pending.clientMessageId);
        if (pending && confirmed) {
            if (!sending) voice.submitted(confirmed.turnId,Boolean(pending.voiceClip));
            sessionStorage.removeItem(storageKey);
            web.sent();
            setPending(null);
            if (pending.delivery === 'INTERRUPT_AND_SEND') setFrozen(null);
            media.clear();
            results.select(undefined);
            protectedBinding.current = {};
            setDraft('');
            setRequiredToolResult(undefined);
            setQuote(null);
            setReference(undefined);
            setFeedback('');
        }
    }, [history, pending, storageKey]);

    useLayoutEffect(() => {
        rendered.current = history;
        if (followTail.current && scroller.current) {
            scroller.current.scrollTop = scroller.current.scrollHeight;
        }
    }, [history]);

    useLayoutEffect(() => {
        if (!scroller.current || !thread.current) return;
        const update = () => {
            const element = scroller.current;
            if (!element) return;
            if (followTail.current) element.scrollTop = element.scrollHeight;
            setShowLatest(element.scrollHeight - element.scrollTop - element.clientHeight >= 64);
        };
        const observer = new ResizeObserver(update);
        observer.observe(scroller.current);
        observer.observe(thread.current);
        return () => observer.disconnect();
    }, []);

    useLayoutEffect(() => {
        if (!focusMessage || didFocus.current === focusRevision || !history) return;
        const target = scroller.current?.querySelector(`[data-message-id="${CSS.escape(focusMessage)}"]`);
        if (target instanceof HTMLElement) {
            didFocus.current = focusRevision;
            followTail.current = false;
            target.scrollIntoView({block: 'center'});
            target.focus({preventScroll: true});
        }
    }, [history, focusMessage, focusRevision]);

    function focusComposer() {
        editor.current?.focus({preventScroll: true});
    }

    function composerShortcut(event: KeyboardEvent<HTMLTextAreaElement>) {
        if (pending || event.nativeEvent.isComposing || event.keyCode === 229 || event.altKey) return;
        if (event.key === 'Escape' && running && !recording && !event.repeat
            && !document.querySelector(':popover-open, dialog[open]')) {
            event.preventDefault();
            stop(running);
            return;
        }
        if (event.key !== 'Enter') return;
        const modified = event.ctrlKey || event.metaKey;
        const invert = modified && event.shiftKey === (enter !== 'enter');
        if (!invert && (event.shiftKey || (requiresModifier && !modified))) return;
        event.preventDefault();
        if (!event.repeat) void send(invert && alternate ? alternate : primary);
    }

    async function branch(message: Message, text?: string) {
        if (!allowed.fork || !choice || !message.revision || forking) return;
        const input = {messageId: message.id, revision: message.revision,
            provider: choice.provider, model: choice.model, text, reasoningEffort: effort || undefined, webSearch: webMode};
        const signature = JSON.stringify(input);
        if (forkRequest.current?.signature !== signature) forkRequest.current = {signature, operationId: crypto.randomUUID()};
        setForking(true);
        setFeedback('');
        try {
            const result = await post<{conversationId: string}>(`/conversations/${conversationId}/fork`,
                {...input, operationId: forkRequest.current.operationId});
            onActivity();
            web.sent();
            navigate(result.conversationId);
        } catch (failure) {
            setFeedback(errorMessage(failure));
        } finally {
            setForking(false);
        }
    }

    function chooseQuote(ref: Quote) {
        if (ref.end - ref.start > 8000) {
            setFeedback('引用最多 8000 个字符，请缩短选区');
            return;
        }
        if (!messages.some(message => message.id === ref.messageId && message.revision === ref.revision)) {
            setFeedback('原消息已变化，请重新选择');
            return;
        }
        setQuote(ref);
        setFeedback('');
        focusComposer();
    }

    function handleSend(event: FormEvent) {
        event.preventDefault();
        void send(primary);
    }

    async function send(delivery?: Delivery,note?: Transcript) {
        const model = delivery === 'STEER' ? steerChoice : choice;
        if (!allowed.send || media.blocked || (!pending && referenceBlocked) || (!pending && media.privateRefs && (localConflict || note)) || submitLock.current || pendingStop || (recording && !note) || (!pending && (!(note?.text || hasInput) || !model))) return;
        if ((delivery === 'STEER' || delivery === 'INTERRUPT_AND_SEND') && !running) return;
        const targetTurnId = delivery === 'STEER' || delivery === 'INTERRUPT_AND_SEND' ? running?.id : undefined;
        const snapshot = rendered.current;
        const renderedThrough = delivery === 'INTERRUPT_AND_SEND'
            ? snapshot?.turns.find(item => item.id === targetTurnId)?.cursor ?? 0 : undefined;
        const input = pending ?? {
            provider: model!.provider, model: model!.model, clientMessageId: crypto.randomUUID(), text: note?.text ?? draft, voiceClip: note?.clip, attachments: media.ids,
            draftSelection: selectedRange && draftReader.trim() ? {reader: draftReader.trim(), ...selectedRange} : undefined,
            requiredToolResult, quote: quote ?? undefined, delivery, targetTurnId, renderedThrough,
            workReference: reference && {workId: reference.workId, version: reference.version},
            webSearch: webMode,
            reasoningEffort: delivery === 'STEER' ? undefined : effort || undefined,
        };
        if (!pending && delivery === 'INTERRUPT_AND_SEND') {
            setFrozen(snapshot?.messages.filter(message => message.turnId === targetTurnId && message.role === 'assistant') ?? []);
        }
        submitLock.current = true;
        setPending(input);
        setSending(true);
        setFeedback('');
        const replaces = input.delivery === 'INTERRUPT_AND_SEND';
        try {
            if (!pending) protectedBinding.current = {privateInputRefs: media.privateRefs, resultSelection: selection};
            const binding = protectedBinding.current;
            if (!binding.privateInputRefs && !binding.resultSelection) sessionStorage.setItem(storageKey, JSON.stringify(input));
            const receipt = await post<{turnId:string}>(`/conversations/${conversationId}/turns`, {...input, ...binding});
            voice.submitted(receipt.turnId,Boolean(input.voiceClip));
            if (replaces) {
                await replaceTurn(input.targetTurnId!).catch(() => undefined);
                setFrozen(null);
            }
            sessionStorage.removeItem(storageKey);
            web.sent();
            media.clear();
            results.select(undefined);
            protectedBinding.current = {};
            setDraft('');
            setDraftReader('');
            setSelectedRange(undefined);
            setPending(null);
            setRequiredToolResult(undefined);
            setQuote(null);
            setReference(undefined);
            followTail.current = true;
            changed();
            onActivity();
        } catch (failure) {
            if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(storageKey);
                setPending(null);
                protectedBinding.current = {};
                if (replaces) setFrozen(null);
                if (input.workReference && [403, 404, 409].includes(failure.status))
                    setReference(target => target && {...target, stale: true});
                setFeedback(errorMessage(failure));
                reload();
            } else {
                setFeedback('还没拿到发送回执，可以安全重试。');
                reload();
            }
        } finally {
            submitLock.current = false;
            setSending(false);
        }
    }

    const updateQueue: QueueRequest = async (path, body, onSuccess, onConflict) => {
        if (queueLock.current) return;
        queueLock.current = true;
        setQueueBusy(true);
        setFeedback('');
        try {
            await post(`/conversations/${conversationId}/${path}`, body);
            onSuccess();
        } catch (failure) {
            setFeedback(errorMessage(failure));
            if (failure instanceof ApiError && failure.status === 409) onConflict();
        } finally {
            queueLock.current = false;
            setQueueBusy(false);
            changed();
        }
    };

    async function confirmStop(input: {turnId: string; renderedThrough: number}) {
        if (stopLock.current) return;
        stopLock.current = true;
        setStopping(true);
        try {
            await post(`/turns/${input.turnId}/cancel`, {renderedThrough: input.renderedThrough});
            await replaceTurn(input.turnId);
            sessionStorage.removeItem(stopKey);
            setPendingStop(null);
            setFrozen(null);
            setFeedback('');
            changed();
        } catch (failure) {
            if (failure instanceof ApiError && failure.status >= 400 && failure.status < 500) {
                sessionStorage.removeItem(stopKey);
                setPendingStop(null);
                setFrozen(null);
                setFeedback(errorMessage(failure));
                reload();
            } else {
                setFeedback('停止尚未确认。连接恢复后会重试，也可现在重试。');
            }
        } finally {
            stopLock.current = false;
            setStopping(false);
        }
    }

    useEffect(() => {
        if (!pendingStop) return;
        const retry = () => {
            if (navigator.onLine) void confirmStop(pendingStop);
        };
        retry();
        const interval = window.setInterval(retry, 4000);
        window.addEventListener('online', retry);
        return () => {
            window.clearInterval(interval);
            window.removeEventListener('online', retry);
        };
    }, [pendingStop]);

    function stop(turn: Turn) {
        if (pendingStop || pending?.delivery === 'INTERRUPT_AND_SEND') return;
        const snapshot = rendered.current;
        const input = {turnId: turn.id, renderedThrough: snapshot?.turns.find(item => item.id === turn.id)?.cursor ?? 0};
        setFrozen(snapshot?.messages.filter(message => message.turnId === turn.id && message.role === 'assistant') ?? []);
        sessionStorage.setItem(stopKey, JSON.stringify(input));
        setPendingStop(input);
    }

    async function resume(turn: Turn) {
        if (resuming) return;
        const key = `linkmind.recovery.${owner}.${turn.id}`;
        const operationId = sessionStorage.getItem(key) ?? crypto.randomUUID();
        sessionStorage.setItem(key, operationId);
        setResuming(turn.id);
        setFeedback('');
        try {
            await post(`/turns/${turn.id}/resume`, {operationId});
            sessionStorage.removeItem(key);
            changed();
        } catch (failure) {
            setFeedback(errorMessage(failure));
        } finally {
            setResuming(null);
        }
    }

    function recovery(turn: Turn) {
        return <div key={turn.id} className="active-turn">
            <span role="status">{resumed.has(turn.id)
                ? '已创建恢复轮次' : reasons[turn.reason ?? 'WORKER_INTERRUPTED']}</span>
            {allowed.send && !resumed.has(turn.id) &&
                <button type="button" disabled={resuming !== null} onClick={() => void resume(turn)}>
                    {resuming === turn.id ? '正在恢复…' : '恢复本轮'}
                </button>}
        </div>;
    }

    return (
        <>
            <header className="thread-heading">
                {sidebarButton}
                <div className="thread-context">
                    <h1 id="chat-title" tabIndex={-1} title={displayTitle}>
                        {displayTitle ?? '对话'}{history?.archived && <small>已归档</small>}
                    </h1>
                </div>
                {(allowed.organize || choice) && <ActionMenu label="当前对话操作" vertical actions={[
                    ...(allowed.organize ? [
                        {label: history?.archived ? '取消归档' : '归档', icon: 'archive' as const,
                            run: () => organize(history?.archived ? 'unarchive' : 'archive')},
                        ...(chatEntry ? [{label: '删除对话', icon: 'trash' as const, danger: true, run: () => organize('delete')}] : []),
                    ] : []),
                    ...(choice ? [{label: '执行设置', icon: 'gear' as const, run: () => openSettings('general')}] : []),
                ]}/>}
            </header>
            <div className={`thread-scroll${empty ? ' thread-welcome' : ''}`}
                ref={scroller} onScroll={event => {
                    const element = event.currentTarget;
                    followTail.current = element.scrollHeight - element.scrollTop - element.clientHeight < 64;
                    setShowLatest(!followTail.current);
            }}>
                <section className="thread" aria-label="对话记录" ref={thread}>
                    {history?.parent && <button type="button" className="branch-origin"
                        onClick={() => navigate(history.parent!.conversationId, history.parent!.messageId)}>查看原对话</button>}
                    {error && <div className="notice" role="alert">{error} <button onClick={reload}>重新加载</button></div>}
                    {!history && !error && <p className="empty" role="status">正在打开对话…</p>}
                    {history && empty && <div className="welcome-brand"><Brand writing/></div>}
                    {history && empty &&
                        (allowed.send && mainEntry && assistant.profile && !assistant.profile.introduced
                            ? <Welcome assistant={assistant} disabled={!!pending || !!draft.trim() || !!quote}
                                compose={text => {setDraft(text); focusComposer();}} configure={() => openSettings('assistant')}/>
                            : <p className="empty">发条消息，开始对话。</p>)}
                    {messages.map(message => {
                        const turn = turns.get(message.turnId);
                        const row = byTurn.get(message.turnId);
                        const receipt = message.role === 'user' && message.clientMessageId && receipts.has(message.clientMessageId);
                        const closesTurn = row?.last === message.id;
                        const lastReply = row?.reply;
                        const settled = turn && !['RUNNING', 'QUEUED'].includes(turn.state);
                        const tools = row?.tools ?? [];
                        const links = message.role === 'assistant' && turn?.state === 'COMPLETED' && turn.reason !== 'FORK_SEED'
                            ? bindings.get(message.id)?.filter(l => l.turnId === message.turnId && l.messageRevision === message.revision)
                            : undefined;
                        const process = row?.first === message.id &&
                            <TurnProcess tools={tools.filter(tool => !isWebTool(tool))}
                                thinking={row.thinking}
                                settledWithReply={Boolean(settled && lastReply)} refreshKey={messages.length}
                                disabled={pending !== null} selected={requiredToolResult} select={setRequiredToolResult}/>;
                        return <div key={message.id} className={`message-block${settled ? '' : ' message-arriving'}`}>
                            {message.role === 'assistant' && process}
                            {receipt ? <details className="cx-receipt" data-message-id={message.id} tabIndex={-1}>
                                <summary>应用连接回执</summary><div className="message-text">{message.text}</div>
                            </details> : <article className={`message ${message.role}`} data-message-id={message.id}
                                data-state={turn?.state} tabIndex={-1}>
                                <div className="sr-only">{message.role === 'user' ? '你' : (mainEntry && assistant.profile?.displayName) || 'LinkMind'}</div>
                                {lastReply === message.id && <MemoryIndicator turnId={message.turnId} tools={tools}/>}
                                {media.render(message.id,lastReply===message.id?message.turnId:undefined)}
                                {voice.has(message) && <Player label={message.role==='user'?'我的语音':'语音回复'}
                                    src={'/api/voice/web/'+conversationId+'/'+message.id}/>}
                                {voice.has(message) && message.role==='user' ? <details className="voice-text">
                                    <summary>查看转写</summary><div className="message-text">{message.text}</div></details> :
                                <div className="message-text message-markdown" data-quote-source={settled && message.revision ? message.id : undefined}
                                    data-revision={message.revision}><MessageBody text={message.text}
                                        tools={message.role === 'assistant' ? row?.tools : undefined}/></div>}
                                {links?.map(link => <Suspense key={link.resultId} fallback={<p role="status">正在打开结果…</p>}>
                                    <MessageResult link={link} session={results} canSelect={allowed.send && !pending}
                                        onSelect={value => {results.select(value); focusComposer();}}/>
                                </Suspense>)}
                                {message.role === 'user' && message.modelStep !== 1 && <div className="message-status">{messageStatus(message, turn)}</div>}
                                {settled && <div className="message-actions" role="group"
                                    aria-label={message.role === 'assistant' ? '回复操作' : '消息操作'}>
                                    {!links?.length && <CopyButton label={message.role === 'assistant' ? '复制回复' : '复制消息'} text={() => message.text}/>}
                                    {message.role === 'assistant' && message.revision && message.text.trim() &&
                                        message.text.length <= 8000 && turn.state === 'COMPLETED' &&
                                        <button type="button" className="icon-button" aria-label="纠正这条回复"
                                            title="告诉助手这次或以后怎么改" disabled={!!pending || !!quote || !!media.privateRefs}
                                            onClick={() => chooseQuote({messageId: message.id, revision: message.revision!,
                                                start: 0, end: message.text.length, feedback: true})}><Icon name="quote"/></button>}
                                    {!links?.length && message.role==='assistant' && turn.state==='COMPLETED' && message.revision &&
                                        <ReadAloud message={message} conversation={conversationId} enabled={voice.enabled}
                                            settings={()=>openSettings('voice')}/>}
                                    {allowed.fork && message.revision && message.role === 'user' && <button type="button" className="icon-button" disabled={forking}
                                        aria-label="修改消息" title="修改消息"
                                        onClick={() => setEditing({message, text: message.text})}><Icon name="pencil"/></button>}
                                    {allowed.fork && message.revision && message.role === 'assistant' && turn.reason !== 'FORK_SEED' &&
                                        <button type="button" className="icon-button" disabled={forking || !choice}
                                            aria-label="重新生成" title="在新对话中重新生成" onClick={() => void branch(message)}><Icon name="rewind"/></button>}
                                    {closesTurn && message.role === 'assistant' && <WebActivity tools={tools}/>}
                                </div>}
                                {editing?.message.id === message.id && <div className="message-editor">
                                    <label htmlFor="edit-message">修改内容</label>
                                    <textarea id="edit-message" value={editing.text} rows={4} maxLength={20000}
                                        onChange={event => setEditing({...editing, text: event.target.value})}/>
                                    <button disabled={forking || !editing.text.trim()} onClick={() => void branch(message, editing.text)}>
                                        从修改处继续
                                    </button>
                                    <button onClick={() => setEditing(null)}>取消修改</button>
                                </div>}
                            </article>}
                            {message.role === 'user' && process}
                            {closesTurn && !(settled && message.role === 'assistant')
                                && <WebActivity tools={tools}/>}
                            {allowed.notices && closesTurn && outbound.receipts(message.turnId)}
                            {closesTurn && turn?.state === 'INTERRUPTED' && recovery(turn)}
                            {closesTurn && turn?.reason && turn.state !== 'COMPLETED' && turn.state !== 'INTERRUPTED' &&
                                <p className="turn-notice" role="status">{reasons[turn.reason] ?? '回复未完成'}</p>}
                            {closesTurn && (turn?.reason === 'OUTPUT_TRUNCATED' || turn?.reason === 'MATERIAL_UNAVAILABLE') &&
                                <button type="button" disabled={pending !== null || Boolean(draft.trim())} onClick={() => {
                                    setDraft(messages.filter(item => item.turnId === turn.id && item.role === 'user').at(-1)?.text ?? '');
                                    if (turn.reason === 'MATERIAL_UNAVAILABLE') setRequiredToolResult(undefined);
                                    focusComposer();
                                }}>{turn.reason === 'OUTPUT_TRUNCATED' ? '调整强度并重试' : '移除回执并编辑'}</button>}
                        </div>;
                    })}
                    {notices.filter(turn => turn.state === 'INTERRUPTED' && !byTurn.get(turn.id)?.first).map(recovery)}
                    {notices.filter(turn => turn.state !== 'INTERRUPTED' && !byTurn.get(turn.id)?.first)
                        .map(turn => <p key={turn.id} className="turn-notice" role="status">{reasons[turn.reason ?? ''] ?? '回复未完成'}</p>)}
                    {pendingStop && <div className="active-turn" role="status">
                        <span>{stopping ? '正在确认停止…' : '停止尚未确认'}</span>
                        <button type="button" disabled={stopping} onClick={() => void confirmStop(pendingStop)}>重试停止</button>
                    </div>}
                    {reconnecting && <p className="muted" role="status">正在重新连接回复…</p>}
                    {allowed.send && !active.length && !draft && releaseIntro}
                    {allowed.work && <WorkItems owner={owner} conversationId={conversationId} models={models} amend={amend}
                        reference={reference} invalidate={invalidateReference} title={setReferenceTitle} recheckHistory={recheckHistory}
                        openActivity={openWorkActivity} focusDelivery={focusDelivery} focusRevision={focusRevision}
                        onLocate={() => {followTail.current = false;}}/>}
                    {allowed.notices && outbound.prompts}
                    {history && allowed.send && <ConnectorRequests conversationId={conversationId} changed={changed}/>}
                </section>
            </div>
            {allowed.send && !pending && !media.privateRefs && <QuoteSelection thread={thread} onQuote={chooseQuote}/>}
            <div className="chat-dock">
                {showLatest && <button className="return-latest" type="button" onClick={event => {
                    const element = scroller.current;
                    if (!element) return;
                    followTail.current = true;
                    element.scrollTop = element.scrollHeight;
                    setShowLatest(false);
                    if (event.detail === 0) {
                        const articles = element.querySelectorAll<HTMLElement>('article[data-message-id]');
                        (articles[articles.length - 1] ?? editor.current)?.focus({preventScroll: true});
                    }
                }}>回到最新<Icon name="arrowDown"/></button>}
                <div className="active-turns">
                    {active.filter(turn => !queuedIds.has(turn.id)).map(turn => <div key={turn.id} className="active-turn" data-turn-id={turn.id}>
                        <span role="status">{turn.state === 'QUEUED' ? '排队中'
                            : turn.retryAttempt ? '模型暂时不可用，正在第 ' + turn.retryAttempt + ' 次重试'
                            : byTurn.get(turn.id)?.tools.some(tool => tool.state === 'DISPATCHED') ? '正在执行工具'
                            : byTurn.get(turn.id)?.thinking.some(part => !part.outcome) ? '正在思考'
                            : byTurn.get(turn.id)?.reply ? '正在生成'
                            : '等待模型'} · {turn.model} · {effortLabel(turn.reasoningEffort)}</span>
                        {(turn.state === 'QUEUED' || !stopMode) && <button type="button" disabled={pendingStop !== null || pending?.delivery === 'INTERRUPT_AND_SEND'} onClick={() => stop(turn)}>
                            {turn.state === 'QUEUED' ? '取消排队' : '停止生成'}
                        </button>}
                    </div>)}
                </div>
                {!allowed.send ? <p className="composer-notice" role="status">{allowed.reason || '此对话暂时只可查阅。'}</p> : <>
                <PendingQueue queue={queue} busy={queueBusy} request={updateQueue} turns={turns}
                    running={externalRunning ? undefined : running}/>
                {feedback && <p className="composer-notice form-error" role="alert">{feedback}</p>}
                {releasePrompt && (pending || draft.trim()) && <p className="muted">
                    已保留原消息。清空后可填入版本问题。 <button onClick={clearPrompt}>取消填入</button></p>}
                {reference && <div className="quote-preview" role="group" aria-label="引用任务">
                    <Icon name="activity"/><blockquote>{reference.stale || !allowed.work ? '已失效 · 原任务'
                        : referenceTitle || '正在核对原任务…'}</blockquote>
                    <button type="button" disabled={!!pending} className="work-activity-link"
                        onClick={() => openWorkActivity(reference.workId)}>查看任务</button>
                    <button type="button" className="icon-button" disabled={!!pending} aria-label="移除任务引用"
                        onClick={() => {setReference(undefined); setFeedback(''); focusComposer();}}><Icon name="close"/></button>
                </div>}
                {quote && <div className="quote-preview" role="group" aria-label={quote.feedback ? '纠正回复' : '引用内容'}>
                    <Icon name="quote"/>
                    <blockquote>{quotedMessage?.text.slice(quote.start, quote.end) ?? '引用原文暂不可用'}</blockquote>
                    <button type="button" className="icon-button" disabled={pending !== null} title="移除引用" aria-label="移除引用"
                        onClick={() => {setQuote(null); focusComposer();}}><Icon name="close"/></button>
                </div>}
                {selection && <div className="quote-preview" role="group" aria-label="引用结果">
                    <Icon name="quote"/><span>引用第 {selection.rev} 版{selection.cellId ? '中的所选数据' : '结果'}</span>
                    <button type="button" className="icon-button" disabled={!!pending} aria-label="移除结果引用"
                        onClick={() => {results.select(undefined); focusComposer();}}><Icon name="close"/></button>
                </div>}
                <form className="composer" onSubmit={handleSend}
                    onDragOver={e=>{if (e.dataTransfer.types.includes('Files')) e.preventDefault();}}
                    onDrop={e=>{if (e.dataTransfer.files.length) {e.preventDefault();media.add(e.dataTransfer.files);}}}
                    onPaste={e=>{if (e.clipboardData.files.length) {e.preventDefault();media.add(e.clipboardData.files);}}}>
                    {media.uploads}
                    {localConflict && <p className="composer-notice form-error" role="status">
                        请将本机材料与普通附件、文字或任务引用、回执和对外草稿分开发送。
                    </p>}
                    <label htmlFor="message" className="sr-only">消息</label>
                    <textarea id="message" ref={editor} placeholder={reference?.stale ? '请移除或重新选择任务' : reference ? '想怎么调整这项任务？' : quote?.feedback ? '这次怎么改？以后也要这样吗？' :
                        media.privateRefs ? '想用这份材料核对什么？' : '输入消息…'} value={draft} maxLength={20000} rows={1} enterKeyHint="send"
                        onKeyDown={composerShortcut}
                        onSelect={event => {
                            const {selectionStart: start, selectionEnd: end} = event.currentTarget;
                            if (end > start) setSelectedRange({start, end});
                        }}
                        onChange={event => {
                            setDraft(event.target.value);
                            setSelectedRange(undefined);
                            setDraftReader('');
                        }} readOnly={pending !== null}/>
                    {selectedRange && !pending && (!media.privateRefs || draftReader) && <details className="draft-selection">
                        <summary>用选中文字生成对外草稿</summary>
                        <blockquote>{draft.slice(selectedRange.start, selectedRange.end)}</blockquote>
                        <label>此次草稿的受众<input value={draftReader} maxLength={160}
                            onChange={event => setDraftReader(event.target.value)}/></label>
                        <button type="button" onClick={() => {setSelectedRange(undefined); setDraftReader('');}}>移除选区</button>
                    </details>}
                    {requiredToolResult && <div className="tool-status">
                        <span role="status">将带入已选回执</span>
                        <button type="button" disabled={pending !== null} onClick={() => setRequiredToolResult(undefined)}>移除回执</button>
                    </div>}
                    <div className="composer-actions">
                        {media.picker}
                        <WebSearchControl available={Boolean(sendingChoice?.webSearch)} mode={webMode}
                            disabled={isChoiceLocked} select={mode => {web.select(mode); focusComposer();}}/>
                        <ModelControl models={models} choice={sendingChoice} disabled={isChoiceLocked}
                            select={onSelectModel} effort={pending?.reasoningEffort ?? effort} focusComposer={focusComposer}
                            changeEffort={value => setEffortChoice(previous => ({...previous, [modelKey]: value}))}/>
                        <VoiceComposer conversation={conversationId} editor={editor} blocked={!!pending || !!pendingStop || sending}
                            canRecordNote={Boolean(choice && !draft && !active.length && !pending && !media.privateRefs)} enabled={voice.enabled}
                            settings={()=>openSettings('voice')} report={setFeedback} busy={setRecording}
                            insert={text=>{setDraft(text);setSelectedRange(undefined);setDraftReader('');}}
                            send={note=>void send('QUEUE',note)}/>
                        {running && canChooseDelivery && !recording && <ActionMenu label="更多发送方式" actions={[
                            ...(alternate ? [{label: followUpLabels[alternate], icon: 'send' as const, run: () => void send(alternate)}] : []),
                            {label: '打断后发送', icon: 'stop', danger: true, run: () => void send('INTERRUPT_AND_SEND')},
                        ]}/>}
                        {stopMode && running ? <button type="button" className="send-round stop" title="停止生成" aria-label="停止生成"
                            onClick={event => {if (event.detail <= 1) stop(running);}}><Icon name="stop"/></button>
                            : <button className="send-round" type="submit" title={primary === 'STEER' && !pending ? `${sendLabel} · ${running?.model} · ${effortLabel(running?.reasoningEffort)}` : sendLabel}
                                aria-label={sendLabel} disabled={!canSend}>
                                <Icon name="send"/>
                            </button>}
                    </div>
                </form>
                <div className="composer-hint">
                    <span className="composer-keys">
                        {sendKey} {sendLabel}
                        {alternate && !pending && ` · ${alternateShortcut(enter)} ${followUpLabels[alternate]}`}
                        {' · Shift+Enter 换行'}
                    </span>
                    <span>{!models.length ? '请在后端配置至少一个文本模型。' : sendingChoice?.cloud
                        ? <span id="model-disclosure">本轮会将允许使用的对话内容发送给所选云模型。</span> : null}</span>
                </div>
                </>}
            </div>
        </>
    );
}
