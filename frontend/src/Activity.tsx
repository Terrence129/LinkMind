import {formatDateTime} from './dateTime';
import {NewObservation, ObservationSettings, ScheduleControls} from './WorkSchedules';
import {reasons} from './turnReasons';
import {useContext, useLayoutEffect, useRef, useState} from 'react';
import type {ReactNode} from 'react';
import {api, errorMessage} from './api';
import type {AvailableModel, Conversation, ToolProgress, WorkItem, WorkSource, WorkTarget} from './api';
import {toolStatus} from './TurnProcess';
import {DirectoryStatus, ChannelQuestion, channelRecordStatus} from './Channel';
import type {ChannelRecord, ChannelStatus} from './Channel';
import type {ChannelLocation} from './ChannelView';
import {WorkCard, workStateLabel, useWorkDisclosure} from './WorkItems';
import {AssistantStopped} from './AssistantSettings';
import {NoticeDetail, noticeState} from './Notices';
import {ConnectorActivity, ConnectorRequests} from './Connectors';
import {Icon} from './WorkspaceControls';
import {usePolling, usePrivatePolling} from './usePolling';
import {MessageBody} from './WebSearch';

const tabs = {pending: '待我处理', watching: '正在关注', log: '记录'} as const;
type Tab = keyof typeof tabs;
type Open = (destination: ActivityLocation) => void;
type OpenChat = (id: string, message?: string | null, delivery?: string) => void;
type OpenChannel = (destination: ChannelLocation) => void;
type Application = string;
export type ActivityLocation = {tab: Tab; work?: string; entry?: string; app?: Application; thread?: string};

export function activityLocation(): ActivityLocation | null {
    const query = new URLSearchParams(location.search);
    const tab = query.get('activity');
    if (tab !== 'pending' && tab !== 'watching' && tab !== 'log') return null;
    const app = query.get('app');
    return {tab, work: query.get('work') ?? undefined, entry: query.get('entry') ?? undefined,
        thread: query.get('thread') ?? undefined, app: app || undefined};
}

type WorkRecord = Omit<ChannelRecord, 'application' | 'turn' | 'turnState' | 'threadId' | 'threadKind' | 'canAnswer'> & {
    application: 'assistant'; turn: null; turnState: null; threadId: null; threadKind: null; canAnswer: false;
};
type ActivityRecord = ChannelRecord | WorkRecord;
type Cursor = {before: string; beforeId: string};
type Page = {entries: ActivityRecord[]; next: Cursor | null};
type Filters = {
    applications: {application: string; label: string}[];
    threads: {id: string; title: string; kind: ChannelRecord['threadKind']}[];
    work: {id: string; title: string}[];
};

const workRecordLabels: Record<string, string> = {QUESTION: '事项请示', RESULT: '事项结果', REPLY: '你的答复', HAND_BACK: '交回原对话'};

function isOpen(item: WorkItem) {
    return item.state !== 'COMPLETED' && item.state !== 'WITHDRAWN';
}

function modelFor(item: WorkItem, models: AvailableModel[]) {
    return models.find(model => item.model === model.model && item.provider === model.provider);
}

function Empty({children, action}: {children: ReactNode; action?: ReactNode}) {
    return <div className="activity-empty"><p>{children}</p>{action}</div>;
}

function Wait({data, error, retry}: {data: unknown; error?: string; retry: () => void}) {
    if (error) return <div className="activity-error"><p role="alert">{error}</p><button type="button" onClick={retry}>重新读取</button></div>;
    return data === undefined ? <p className="muted" role="status">正在读取…</p> : null;
}

function OriginLink({item, onChat}: {item: WorkItem; onChat: OpenChat}) {
    const {originConversationId, originMessageId} = item;
    return originConversationId ? <button type="button" onClick={() => onChat(originConversationId, originMessageId)}>
        打开原对话<Icon name="chevron"/></button> : null;
}

export function Activity({selection, open, onChat, onCreate, onSettings, onChannel, onChanged, sidebarButton, models, conversations, current, amend}: {
    amend: (target: WorkTarget) => void;
    selection: ActivityLocation; open: Open; onChat: OpenChat; onCreate: () => void; onSettings: () => void; onChannel: OpenChannel;
    onChanged: () => void; sidebarButton: ReactNode; models: AvailableModel[]; conversations: Conversation[]; current: string | null;
}) {
    const stopped = useContext(AssistantStopped);
    const [connectorCount, setConnectorCount] = useState(0);
    const [recent, setRecent] = useState(false);
    const listsWork = selection.tab === 'pending' || (selection.tab === 'watching' && !selection.work);
    const filter = selection.tab === 'pending' ? 'pendingOnly=true' : 'openOnly=' + !recent;
    const work = usePrivatePolling<WorkItem[]>(`/activity/work?${filter}`, listsWork, 2500);
    const available = work.data;
    useWorkDisclosure(available, work.error);
    const waiting = available?.filter(item => item.state === 'WAITING' && item.question) ?? [];
    const scroll = useRef<HTMLDivElement>(null);
    const returnTo = useRef<string | undefined>(undefined);
    useLayoutEffect(() => {
        if (scroll.current) scroll.current.scrollTop = 0;
    }, [selection.tab, selection.entry, selection.work, selection.thread, selection.app]);
    useLayoutEffect(() => {
        if (selection.tab !== 'watching' || selection.work) {
            returnTo.current = selection.tab === 'watching' ? selection.work : undefined;
            return;
        }
        if (!returnTo.current || !available) return;
        const id = returnTo.current;
        const frame = requestAnimationFrame(() => {
            const row = scroll.current?.querySelector<HTMLElement>(`li[data-work-id="${CSS.escape(id)}"] button`);
            row?.focus({preventScroll: true});
            row?.scrollIntoView({block: 'nearest'});
            returnTo.current = undefined;
        });
        return () => cancelAnimationFrame(frame);
    }, [selection.tab, selection.work, available]);

    function update(item: WorkItem) {
        work.accept(items => items.flatMap(current => current.id !== item.id || current.version > item.version
            ? [current] : isOpen(item) || (recent && selection.tab === 'watching') ? [item] : []));
        onChanged();
    }

    return <section className="activity-view" aria-labelledby="activity-title">
        <header className="activity-heading">{sidebarButton}<h1 id="activity-title" tabIndex={-1}>活动</h1></header>
        <div className="activity-scroll" ref={scroll}>
            <div className="activity-content">
                <nav className="activity-tabs" aria-label="活动分类">
                    {(Object.keys(tabs) as Tab[]).map(tab => <button type="button" key={tab}
                        aria-current={selection.tab === tab ? 'page' : undefined} onClick={() => open({tab})}>{tabs[tab]}</button>)}
                </nav>
                {listsWork && <Wait data={work.data} error={work.error} retry={work.refresh}/>}
                {selection.tab !== 'pending' && !selection.entry && !selection.work && !selection.app && !selection.thread &&
                    <ConnectorActivity key={selection.tab} tab={selection.tab} settings={onSettings}/>}
                {selection.tab === 'pending' && <>
                    <ConnectorRequests changed={onChanged} onCount={setConnectorCount}/>
                    {waiting.map(item => <details className="activity-question" key={item.id}>
                        <summary><strong>{item.title}</strong><span>{item.question}</span></summary>
                        <div className="activity-links">
                            <OriginLink item={item} onChat={onChat}/>
                            {(item.questionSources ?? []).map(source => <button key={source.id} type="button"
                                onClick={() => open({tab: 'log', work: item.id, entry: source.id})}>{source.threadTitle}<Icon name="chevron"/></button>)}
                            <button type="button" onClick={() => open({tab: 'watching', work: item.id})}>查看委托<Icon name="chevron"/></button>
                        </div>
                        <WorkCard item={item} model={modelFor(item, models)} update={update} openChat={onChat} amend={amend}/>
                    </details>)}
                    <Entries onChat={onChat} path="/activity/records?pending=true" open={open} onChannel={onChannel} onChanged={onChanged} empty={!connectorCount && !waiting.length && !!available
                        ? '当前没有需要你处理的操作。' : undefined} pending/>
                </>}
                {selection.tab === 'watching' && !selection.work && <div className="work-toolbar">
                    <h2>{recent ? '最近的任务' : '任务'}</h2>
                    <label><input type="checkbox" checked={recent} onChange={event => setRecent(event.target.checked)}/>包含已结束</label>
                    {!stopped && conversations.length > 0 && <NewObservation conversations={conversations} current={current}
                        saved={id => {onChanged(); open({tab: 'watching', work: id});}}/>}
                    {recent && available?.length === 100 && <small className="muted">仅显示最近 100 项</small>}
                </div>}
                {selection.tab === 'watching' && (selection.work
                    ? <WatchDetail key={selection.work} id={selection.work} models={models} open={open} onChat={onChat} amend={amend} onSettings={() => onChannel({settings: 'account'})} onChanged={onChanged}/>
                    : available && (available.length ? <ul className="activity-list" aria-label="委托事项">
                        {available.map(item => <li key={item.id} data-work-id={item.id}>
                            {item.schedule ? <ScheduleControls list item={item} status={workStateLabel(item)} update={update}
                                amend={amend} open={() => open({tab: 'watching', work: item.id})}/>
                                : <button type="button" className="activity-row"
                            onClick={() => open({tab: 'watching', work: item.id})}>
                            <span><strong>{item.title}</strong><small>{item.observation ? '本人私下提醒' : item.reading ? '一次性历史读取 · ' + item.reading.messages + ' 条' : item.sources?.length ? item.sources.map(source => source.title).join('、') : '未添加应用来源'}</small></span>
                            <small>{workStateLabel(item)}</small><Icon name="chevron"/>
                        </button>}</li>)}
                    </ul> : <Empty action={<button type="button" onClick={onCreate}>开始对话</button>}>
                        {stopped ? '助手当前不可用，你仍然可以聊天。' : '在对话里交代要跟进的事，或在这里选择需要关注的来源。'}</Empty>))}
                {selection.tab === 'log' && <Records onChat={onChat} selection={selection} open={open} onChanged={onChanged} onChannel={onChannel}/>}
            </div>
        </div>
    </section>;
}

function WatchDetail({id, models, open, onSettings, onChanged, onChat, amend}: {
    amend: (target: WorkTarget) => void;
    id: string; models: AvailableModel[]; open: Open; onSettings: () => void; onChanged: () => void; onChat: OpenChat;
}) {
    const stopped = useContext(AssistantStopped);
    const {data: item, error, refresh, accept} = usePrivatePolling<WorkItem>(`/work/${encodeURIComponent(id)}`, true, 2400);
    useWorkDisclosure(item, error);
    const [editor, setEditor] = useState<string>();
    const selected = item?.sources?.find(source => source.threadId === editor);
    function update(next: WorkItem) {
        accept(previous => next.version >= previous.version ? next : previous);
        onChanged();
    }

    return <>
        <div className="activity-links activity-detail-nav work-nav">
            <button type="button" onClick={() => open({tab: 'watching'})}>返回关注列表</button>
            {item && <OriginLink item={item} onChat={onChat}/>}
            {item && <button type="button" aria-label="查看事项记录" onClick={() => open({tab: 'log', work: id})}>事项记录<Icon name="chevron"/></button>}
        </div>
        <Wait data={item} error={error} retry={refresh}/>
        {item && <>
            <WorkCard item={item} model={modelFor(item, models)} update={update} openChat={onChat} amend={amend} detail/>
            {item.observation && item.originConversationId && isOpen(item) && <ObservationSettings
                key={item.version} conversation={item.originConversationId} work={item}
                saved={next => {onChanged(); open({tab: 'watching', work: next});}}/>}
            {!item.observation && !item.reading && !item.scope?.fixed && <section className="activity-sources" aria-label="关注来源">
                <header><h2>{item.schedule ? '关注外部会话' : '关注来源'}</h2>
                    {!stopped && isOpen(item) && !selected && editor !== 'new' &&
                        <button type="button" onClick={() => setEditor('new')}><Icon name="plus"/>添加来源</button>}
                </header>
                <ul className="activity-list">
                    {(item.sources ?? []).map(source => <li key={source.threadId} className="activity-source">
                        <div><strong>{source.title}</strong><small className="muted">{source.label} · {source.kind === 'group' ? source.observeAll ? '群聊全部新消息' : '群内点名和引用助手' : '好友私聊'}</small></div>
                        <span className="muted">{!isOpen(item) ? '事项已结束' : item.state === 'PAUSED' ? '已暂停' : !source.available
                            ? '来源暂不可用' : source.replyScope ? '按事项范围回复' : '仅关注'}</span>
                        <button type="button" disabled={stopped} onClick={() => setEditor(source.threadId)} aria-label={`管理 ${source.title}`}>管理</button>
                    </li>)}
                </ul>
                {!item.sources?.length && editor !== 'new' && <p className="muted">{item.schedule ? '还未添加好友或群聊。' : '还未添加应用来源。'}</p>}
                {!stopped && (editor === 'new' || selected) && <SourceEditor key={editor + ':' + selected?.available + ':' + item.scope?.current} item={item}
                    source={selected} onSettings={onSettings} onClose={() => setEditor(undefined)}
                    onSaved={result => {update(result); setEditor(undefined);}} onFailure={refresh}/>}
            </section>}
        </>}
    </>;
}

function SourceEditor({item, source, onSaved, onClose, onSettings, onFailure}: {
    item: WorkItem; source?: WorkSource; onSaved: (item: WorkItem) => void; onClose: () => void;
    onSettings: () => void; onFailure: () => void;
}) {
    const status = usePolling<ChannelStatus[]>('/channel/accounts', isOpen(item), 4000);
    const [selected, setSelected] = useState(source?.threadId ?? '');
    const watchOnly = item.scope?.current === false || !!item.scope?.confirmations?.length;
    const [reply, setReply] = useState(Boolean(source?.available && source.replyScope));
    const canReply = !watchOnly && reply;
    const [scope, setScope] = useState(source?.available && item.scope?.current !== false ? source.replyScope ?? '' : '');
    const [removing, setRemoving] = useState(false);
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    const mutation = useRef(false);
    const active = status.data?.filter(account => account.enabled) ?? [];
    const threads = active.flatMap(account => account.threads.filter(thread => !thread.ownerLinked
        && !item.sources?.some(existing => existing.threadId === thread.id && source?.threadId !== thread.id))
        .map(thread => ({...thread, account})));
    const thread = threads.find(candidate => candidate.id === selected);
    const editable = isOpen(item) && active.length > 0;

    async function save(remove: boolean) {
        if (mutation.current || !selected) return;
        if (!remove && (!editable || !thread || (canReply && !scope.trim()))) return;
        mutation.current = true;
        setSaving(true);
        setError('');
        const path = `/channel/work/${item.id}/sources/${encodeURIComponent(selected)}`;
        try {
            const result = await api<WorkItem>(remove ? `${path}?version=${item.version}` : path, remove ? {method: 'DELETE'} : {
                method: 'PUT', headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({version: item.version, replyScope: canReply ? scope.trim() : null}),
            });
            onSaved(result);
        } catch (failure) {
            setError(errorMessage(failure));
            onFailure();
        } finally {
            mutation.current = false;
            setSaving(false);
        }
    }

    return <form className="activity-source-editor" onSubmit={event => {event.preventDefault(); void save(removing);}}>
        <Wait data={isOpen(item) ? status.data : null} error={status.error} retry={status.refresh}/>
        {isOpen(item) && status.data && !active.length && <p>请先开启渠道收发。 <button type="button" onClick={onSettings}>打开 Channel</button></p>}
        <label>外部会话<select value={selected} disabled={!!source || !editable || saving} required onChange={event => setSelected(event.target.value)}>
            <option value="">选择好友或群聊</option>
            {source && !thread && <option value={source.threadId}>{source.title}</option>}
            {threads.map(candidate => <option key={candidate.id} value={candidate.id}>
                {candidate.account.label} · {candidate.kind === 'group' ? '群聊' : '好友'} · {candidate.title}
            </option>)}
        </select></label>
        {thread && !source && <DirectoryStatus status={thread.account} thread={thread}/>}
        {thread?.kind === 'group' && <p className="muted">{thread.account.overrides.some(o => o.id === selected && o.observeAll)
            ? '接收普通群消息。自然接话还需在本群开启，并授权事项回复。' : '仅关注 @ 或引用助手的新消息。'}</p>}
        {editable && !removing && <>
            <label>处理方式<select value={canReply ? 'reply' : 'watch'} disabled={saving || watchOnly} onChange={event => setReply(event.target.value === 'reply')}>
                <option value="watch">仅关注</option><option value="reply">按事项范围回复</option>
            </select></label>
            {canReply ? <label>事项回复范围
                <textarea value={scope} rows={3} required maxLength={4000} disabled={saving}
                    placeholder="例如：可以回复已确认的地点。对方问我是否参加时，先问我。"
                    onChange={event => setScope(event.target.value)}/>
                <small className="muted">回复同时受Channel 里的会话范围约束。</small>
            </label> : <p className="muted">这项委托可处理新消息并在需要时请示你。此会话暂停自动回复。</p>}
        </>}
        {removing && <p>移除后，后续消息将沿用Channel 里的会话回复设置。</p>}
        {error && <p className="activity-error" role="alert">{error}</p>}
        <div className="activity-actions">
            {removing ? <button type="submit" disabled={saving}>{saving ? '正在移除…' : '确认移除'}</button>
                : editable && <button type="submit" disabled={!thread || saving || (canReply && !scope.trim())}>
                    {saving ? '正在保存…' : '保存关注来源'}</button>}
            {source && !removing && <button type="button" disabled={saving} onClick={() => setRemoving(true)}>移除关注</button>}
            <button type="button" disabled={saving} onClick={removing ? () => setRemoving(false) : onClose}>取消</button>
        </div>
    </form>;
}

function Records({selection, open, onChanged, onChannel, onChat}: {onChat: OpenChat; selection: ActivityLocation; open: Open; onChanged: () => void; onChannel: OpenChannel}) {
    const {entry, app, thread, work} = selection;
    const filters = usePrivatePolling<Filters>('/activity/filters', !entry, 7000);
    if (entry) return <RecordDetail onChat={onChat} id={entry} close={() => open({...selection, entry: undefined})} open={open} onChanged={onChanged} onChannel={onChannel}/>;

    const filter = new URLSearchParams();
    if (app) filter.set('app', app);
    if (thread) filter.set('thread', thread);
    if (work) filter.set('work', work);
    const path = `/activity/records?${filter}`;
    return <>
        <div className="activity-filters">
            <label>应用<select aria-label="应用" value={app ?? ''} onChange={event => open({...selection, app: event.target.value as Application || undefined, thread: undefined})}>
                <option value="">全部应用</option>{filters.data?.applications.map(item =>
                    <option key={item.application} value={item.application}>{item.label}</option>)}<option value="assistant">私人助手</option>
            </select></label>
            <label>会话<select aria-label="会话" value={thread ?? ''} disabled={app === 'assistant'} onChange={event => open({...selection, thread: event.target.value || undefined})}>
                <option value="">全部会话</option>
                {thread && !filters.data?.threads.some(item => item.id === thread) && <option value={thread}>所选会话</option>}
                {filters.data?.threads.map(item => <option key={item.id} value={item.id}>{item.kind === 'group' ? '群聊' : '好友'} · {item.title}</option>)}
            </select></label>
            <label>委托<select aria-label="委托" value={work ?? ''} onChange={event => open({...selection, work: event.target.value || undefined})}>
                <option value="">全部委托</option>
                {work && !filters.data?.work.some(item => item.id === work) && <option value={work}>所选委托</option>}
                {filters.data?.work.map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
            </select></label>
        </div>
        {filters.error && <Wait data={filters.data} error={filters.error} retry={filters.refresh}/>}
        <Entries onChat={onChat} key={path} path={path} open={target => open({...selection, ...target})} empty="暂无符合条件的记录。" onChanged={onChanged} onChannel={onChannel}/>
    </>;
}

function recordState(record: ActivityRecord) {
    if (record.decision === 'NOTICE') return '主动通知 · ' + noticeState(record.sendState, record.noticeKind);
    return record.threadId !== null ? channelRecordStatus(record) : workRecordLabels[record.decision ?? ''] ?? '事项记录';
}

function RecordMeta({record}: {record: ActivityRecord}) {
    return <span className="activity-meta">
        <span>{record.threadId !== null ? `${record.label} · ${record.threadKind === 'group' ? '群聊' : '好友'} · ${record.threadTitle}` : '私人助手'}</span>
        {record.workTitle && <span>{record.workTitle}</span>}
        <time dateTime={record.receivedAt}>{formatDateTime(record.receivedAt)}</time>
    </span>;
}

function ChannelLink({record, open}: {record: ChannelRecord; open: OpenChannel}) {
    const notice = record.decision === 'NOTICE';
    return <button type="button" onClick={() => open({app: record.application, thread: record.threadId,
        entry: notice ? undefined : record.id})}>{notice ? '打开会话' : '查看原消息'}<Icon name="external"/></button>;
}

function Entries({path, open, pending, empty, onChanged, onChannel, onChat}: {
    onChat: OpenChat; path: string; open: Open; pending?: boolean; empty?: string; onChanged: () => void; onChannel: OpenChannel;
}) {
    const [pages, setPages] = useState<Cursor[]>([]);
    const cursor = pages.at(-1);
    const suffix = cursor ? `&${new URLSearchParams(cursor)}` : '';
    const {data, error, refresh, accept} = usePrivatePolling<Page>(path + suffix, true, 2600);
    const next = data?.next;
    const [noticed, setNoticed] = useState(false);
    const heading = pending ? '待处理的外部操作' : '活动记录';
    return <>
        <Wait data={data} error={error} retry={refresh}/>
        {pending && noticed && <p role="status" className="muted">已提交答复，可在记录中查看处理进度。</p>}
        {!error && data?.entries.length ? <ul className="activity-list" aria-label={heading}>
            {data.entries.map(record => <li key={record.id}>
                {pending && record.decision === 'NOTICE' ?
                    <NoticeDetail onChat={onChat} pending id={record.id} onChanged={() => {refresh(); onChanged();}}/>
                : pending && record.threadId !== null ? <article className="activity-question activity-record">
                    <RecordMeta record={record}/>
                    <h2>{record.decisionText}</h2>
                    <blockquote className="activity-snippet">{record.text}</blockquote>
                    <div className="activity-links">
                        <ChannelLink record={record} open={onChannel}/>
                        <button type="button" onClick={() => open({tab: 'log', entry: record.id})}>活动详情<Icon name="chevron"/></button>
                    </div>
                    <ChannelQuestion item={record} key={record.turn} onAnswered={() => {
                        accept(previous => ({...previous, entries: previous.entries.filter(item => item.id !== record.id)}));
                        setNoticed(true);
                        onChanged();
                    }}/>
                </article> : <button type="button" className="activity-row" onClick={() => open({tab: 'log', entry: record.id})}>
                    <span><RecordMeta record={record}/><strong className="activity-snippet">{record.text}</strong></span>
                    <small>{recordState(record)}</small><Icon name="chevron"/>
                </button>}
            </li>)}
        </ul> : !error && data && empty && <Empty>{empty}</Empty>}
        {(pages.length > 0 || next) && <div className="activity-actions">
            {pages.length > 0 && <button type="button" onClick={() => setPages(previous => previous.slice(0, -1))}>上一页</button>}
            {next && <button type="button" onClick={() => setPages(previous => [...previous, next])}>下一页</button>}
        </div>}
    </>;
}

type ToolStatus = Pick<ToolProgress, 'step' | 'tool' | 'state'> & {status: string | null};

function ToolLog({tools}: {tools: ToolStatus[]}) {
    const unknown = tools.filter(t => t.status === 'UNKNOWN' || t.state === 'UNKNOWN').length;
    return <details className="activity-tools">
        <summary>工具调用（{tools.length}）{unknown > 0 && ` · ${unknown} 项结果待核对`}</summary>
        <ol>{tools.map((t, i) => <li key={i}>
            <span className="muted">第 {t.step} 步</span>
            {toolStatus({...t, reason: null, receipt: t.status ? {status: t.status} : null})}
        </li>)}</ol>
    </details>;
}

function RecordDetail({id, close, open, onChanged, onChannel, onChat}: {onChat: OpenChat; id: string; close: () => void; open: Open; onChanged: () => void; onChannel: OpenChannel}) {
    const {data: item, error, refresh, accept} = usePrivatePolling<ActivityRecord & {tools?: ToolStatus[]}>(`/activity/records/${encodeURIComponent(id)}`, true, 1800);
    return <>
        <div className="activity-links activity-detail-nav">
            <button type="button" onClick={close}>返回记录</button>
            {item?.workId && <button type="button" onClick={() => open({tab: 'watching', work: item.workId!})}>查看委托<Icon name="chevron"/></button>}
            {item?.threadId && <ChannelLink record={item} open={onChannel}/>}
            {item?.threadId && <button type="button" onClick={() => open({tab: 'log', app: item.application, thread: item.threadId})}>查看同一会话<Icon name="chevron"/></button>}
        </div>
        <Wait data={item} error={error} retry={refresh}/>
        {item?.decision === 'NOTICE' ? <NoticeDetail onChat={onChat} id={item.id} onChanged={() => {refresh(); onChanged();}}/>
        : item && <article className="activity-question activity-record">
            <RecordMeta record={item}/>
            <h2>{item.threadId !== null ? '收到的消息' : recordState(item)}</h2>
            {item.threadId !== null ? <p className="activity-body">{item.text}</p>
                : <div className="message-text message-markdown"><MessageBody text={item.text}/></div>}
            {item.threadId !== null && <>
                <h2>{recordState(item)}</h2>
                {item.sendDetail && <p className="muted">{item.sendDetail}</p>}
                {item.sendState==='UNKNOWN' && !item.sendDetail &&
                    <p className="muted">回执尚未确认，系统会核对原操作，无需审批，不会自动重发。</p>}
                {!!item.retries && <p className="muted">模型重试了 {item.retries} 次</p>}
                {item.reason && ['FAILED','INTERRUPTED'].includes(item.turnState) &&
                    <p className="muted">{item.turnState === 'INTERRUPTED' ? '已中断，进度已保留' : '未完成'} · {reasons[item.reason] ?? item.reason}</p>}
                {item.decisionText && <p className="activity-body">{item.decisionText}</p>}
                {!!item.tools?.length && <ToolLog tools={item.tools}/>}
                {item.canAnswer && <ChannelQuestion item={item} key={item.turn} onAnswered={() => {
                    accept(() => ({...item, decision: null, decisionText: null, turnState: 'QUEUED', canAnswer: false}));
                    onChanged();
                }}/>}
            </>}
        </article>}
    </>;
}
