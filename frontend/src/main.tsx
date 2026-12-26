import type {ComposerPreferences} from './followUp';
import {Brand, Splash} from './Brand';
import {useEffect, useLayoutEffect, useReducer, useRef, useState} from 'react';
import type {CSSProperties, KeyboardEvent, PointerEvent} from 'react';
import {createRoot} from 'react-dom/client';
import {api, ApiError, bindOwner, errorMessage, post} from './api';
import type {AvailableModel, Choice, Conversation, WorkTarget} from './api';
import {Chat, type ChatModelContext} from './Chat';
import {HistorySearch, RefreshSearch} from './HistorySearch';
import {AssistantAvatar, AssistantStopped, useAssistantProfile} from './AssistantSettings';
import {SettingsDialog, fontSizes, type Appearance, type SettingsSection} from './SettingsDialog';
import {ActionMenu, Icon} from './WorkspaceControls';
import {Activity, activityLocation, type ActivityLocation} from './Activity';
import {ChannelView, channelLocation, lastChannel, type ChannelLocation} from './ChannelView';
import {PollingEnabled, usePolling, usePollingVisible} from './usePolling';
import './styles.css';
import {useReleases} from './Releases';
import './activity.css';

import {SignIn, type Session} from './Account';

function ConnectionStatus() {
    const {data, error, refresh} = usePolling<{status: string}>('/health');
    if (!error && (!data || data.status === 'up')) return null;
    return <div className="connection">
        <span role="status">连接不可用</span>
        <button onClick={refresh}>重新检查连接</button>
    </div>;
}

function locationChat() {
    return new URLSearchParams(location.search).get('chat');
}

const closed = {send: false, fork: false, organize: false, work: false, notices: false};
const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
const inaccessible = '无法打开这段对话或消息。请从历史中重新选择。';

const overlayWidth = '(max-width: 1000px)';
const defaultSidebarWidth = 264;
const minSidebarWidth = 210;
const maxSidebarWidth = 420;
const mac = /Mac|iPhone|iPad/.test(navigator.platform);
const modifier = mac ? '⌘' : 'Ctrl+';

function clampSidebar(width: number) {
    return Math.round(Math.max(minSidebarWidth, Math.min(maxSidebarWidth, width)));
}

function preference(key: string) {
    try { return localStorage.getItem(`linkmind.workspace.${key}`); } catch { return null; }
}

function remember(key: string, value: string) {
    try { localStorage.setItem(`linkmind.workspace.${key}`, value); } catch { /* in-memory controls still work */ }
}

function relativeTime(iso: string) {
    const minutes = Math.max(0, Math.floor((Date.now() - Date.parse(iso)) / 60_000));
    if (minutes < 1) return '刚刚';
    if (minutes < 60) return `${minutes} 分钟前`;
    const hours = Math.floor(minutes / 60);
    return hours < 24 ? `${hours} 小时前` : `${Math.floor(hours / 24)} 天前`;
}

function Workspace({session, onSignOut}: {session: Session; onSignOut: () => void}) {
    const {owner, username = owner} = session;
    const [conversations, setConversations] = useState<Conversation[]>([]);
    const [conversationError, setConversationError] = useState('');
    const {data: models = [], error: modelError, refresh: reloadModels, setData: setModels} = usePolling<AvailableModel[]>('/models');
    const assistant = useAssistantProfile(owner);
    const stopped = !assistant.profile || assistant.profile.deleted || assistant.profile.paused;
    const releases = useReleases();
    const [releasePrompt, setReleasePrompt] = useState<{id: string; text: string}>();
    const [current, setSelected] = useState(locationChat);
    const [activity, setActivity] = useState(activityLocation);
    const [channel, setChannel] = useState(channelLocation);
    const chatting = !activity && !channel;
    const [focused, setFocused] = useState(() => document.hasFocus());
    useEffect(() => {
        const update = () => setFocused(document.hasFocus());
        window.addEventListener('focus', update);
        window.addEventListener('blur', update);
        return () => {
            window.removeEventListener('focus', update);
            window.removeEventListener('blur', update);
        };
    }, []);
    const attention = usePolling<{pending: number}>('/activity/attention', true, 5000, focused ? '?foreground=true' : '');
    const [focusMessage, setFocusMessage] = useState(() => new URLSearchParams(location.search).get('message'));
    const [focusRevision, setFocusRevision] = useState(0);
    const [workTarget, setWorkTarget] = useState<WorkTarget>();
    const [revision, setRevision] = useState(0);
    const [error, setError] = useState('');
    const [creating, setCreating] = useState<'CHAT' | 'MAIN'>();
    const [dockedHidden, setDockedHidden] = useState(() => preference('sidebar-hidden') === 'true');
    const [sidebarWidth, setSidebarWidth] = useState(() => clampSidebar(Number(preference('sidebar-width')) || defaultSidebarWidth));
    const [isNarrow, setIsNarrow] = useState(() => matchMedia(overlayWidth).matches);
    const [overlayOpen, setOverlayOpen] = useState(false);
    const [showConversations, setShowConversations] = useState(() => preference('conversations-folded') !== 'true');
    const [showSearch, setShowSearch] = useState(false);
    const [searchRevision, refreshSearch] = useReducer((n: number) => n + 1, 0);
    const [settingsSection, setSettingsSection] = useState<SettingsSection | null>(null);
    const [composerPreferences, setComposerPreferences] = useState<ComposerPreferences>(() => {
        const enter = preference('enter');
        return {
            followUp: preference('followUp') === 'QUEUE' ? 'QUEUE' : 'STEER',
            enter: enter === 'always' || enter === 'multiline' ? enter : 'enter',
        };
    });
    const [appearance, setAppearance] = useState<Appearance>(() => {
        const theme = preference('theme'), font = preference('font'), size = Number(preference('size'));
        return {
            theme: theme === 'dark' || theme === 'light' ? theme : 'system',
            font: font === 'serif' || font === 'mono' ? font : 'system',
            size: fontSizes.includes(size) ? size : 14,
            density: preference('density') === 'compact' ? 'compact' : 'comfortable',
        };
    });
    const [chatModel, setChatModel] = useState<ChatModelContext>();
    const [choices, setChoices] = useState<Record<string, Choice>>({});
    const [organized, setOrganized] = useState<{id: string; version: number}>();
    const workspace = useRef<HTMLDivElement>(null);
    const headerToggle = useRef<HTMLButtonElement>(null);
    const quickSearch = useRef<HTMLButtonElement>(null);
    const resize = useRef<{x: number; width: number} | null>(null);
    const createLock = useRef(false);
    const organizeLock = useRef(new Set<string>());
    const visible = usePollingVisible();
    const focusTarget = useRef<string | null>(null);
    const generation = useRef<number | undefined>(undefined);
    const [permission, setPermission] = useState<{id: string; message: string | null; value: typeof closed}>();
    const [accessError, setAccessError] = useState('');
    const access = current && current === permission?.id
        ? !accessError && permission.message === focusMessage ? permission.value : closed
        : null;
    const chatProps = {access: access ?? closed};
    const sidebarVisible = isNarrow ? overlayOpen : !dockedHidden;
    const mobileSidebar = isNarrow && overlayOpen;
    const activeModel = chatModel && chatModel.conversationId === current ? chatModel : undefined;

    useLayoutEffect(() => {
        if (sidebarVisible && chatting && showConversations)
            workspace.current?.querySelector('.session-link[aria-current="page"]')?.scrollIntoView({block: 'nearest'});
    }, [current, sidebarVisible, chatting, showConversations, conversations.length]);

    useLayoutEffect(() => {
        const root = document.documentElement;
        if (appearance.theme === 'system') delete root.dataset.theme;
        else root.dataset.theme = appearance.theme;
        root.dataset.font = appearance.font;
        root.dataset.density = appearance.density;
        root.style.setProperty('--user-font-size', appearance.size + 'px');
        for (const [key, value] of Object.entries(appearance)) remember(key, String(value));
    }, [appearance]);

    useEffect(() => {
        const media = matchMedia(overlayWidth);
        const viewport = window.visualViewport;
        const layout = () => {
            setIsNarrow(media.matches);
            setOverlayOpen(false);
        };
        const fitKeyboard = () => {
            if (viewport?.scale === 1) workspace.current?.style.setProperty('--visible-height', `${viewport.height}px`);
            else workspace.current?.style.removeProperty('--visible-height');
        };
        fitKeyboard();
        media.addEventListener('change', layout);
        viewport?.addEventListener('resize', fitKeyboard);
        return () => {
            media.removeEventListener('change', layout);
            viewport?.removeEventListener('resize', fitKeyboard);
        };
    }, []);

    useEffect(() => {
        const pop = () => {
            setError('');
            setWorkTarget(undefined);
            setSelected(locationChat());
            if (locationChat() === null) setRevision(value => value + 1);
            setActivity(activityLocation());
            setChannel(channelLocation());
            setFocusMessage(new URLSearchParams(location.search).get('message'));
            setFocusRevision(value => value + 1);
            setOverlayOpen(false);
        };
        window.addEventListener('popstate', pop);
        return () => window.removeEventListener('popstate', pop);
    }, []);

    useEffect(() => {
        const next = assistant.profile?.generation;
        if (next === undefined) return;
        if (generation.current !== undefined && next !== generation.current) setRevision(value => value + 1);
        generation.current = next;
    }, [assistant.profile?.generation]);

    useEffect(() => {
        const controller = new AbortController();
        const {signal} = controller;
        setConversationError('');
        api<Conversation[]>('/conversations', {signal}).then(items => {
            if (signal.aborted) return;
            setConversations(items);
            if (locationChat() !== null || activityLocation() || channelLocation() || createLock.current) return;
            if (new URLSearchParams(location.search).has('message')) {
                setAccessError(inaccessible);
                return;
            }
            if (items.length) navigate(items[0].id, null, false, true);
            else void create(true);
        }).catch(failure => {if (!signal.aborted) setConversationError(errorMessage(failure));});
        return () => controller.abort();
    }, [revision]);

    useEffect(() => {
        if (!current || !uuid.test(current) || (focusMessage !== null && !uuid.test(focusMessage))) {
            setPermission(undefined);
            setAccessError(current !== null || focusMessage !== null ? inaccessible : '');
            return;
        }
        // A new route needs its access decision even in a background or occluded window.
        if (channel) return;
        const controller = new AbortController();
        let timer: number | undefined;
        const query = focusMessage ? '?messageId=' + focusMessage : '';
        async function read(id: string) {
            try {
                const value = await api<typeof closed & {running?: boolean}>(`/conversations/${id}/access${query}`,
                    {signal: controller.signal});
                if (controller.signal.aborted) return;
                setPermission({id, message: focusMessage, value});
                setAccessError('');
                if (visible && chatting && value.running) timer = window.setTimeout(() => void read(id), 2000);
            } catch (failure) {
                if (controller.signal.aborted) return;
                if (failure instanceof ApiError && [403, 404, 410].includes(failure.status)) {
                    setPermission(undefined);
                    setAccessError(inaccessible);
                } else setAccessError(errorMessage(failure));
            }
        }
        void read(current);
        return () => {controller.abort(); window.clearTimeout(timer);};
    }, [current, focusMessage, focusRevision, revision, chatting, channel, visible]);

    useLayoutEffect(() => {
        if (!access || !chatting || !focusTarget.current) return;
        const target = document.getElementById(focusTarget.current) ?? document.getElementById('chat-title');
        target?.focus({preventScroll: true});
        focusTarget.current = null;
    }, [access, chatting, focusRevision]);

    function activityChanged() {
        setRevision(value => value + 1);
        attention.refresh();
    }

    function navigate(id: string, message?: string | null, writing = false, replace = false, delivery?: string) {
        setWorkTarget(undefined);
        setError('');
        setAccessError('');
        focusTarget.current = message || delivery ? null : writing ? 'message' : 'chat-title';
        const url = new URL(location.href);
        for (const key of ['activity', 'channel', 'kind', 'work', 'entry', 'thread', 'app']) url.searchParams.delete(key);
        url.searchParams.set('chat', id);
        if (message) url.searchParams.set('message', message);
        else url.searchParams.delete('message');
        if (delivery) url.searchParams.set('delivery', delivery);
        else url.searchParams.delete('delivery');
        if (url.href !== location.href) {
            if (replace) history.replaceState(null, '', url);
            else history.pushState(null, '', url);
        }
        setSelected(id);
        setActivity(null);
        setChannel(null);
        setFocusMessage(message ?? null);
        setFocusRevision(value => value + 1);
        setOverlayOpen(false);
    }

    function openActivity(destination: ActivityLocation) {
        const url = new URL(location.href);
        url.searchParams.delete('channel');
        url.searchParams.delete('kind');
        url.searchParams.set('activity', destination.tab);
        for (const key of ['work', 'entry', 'thread', 'app'] as const) {
            const value = destination[key];
            if (value) url.searchParams.set(key, value);
            else url.searchParams.delete(key);
        }
        if (url.href !== location.href) history.pushState(null, '', url);
        setActivity(destination);
        setChannel(null);
        setOverlayOpen(false);
        if (!activity || destination.entry !== activity.entry || (destination.tab === 'watching' && destination.work !== activity.work)) {
            requestAnimationFrame(() => document.getElementById('activity-title')?.focus({preventScroll: true}));
        }
    }

    function openChannel(destination: ChannelLocation, replace = false) {
        const url = new URL(location.href);
        url.searchParams.delete('activity');
        url.searchParams.delete('work');
        url.searchParams.set('channel', destination.settings === 'thread' ? 'thread-settings'
            : destination.settings === 'account' ? 'settings' : 'inbox');
        for (const key of ['thread', 'app', 'kind', 'entry'] as const) {
            const value = destination[key];
            if (value) url.searchParams.set(key, value);
            else url.searchParams.delete(key);
        }
        if (url.href !== location.href) {
            if (replace) history.replaceState(null, '', url);
            else history.pushState({fromActivity: !!activity,
                channelBack: !!destination.settings || (channel && !channel.thread && !!destination.thread)}, '', url);
        }
        setActivity(null);
        setChannel(destination);
        setOverlayOpen(false);
        if (destination.settings !== 'thread' && (!channel || destination.settings !== channel.settings)) {
            requestAnimationFrame(() => document.getElementById('channel-title')?.focus({preventScroll: true}));
        }
    }

    const chats = conversations.filter(item => item.entry === 'CHAT');
    const mainId = conversations.find(item => item.entry === 'MAIN')?.id ?? (activeModel?.main ? current : undefined);
    const assistantName = assistant.profile?.displayName || '私人助手';

    function openAssistant() {
        if (mainId) navigate(mainId);
        else if (stopped) openSettings('assistant');
        else void create(false, undefined, 'MAIN');
    }

    async function create(replace = false, prompt?: string, entry: Conversation['entry'] = 'CHAT') {
        if (createLock.current) return;
        createLock.current = true;
        setCreating(entry);
        setError('');
        const from = location.href;
        try {
            const item = await post<Conversation>(entry === 'MAIN' ? '/conversations/main' : '/conversations');
            if (entry === 'CHAT') setConversations(previous => [item, ...previous.filter(row => row.id !== item.id)]);
            if (from !== location.href) return;
            if (prompt) setReleasePrompt({id: item.id, text: prompt});
            navigate(item.id, null, true, replace);
        } catch (failure) {
            if (replace) setConversationError(errorMessage(failure));
            else setError(errorMessage(failure));
        } finally {
            createLock.current = false;
            setCreating(undefined);
        }
    }

    async function organize(id: string, action: 'archive' | 'unarchive' | 'delete') {
        if (organizeLock.current.has(id)) return;
        if (action === 'delete') {
            if (conversations.some(item => item.id === id && item.entry === 'MAIN')) {
                openSettings('assistant');
                return;
            }
            if (!window.confirm('删除这段对话？它将从历史和搜索中移除，来自此处的委托将停止。')) return;
        }
        organizeLock.current.add(id);
        setError('');
        try {
            await post(`/conversations/${id}/organize`, {action});
            setRevision(value => value + 1);
            if (action === 'delete' && locationChat() === id) {
                const url = new URL(location.href);
                url.searchParams.delete('chat');
                url.searchParams.delete('message');
                history.replaceState(null, '', url);
                setSelected(null);
                setFocusMessage(null);
            } else setOrganized(previous => ({id, version: (previous?.version ?? 0) + 1}));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            organizeLock.current.delete(id);
        }
    }

    function openSettings(section: SettingsSection) {
        setOverlayOpen(false);
        setSettingsSection(section);
    }

    function toggleSidebar() {
        if (isNarrow) {
            setOverlayOpen(!overlayOpen);
            requestAnimationFrame(() => (overlayOpen ? headerToggle.current : quickSearch.current)?.focus());
            return;
        }
        remember('sidebar-hidden', String(!dockedHidden));
        setDockedHidden(!dockedHidden);
        requestAnimationFrame(() => (dockedHidden ? quickSearch.current : headerToggle.current)?.focus());
    }

    useEffect(() => {
        function shortcut(event: globalThis.KeyboardEvent) {
            if (event.isComposing || document.querySelector('dialog[open], :popover-open')) return;
            if (event.key === 'Escape' && mobileSidebar) {
                event.preventDefault();
                toggleSidebar();
            }
            if (!(mac ? event.metaKey : event.ctrlKey) || event.shiftKey || event.altKey || event.repeat) return;
            const key = event.key.toLowerCase();
            if (!['k', 'b', 'n'].includes(key)) return;
            event.preventDefault();
            if (key === 'k') setShowSearch(true);
            if (key === 'b') toggleSidebar();
            if (key === 'n') void create();
        }
        window.addEventListener('keydown', shortcut);
        return () => window.removeEventListener('keydown', shortcut);
    });

    function changeSidebarWidth(width: number) {
        const value = clampSidebar(width);
        setSidebarWidth(value);
        remember('sidebar-width', String(value));
    }

    function beginResize(event: PointerEvent<HTMLDivElement>) {
        if (event.button !== 0) return;
        event.preventDefault();
        resize.current = {x: event.clientX, width: sidebarWidth};
        event.currentTarget.setPointerCapture(event.pointerId);
        event.currentTarget.focus();
        workspace.current?.classList.add('resizing');
    }

    function endResize() {
        resize.current = null;
        workspace.current?.classList.remove('resizing');
    }

    function sizeFromKeyboard(event: KeyboardEvent<HTMLDivElement>) {
        const widths: Record<string, number> = {ArrowLeft: sidebarWidth - 20, ArrowRight: sidebarWidth + 20,
            Home: minSidebarWidth, End: maxSidebarWidth};
        if (widths[event.key] === undefined) return;
        event.preventDefault();
        changeSidebarWidth(widths[event.key]);
    }

    async function signOut() {
        try {
            await post('/session/logout');
        } catch (failure) {
            setError(errorMessage(failure));
            return;
        }
        onSignOut();
    }

    function selectModel(model: Choice) {
        if (current) setChoices(previous => ({...previous, [current]: model}));
    }

    const sidebarButton = <button ref={headerToggle} className="icon-button show-sidebar" type="button"
        aria-label={isNarrow ? '会话列表' : '显示侧栏'} aria-controls="workspace-sidebar" aria-expanded={sidebarVisible}
        title={isNarrow ? '会话列表' : `显示侧栏（${modifier}B）`} aria-keyshortcuts={mac ? 'Meta+B' : 'Control+B'}
        onClick={toggleSidebar}><Icon name={isNarrow ? 'menu' : 'side'}/></button>;
    const pending = attention.data?.pending ?? 0;

    return <AssistantStopped value={stopped}><div ref={workspace} className={`workspace${dockedHidden ? ' sidebar-collapsed' : ''}${mobileSidebar ? ' sidebar-overlay' : ''}`}
        style={{'--sidebar-width': `${sidebarWidth}px`} as CSSProperties}>
        <aside id="workspace-sidebar" className="sidebar" aria-label="会话" inert={!sidebarVisible}>
            <div className="sidebar-brand">
                <Brand/>
                <button type="button" className="icon-button" aria-label={isNarrow ? '关闭侧栏' : '隐藏侧栏'}
                    aria-keyshortcuts={mac ? 'Meta+B' : 'Control+B'}
                    title={isNarrow ? '关闭侧栏' : `隐藏侧栏（${modifier}B）`} onClick={toggleSidebar}><Icon name="side"/></button>
            </div>
            <nav className="sidebar-primary" aria-label="工作区导航">
                <button type="button" className="new-chat nav-action" onClick={() => void create()} disabled={!!creating}
                    aria-keyshortcuts={mac ? 'Meta+N' : 'Control+N'}>
                    <Icon name="plus"/>{creating === 'CHAT' ? '正在新建…' : '新建对话'}<kbd aria-hidden="true">{modifier}N</kbd>
                </button>
                <button ref={quickSearch} type="button" className="nav-action" aria-haspopup="dialog" aria-expanded={showSearch}
                    aria-keyshortcuts={mac ? 'Meta+K' : 'Control+K'} onClick={() => setShowSearch(true)}>
                    <Icon name="search"/>搜索<kbd aria-hidden="true">{modifier}K</kbd></button>
                {!assistant.profile?.deleted && <button type="button" className="nav-action assistant-link"
                    data-conversation-id={mainId} aria-current={chatting && mainId && current === mainId ? 'page' : undefined}
                    disabled={!!creating || (!assistant.profile && !assistant.error)} title={assistantName}
                    onClick={openAssistant}><AssistantAvatar profile={assistant.profile}/>
                    <span className="assistant-name">{assistantName}</span>{assistant.profile?.paused && <small>已暂停</small>}
                </button>}
                <button type="button" className="nav-action" aria-current={activity ? 'page' : undefined}
                    onClick={() => openActivity({tab: 'pending'})}>
                    <Icon name="activity"/>活动{pending > 0 && <span className="activity-count" aria-label={`${pending} 条待处理`}>
                        {pending > 99 ? '99+' : pending}</span>}
                </button>
                <button type="button" className="nav-action" aria-current={channel ? 'page' : undefined}
                    onClick={() => openChannel(lastChannel(owner))}>
                    <Icon name="channel"/>Channel
                </button>
            </nav>
            <nav className="session-list" aria-label="会话列表">
                <div className="session-heading">
                    <h2><button type="button" className="session-fold" aria-expanded={showConversations} aria-controls="conversation-history"
                        onClick={() => {
                            remember('conversations-folded', String(showConversations));
                            setShowConversations(!showConversations);
                        }}>对话<Icon name="chevron"/></button></h2>
                </div>
                <div id="conversation-history" hidden={!showConversations}>
                    {chats.length === 0 && <p className="session-empty">还没有对话</p>}
                    {chats.map(item => <div className="session-row" key={item.id}>
                        <button type="button" title={item.title} data-conversation-id={item.id} className="session-link"
                            aria-current={chatting && current === item.id ? 'page' : undefined} onClick={() => navigate(item.id)}>
                            <span>{item.title}</span>
                            {item.updatedAt && <time dateTime={item.updatedAt} aria-hidden="true">{relativeTime(item.updatedAt)}</time>}
                        </button>
                        <ActionMenu label={`${item.title}的会话操作`} className="session-menu" actions={[
                            {label: '归档', icon: 'archive', run: () => void organize(item.id, 'archive')},
                            {label: '删除对话', icon: 'trash', danger: true, run: () => void organize(item.id, 'delete')},
                        ]}/>
                    </div>)}
                </div>
            </nav>
            <footer className="sidebar-footer">
                {releases.entry}
                <div className="sidebar-footer-row">
                    <button type="button" className="nav-action settings-entry" aria-haspopup="dialog"
                        onClick={() => openSettings('general')}><Icon name="gear"/>设置</button>
                    <div className="account">
                        <button type="button" className="account-name" title={username} aria-label={username + '，账号与安全'}
                            onClick={() => openSettings('account')}>{username}</button>
                        <button type="button" onClick={signOut}>退出</button>
                    </div>
                </div>
                <ConnectionStatus/>
            </footer>
            <div className="sidebar-resize" role="separator" tabIndex={0} aria-label="侧栏宽度" aria-orientation="vertical"
                aria-controls="workspace-sidebar" aria-valuemin={minSidebarWidth} aria-valuemax={maxSidebarWidth} aria-valuenow={sidebarWidth}
                onPointerDown={beginResize} onLostPointerCapture={endResize} onPointerCancel={endResize}
                onPointerMove={event => {if (resize.current) changeSidebarWidth(resize.current.width + event.clientX - resize.current.x);}}
                onDoubleClick={() => changeSidebarWidth(defaultSidebarWidth)} onKeyDown={sizeFromKeyboard}/>
        </aside>
        {mobileSidebar && <div className="sidebar-scrim" onClick={toggleSidebar} aria-hidden="true"/>}
        <RefreshSearch value={showSearch ? refreshSearch : null}>
        <main className="workspace-main" inert={mobileSidebar}>
            {error && <div className="workspace-error" role="alert">{error}</div>}
            {(conversationError || modelError) && <div className="workspace-error" role="alert">
                {conversationError ? '会话加载失败，' + conversationError : '模型加载失败，' + modelError}{' '}
                <button type="button" onClick={() => {
                    if (conversationError) setRevision(value => value + 1);
                    if (modelError) reloadModels();
                }}>重试</button>
            </div>}
            {chatting && accessError && <div className="workspace-error" role="alert">{accessError}{' '}
                {accessError === inaccessible
                    ? <button type="button" onClick={() => setShowSearch(true)}>选择对话</button>
                    : <button type="button" onClick={() => setFocusRevision(value => value + 1)}>重试</button>}
            </div>}
            {!access && chatting && <div className="workspace-loading" role="status">
                {sidebarButton}{!conversationError && !accessError && '正在打开对话…'}
            </div>}
            {current && access && <PollingEnabled value={chatting}><div className="workspace-chat" hidden={!chatting}>
                <Chat {...chatProps} key={current} composerPreferences={composerPreferences} assistant={assistant} releaseIntro={chatting && !mobileSidebar ? releases.intro : null}
                    releasePrompt={releasePrompt?.id === current ? releasePrompt.text : undefined} clearPrompt={() => setReleasePrompt(undefined)} conversationId={current} owner={owner} models={models}
                    onActivity={activityChanged}
                    navigate={navigate} focusMessage={focusMessage} focusRevision={focusRevision}
                    focusDelivery={chatting ? new URLSearchParams(location.search).get('delivery') : null}
                    workTarget={chatting && workTarget?.conversationId === current ? workTarget : undefined}
                    clearTarget={() => setWorkTarget(undefined)}
                    selectedModel={choices[current]} onSelectModel={selectModel} onModelContext={setChatModel}
                    openSettings={openSettings} organize={action => void organize(current, action)}
                    organizationVersion={organized?.id === current ? organized.version : 0}
                    openReceipt={entry => openActivity({tab: 'log', entry})}
                    openWorkActivity={work => openActivity({tab: 'watching', work})} sidebarButton={chatting ? sidebarButton : null}/>
            </div></PollingEnabled>}
            {channel && <ChannelView owner={owner} selection={channel} open={openChannel} models={models} sidebarButton={sidebarButton}/>}
            {activity && <Activity selection={activity} open={openActivity} models={models} conversations={conversations} current={current} sidebarButton={sidebarButton}
                amend={target => {navigate(target.conversationId, null, true); setWorkTarget(target);}}
                onChanged={activityChanged} onSettings={() => openSettings('connections')} onChannel={openChannel}
                onChat={(id, message, delivery) => navigate(id, message, false, false, delivery)} onCreate={() => void create()}/>}
        </main>
        </RefreshSearch>
        {releases.dialog(destination => {
            setOverlayOpen(false);
            if (destination === 'activity') openActivity({tab: 'pending'});
            else setSettingsSection(destination);
        }, text => {
            if (current && access?.send) {
                setReleasePrompt({id: current, text});
                navigate(current, null, true);
            } else void create(false, text);
        })}
        <HistorySearch shown={showSearch} open={navigate} close={() => setShowSearch(false)} revision={revision + searchRevision}
            actions={[
                {title: '新建对话', detail: '开始新话题', shortcut: `${modifier}N`, run: () => void create()},
                ...(assistant.profile && !assistant.profile.deleted ? [{title: assistantName, detail: '打开私人助手', run: openAssistant}] : []),
                {title: '活动', detail: '待处理的事项', run: () => openActivity({tab: 'pending'})},
                {title: 'Channel', detail: '渠道会话', run: () => openChannel(lastChannel(owner))},
                {title: '打开设置', detail: '通用设置', run: () => openSettings('general')},
            ]}
            conversations={chats}/>
        <SettingsDialog composerPreferences={composerPreferences} onComposerChange={value => {
            setComposerPreferences(value);
            remember('followUp', value.followUp);
            remember('enter', value.enter);
        }} session={session} assistant={assistant} section={settingsSection} models={models} onModelsChange={setModels} choice={activeModel?.choice ?? choices[current ?? ''] ?? models[0]}
            onSelectModel={activeModel?.locked || !current ? undefined : selectModel} onClose={() => setSettingsSection(null)}
            appearance={appearance} onAppearanceChange={setAppearance}/>
    </div></AssistantStopped>;
}

function clearWorkspace(owner: string) {
    try {
        sessionStorage.removeItem('linkmind.channel.' + owner);
        const prefixes = ['pending', 'stop', 'recovery'].map(name => `linkmind.${name}.${owner}.`);
        prefixes.push('linkmind.work.control.', 'linkmind.schedule.', 'linkmind.voice.');
        for (const key of Object.keys(sessionStorage)) {
            if (prefixes.some(prefix => key.startsWith(prefix))) sessionStorage.removeItem(key);
        }
    } catch { /* Storage restrictions must not leave the previous workspace visible. */ }
    history.replaceState(null, '', location.pathname);
}

function restorePreferences(user: Session) {
    if (user.role !== 'ADMIN') return;
    // Keep the old workspace's per-chat search preference and any unsent requests in this browser.
    try {
        for (const [storage, names] of [[localStorage, ['webSearch']], [sessionStorage, ['channel', 'pending', 'stop', 'recovery']]] as const) {
            for (const key of Object.keys(storage)) {
                const prefix = names.map(name => 'linkmind.' + name + '.local').find(p => key === p || key.startsWith(p + '.'));
                if (!prefix) continue;
                const next = prefix.slice(0, -5) + user.owner + key.slice(prefix.length);
                if (storage.getItem(next) === null) storage.setItem(next, storage.getItem(key)!);
                storage.removeItem(key);
            }
        }
    } catch { /* Browser storage is optional. */ }
}

function App() {
    const [session, setSession] = useState<Session | null>();
    const [error, setError] = useState('');
    const channel = useRef<BroadcastChannel | null>(null);

    function enter(user: Session) {
        restorePreferences(user);
        bindOwner(user.owner);
        setError('');
        setSession(user);
    }

    function leave(message = '') {
        if (session) clearWorkspace(session.owner);
        bindOwner();
        setSession(null);
        setError(message);
    }

    useLayoutEffect(() => {
        const theme = preference('theme');
        if (theme === 'light' || theme === 'dark') document.documentElement.dataset.theme = theme;
    }, []);

    useEffect(() => {
        const controller = new AbortController();
        api<Session>('/session', {signal: controller.signal}).then(enter).catch(failure => {
            if (controller.signal.aborted) return;
            if (!(failure instanceof ApiError && failure.status === 401)) setError(errorMessage(failure));
            setSession(null);
        });
        return () => controller.abort();
    }, []);

    useEffect(() => {
        const updates = new BroadcastChannel('linkmind.account');
        channel.current = updates;
        updates.onmessage = () => {
            if (session) clearWorkspace(session.owner);
            location.replace(location.pathname);
        };
        const expired = () => leave('登录已失效，请重新登录');
        const restored = (e: PageTransitionEvent) => { if (e.persisted) location.reload(); };
        window.addEventListener('linkmind-session-expired', expired);
        window.addEventListener('pageshow', restored);
        return () => {
            window.removeEventListener('linkmind-session-expired', expired);
            window.removeEventListener('pageshow', restored);
            updates.close();
        };
    }, [session]);

    if (session === undefined) return <main className="connecting" role="status">正在连接 LinkMind…</main>;
    return session ? <Workspace key={session.owner} session={session} onSignOut={() => {
        channel.current?.postMessage('logout');
        leave();
    }}/> : <SignIn onSignIn={user => {
        channel.current?.postMessage('login');
        enter(user);
    }} initialError={error}><ConnectionStatus/></SignIn>;
}

createRoot(document.getElementById('root')!).render(<><App/><Splash/></>);
