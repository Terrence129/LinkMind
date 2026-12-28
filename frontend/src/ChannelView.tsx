import {lazy, Suspense, useCallback, useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {ReactNode} from 'react';
import type {AvailableModel} from './api';
import {ChannelTime, type ChannelStatus, type ChannelThread} from './Channel';
import {emojiText} from './channelEmoji';
import {ChannelAvatar, type Face} from './ChannelAvatar';
import {Icon} from './WorkspaceControls';
import {usePolling} from './usePolling';
import {WechatDevice} from './WechatDevice';
import './channel.css';

const Messenger = lazy(() => import('./im/Messenger'));
const ChannelSettings = lazy(() => import('./Wechat').then(m => ({default: m.ChannelSettings})));
const DouyinSettings = lazy(() => import('./Douyin').then(m => ({default: m.DouyinSettings})));
const ChannelMessages = lazy(() => import('./ChannelMessages').then(m => ({default: m.ChannelMessages})));

type Kind = ChannelThread['kind'];
export type ChannelLocation = {app?: string; kind?: Kind; thread?: string; entry?: string; settings?: 'account' | 'thread'};
export type ChannelPreview = {text: string; createdAt: string};
type Thread = Pick<ChannelThread, 'id' | 'kind' | 'title' | 'ownerLinked'> & {
    faces?: Face[];
    preview: ChannelPreview | null;
    agentUnread: number | null;
    agentUnreadIds?: string[];
};
type Inbox = Pick<ChannelStatus, 'status' | 'directoryStatus' | 'account'> & {
    apps: {id: string; label: string}[];
    application: string;
    avatar?: string;
    previewsAvailable: boolean;
    unreadStatus: 'READY' | 'PARTIAL' | 'UNAVAILABLE';
    threads: Thread[];
};
const filters = [{label: '全部', kind: undefined}, {label: '私聊', kind: 'direct'}, {label: '群聊', kind: 'group'}] as const;
const states: Record<string, string> = {
    CONFLICT: 'Bot 正被其他程序使用', STARTING: '正在启动', VERIFY: '待验证', SCAN: '待扫码', EXPIRED: '登录已过期', ACCOUNT_MISMATCH: '账号不符',
    ONLINE: '账号在线', RECONNECTING: '正在重连', UNAVAILABLE: '服务暂不可用', LOGIN_REQUIRED: '请重新登录',
    LISTENING: '正在接收', CONNECTING: '连接中', OFF: '自动接待已关闭', DISCONNECTED: '正在重连',
    RECOVERING: '正在补收已授权的历史消息', LISTENING_WITH_GAP: '正在接收，离线期间记录可能不完整',
    CURSOR_EXPIRED: '需重新开启收发', MODEL_UNAVAILABLE: '回复模型不可用', UNCONFIGURED: '未连接',
};

export function channelLocation(): ChannelLocation | null {
    const query = new URLSearchParams(location.search);
    if (!query.has('channel') || query.has('activity')) return null;
    const kind = query.get('kind');
    return {app: query.get('app') || undefined, thread: query.get('thread') || undefined,
        kind: kind === 'direct' || kind === 'group' ? kind : undefined,
        entry: query.get('entry') || undefined, settings: query.get('channel') === 'settings' ? 'account'
            : query.get('channel') === 'thread-settings' && query.get('thread') ? 'thread' : undefined};
}

export function lastChannel(owner: string): ChannelLocation {
    try {
        const raw = sessionStorage.getItem('linkmind.channel.' + owner);
        if (raw) {
            const {app, thread, kind} = JSON.parse(raw);
            return {app, thread, kind};
        }
    } catch { /* Navigation still works without browser storage. */ }
    return {};
}

function ThreadRow({thread, selected, choose}: {thread: Thread; selected: boolean; choose: () => void}) {
    const {preview, title, kind} = thread;
    const count = thread.agentUnread ?? 0;
    const unread = count > 0 ? `Agent 有 ${count} 条未读` : '';
    const subtitle = preview?.text ? emojiText(preview.text) : (thread.ownerLinked ? '已验证本人' : kind === 'group' ? '群聊' : '私聊');
    return <button type="button" className="channel-row" aria-current={selected ? 'true' : undefined}
        aria-label={title + (kind === 'group' ? '，群聊' : '，私聊') + (unread ? '，' + unread : '')}
        aria-description={subtitle} onClick={choose}>
        <ChannelAvatar faces={thread.faces ?? [{name: title}]} group={kind === 'group'}/>
        <span className="channel-summary">
            <span><strong title={title}>{title}</strong><ChannelTime iso={preview?.createdAt}/></span>
            <span><small title={subtitle}>{subtitle}</small>{unread &&
                <span className="activity-count" title={unread}>{count > 99 ? '99+' : count}</span>}</span>
        </span>
    </button>;
}

type ChannelProps = {
    owner: string; selection: ChannelLocation; open: (next: ChannelLocation, replace?: boolean) => void;
    models: AvailableModel[]; sidebarButton: ReactNode;
};

export function ChannelTabs({apps, current, open}: {
    apps?:Inbox['apps']; current?:string; open:ChannelProps['open'];
}) {
    return <nav className="activity-tabs" aria-label="消息应用">
        {[...(apps ?? []).filter(item => item.id !== 'im'), {id:'im',label:'LinkMind'}].map(item =>
            <button key={item.id} type="button" aria-current={current === item.id ? 'page' : undefined}
                onClick={() => { if (current !== item.id) open({app:item.id}); }}>{item.label}</button>)}
    </nav>;
}

export function ChannelView(props:ChannelProps) {
    return props.selection.app === 'im'
        ? <Suspense fallback={<p className="channel-hint" role="status">正在打开 LinkMind 消息…</p>}>
            <Messenger key={props.owner} {...props}/>
        </Suspense>
        : <ExternalChannel {...props}/>;
}

function ExternalChannel({owner, selection, open, models, sidebarButton}:ChannelProps) {
    const {app, kind, thread, entry} = selection;
    const settings = selection.settings === 'account';
    const configuring = selection.settings === 'thread';
    const view = useRef<HTMLElement>(null);
    const list = useRef<HTMLDivElement>(null);
    const [compact, setCompact] = useState<boolean>();
    const path = '/channel/inbox' + (app ? '?app=' + encodeURIComponent(app) : '');
    const {data, error, refresh} = usePolling<Inbox>(path, true, settings ? 30000 : 5000,
        thread ? (app ? '&' : '?') + 'thread=' + encodeURIComponent(thread) : '');
    const application = data?.application ?? app;
    const wechat = !application || application === 'wechat';
    const clawbot = application === 'clawbot';
    const douyin = application === 'douyin';
    const label = data?.apps.find(item => item.id === application)?.label ?? '';
    const configurable = data?.apps.find(item => item.id === application)?.id;
    const [search,setSearch]=useState('');
    useEffect(()=>setSearch(''),[application]);
    // Platform history is read-only and never populates the SDK directory cache.
    const [previews, setPreviews] = useState(new Map<string, ChannelPreview>());
    useEffect(() => setPreviews(new Map()), [owner, application, data?.account]);
    const updatePreview = useCallback((id: string, preview: ChannelPreview | null) => {
        setPreviews(previous => {
            const next = new Map(previous);
            if (preview) next.set(id, preview);
            else next.delete(id);
            return next;
        });
    }, []);
    const threads = (data?.threads ?? []).filter(t => !kind || t.kind === kind)
        .map(t => {
            const preview = previews.get(t.id);
            return preview && (t.id === thread || !t.preview?.createdAt || Date.parse(preview.createdAt) >= Date.parse(t.preview.createdAt))
                ? {...t, preview} : t;
        })
        .sort((a, b) => (Date.parse(b.preview?.createdAt || '') || 0) - (Date.parse(a.preview?.createdAt || '') || 0));
    const selected = threads.find(t => t.id === thread);
    const empty = !data?.threads.length;
    const missing = !!thread && !selected;
    const unconfigured = data?.status === 'UNCONFIGURED';
    const directory = data?.directoryStatus;
    const account = {name: data?.account ?? '', avatar: data?.avatar};

    useLayoutEffect(() => {
        const element = view.current!;
        const measure = () => setCompact(element.clientWidth < 680);
        measure();
        const observer = new ResizeObserver(measure);
        observer.observe(element);
        return () => observer.disconnect();
    }, []);

    useEffect(() => {
        if (settings || !data || error) return;
        if (!thread && compact === false && threads.length) {
            open({app, kind, thread: threads[0].id}, true);
            return;
        }
        if (missing) return;
        try {
            sessionStorage.setItem('linkmind.channel.' + owner, JSON.stringify({app: data.application, thread, kind}));
        } catch { /* URL navigation remains available. */ }
    }, [settings, data, error, thread, kind, compact, owner]);

    useLayoutEffect(() => {
        if (settings) return;
        if (selected && !compact) list.current?.querySelector<HTMLElement>('[aria-current]')?.scrollIntoView({block: 'nearest'});
        if ((compact || configuring) && selected) document.getElementById('channel-thread-title')?.focus({preventScroll: true});
    }, [selected?.id, compact, settings, configuring]);

    function back() {
        if (history.state?.channelBack) history.back();
        else open(selection.settings ? {...selection, settings: undefined} : {app, kind}, true);
    }

    const configure = () => open({...selection, settings: 'account'});
    const backButton = <button type="button" className="channel-action" onClick={back}>
        <Icon name="back"/>{settings && history.state?.fromActivity ? '返回活动' : '返回会话'}</button>;

    return <section className="channel-view" ref={view} aria-labelledby="channel-title">
        <header className="activity-heading">
            {sidebarButton}<h1 id="channel-title" tabIndex={-1}>{settings ? label + '设置' : 'Channel'}</h1>
            {data && !error && !settings && <div className="channel-account">
                {(data.avatar || data.account) && <><ChannelAvatar preview faces={[account]}/>
                    <span className="channel-account-name">{data.account || label + '账号'}</span></>}
                <small data-status={data.status}>{states[data.status] ?? data.status}</small>
            </div>}
        </header>
        {settings && <>
            <div className="channel-bar">{backButton}</div>
            <div className="channel-settings settings-page" role="region" aria-label={label + '设置'}>
                <div className="settings-content">
                    {wechat && <WechatDevice refresh={refresh}/>}
                    <Suspense fallback={<p role="status">正在打开设置…</p>}>
                        {wechat ? <ChannelSettings application="wechat" models={models} account={account} directory={data?.threads}/>
                            : douyin ? <DouyinSettings models={models} account={account} refresh={refresh}/> : configurable && <ChannelSettings application={configurable} models={models} account={account} refreshInbox={refresh}/>}
                    </Suspense>
                </div>
            </div>
        </>}
        <div className="channel-inbox" hidden={!!settings}>
            <div className="channel-bar">
                <ChannelTabs apps={data?.apps} current={application} open={open}/>
                {configurable && <button type="button" className="channel-action" onClick={configure}><Icon name="gear"/>{label}设置</button>}
            </div>
            {error ? <div className="activity-empty"><p role="alert">{error}</p><div className="activity-actions">
                <button type="button" onClick={refresh}>重新读取</button>
                {app && <button type="button" onClick={() => open({}, true)}>返回 Channel</button>}
            </div></div>
            : !data ? <p className="channel-hint" role="status">正在读取会话…</p>
            : unconfigured ? <div className="activity-empty">
                {wechat && !settings ? <WechatDevice refresh={refresh}/> : clawbot ? <p>扫码连接微信 ClawBot，和私人助手一对一聊天。</p> : <p>尚未连接{label}。</p>}
                {configurable && <button type="button" onClick={configure}>打开{label}设置</button>}
            </div> : <>
                {directory === 'LOADING' && <p className="channel-hint" role="status">正在同步会话…</p>}
                {directory === 'PARTIAL' && <p className="channel-hint" role="status">{application==='telegram'
                    ? empty ? '开启收发后，请先私聊 Bot，再选择该私聊完成本人配对。' : '仅显示 Bot 实际收到的会话与消息。'
                    : '目录同步不完整，已保留可用会话。'}</p>}
                {(directory === 'UNAVAILABLE' || (data.account !== null && !data.previewsAvailable)) &&
                    <div className="channel-hint" role="status">{data.status === 'LISTENING' ? '会话目录同步失败，正在自动重试。' : '同步暂不可用，请检查应用登录状态。'}
                        <button type="button" className="channel-action" onClick={refresh}>刷新</button>
                    </div>}
                {clawbot && !data.threads.some(t=>t.ownerLinked) && <p className="channel-hint" role="status">
                    请在微信 ClawBot 设置中开启收发并完成本人配对。</p>}
                <div className="channel-split">
                    <section className="channel-index" aria-label="渠道会话" hidden={!!compact && !!thread}>
                        {!clawbot && <div className="channel-filters" role="group" aria-label="会话类型">
                            {filters.map(option => <button type="button" className="channel-filter" key={option.label} aria-pressed={kind === option.kind}
                                onClick={() => open({app, kind: option.kind,
                                    thread: !option.kind || option.kind === selected?.kind ? thread : undefined})}>{option.label}</button>)}
                        </div>}
                        {!empty && data.previewsAvailable && data.unreadStatus !== 'READY' &&
                            <p className="channel-hint" role="status">{data.unreadStatus === 'PARTIAL'
                                ? 'Agent 未读数仅统计已同步的来信。' : 'Agent 未读数暂不可用。'}</p>}
                        {!clawbot && <input className="wx-search" type="search" placeholder="查找会话" aria-label="查找会话"
                            value={search} onChange={e=>setSearch(e.target.value)}/>}
                        <div className="channel-rows" ref={list}>
                            {threads.filter(t=>t.title.toLowerCase().includes(search.trim().toLowerCase())).map(item => <ThreadRow key={item.id} thread={item} selected={item.id === thread}
                                choose={() => open({app, kind, thread: item.id})}/>)}
                            {!threads.length && directory === 'READY' && <p className="channel-hint">
                                {empty ? '当前账号暂无可用会话' : kind === 'group' ? '暂无群聊' : '暂无私聊'}</p>}
                        </div>
                    </section>
                    <section className="channel-room" aria-label="消息流" hidden={!!compact && !thread}>
                        {compact && !(configuring && selected) && backButton}
                        {selected ? <>
                            <header className="channel-room-title">
                                <ChannelAvatar preview faces={selected.faces ?? [{name: selected.title}]} group={selected.kind === 'group'}/>
                                <div>
                                    <h2 id="channel-thread-title" tabIndex={-1} dir="auto">{selected.title}</h2>
                                    <small>{selected.kind === 'group' ? '群聊' : '私聊'}{selected.ownerLinked && ' · 已验证本人'}</small>
                                </div>
                                {configurable && <button type="button" className="channel-action"
                                    onClick={configuring ? back : () => open({...selection, settings: 'thread'})}>
                                    <Icon name={configuring ? 'back' : 'sliders'}/>{configuring ? '返回消息' : '会话配置'}
                                </button>}
                            </header>
                            {configuring && configurable && <div className="channel-settings settings-page" role="region" aria-label="会话配置">
                                <div className="settings-content">
                                    <Suspense fallback={<p role="status">正在打开设置…</p>}>
                                        <ChannelSettings application={configurable} key={selected.id} models={models} threadId={selected.id}/>
                                    </Suspense>
                                </div>
                            </div>}
                            <div className="channel-feed" hidden={configuring && !!configurable}>
                                <Suspense fallback={<p role="status">正在打开会话…</p>}>
                                    <ChannelMessages application={application!} wechat={wechat} remoteHistory={douyin} key={selected.id + (entry ?? '')} thread={selected} entry={entry}
                                        active={!settings && !configuring} account={account} destinations={data.threads} refreshInbox={refresh} updatePreview={updatePreview}/>
                                </Suspense>
                            </div>
                        </> : <div className="activity-empty">
                            {missing ? '该会话暂不可用，请返回列表选择其他会话。' : !empty && threads.length ? '选择会话查看消息' : null}
                        </div>}
                    </section>
                </div>
            </>}
        </div>
    </section>;
}
