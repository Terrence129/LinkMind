import type {ComposerPreferences} from './followUp';
import {Brand, Splash} from './Brand';
import {lazy, Suspense, useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {CSSProperties, KeyboardEvent, PointerEvent} from 'react';
import {createRoot} from 'react-dom/client';
import {api, ApiError, bindOwner, errorMessage, post} from './api';
import type {AvailableModel, Choice, Conversation} from './api';
import {Chat, type ChatModelContext} from './Chat';
import {HistorySearch} from './HistorySearch';
import {AssistantAvatar, useAssistantProfile} from './AssistantSettings';
import type {SettingsSection} from './SettingsDialog';
import {fontSizes, type Appearance} from './appearance';
// Settings load on first open. Their styles stay here so the cascade order does not change.
import './account.css';
import './settings.css';
import {ActionMenu, Icon} from './WorkspaceControls';
import {Activity, activityLocation, type ActivityLocation} from './Activity';
import {ChannelView, channelLocation, lastChannel, type ChannelLocation} from './ChannelView';
import {PollingEnabled, usePolling} from './usePolling';
import './styles.css';
import {useReleases} from './Releases';
import './activity.css';

import {SignIn, type Session} from './Account';

const SettingsDialog = lazy(() => import('./SettingsDialog').then(m => ({default: m.SettingsDialog})));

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
    const [main, setMain] = useState<Conversation | null>(null);
    const [conversations, setConversations] = useState<Conversation[]>([]);
    const [conversationError, setConversationError] = useState('');
    const {data: models = [], error: modelError, refresh: reloadModels, setData: setModels} = usePolling<AvailableModel[]>('/models');
    const assistant = useAssistantProfile();
    const releases = useReleases();
    const [releasePrompt, setReleasePrompt] = useState<string>();
    const [selected, setSelected] = useState(locationChat);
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
    const [revision, setRevision] = useState(0);
    const [error, setError] = useState('');
    const [creating, setCreating] = useState(false);
    const [dockedHidden, setDockedHidden] = useState(() => preference('sidebar-hidden') === 'true');
    const [sidebarWidth, setSidebarWidth] = useState(() => clampSidebar(Number(preference('sidebar-width')) || defaultSidebarWidth));
    const [isNarrow, setIsNarrow] = useState(() => matchMedia(overlayWidth).matches);
    const [overlayOpen, setOverlayOpen] = useState(false);
    const [showConversations, setShowConversations] = useState(() => preference('conversations-folded') !== 'true');
    const [showSearch, setShowSearch] = useState(false);
    const [settingsSection, setSettingsSection] = useState<SettingsSection | null>(null);
    // Once opened, the dialog stays mounted so it keeps its state between visits, as before.
    const [settingsUsed, setSettingsUsed] = useState(false);
    if (settingsSection !== null && !settingsUsed) setSettingsUsed(true);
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
    const current = selected ?? main?.id;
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
            setSelected(locationChat());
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
        const controller = new AbortController();
        const {signal} = controller;
        setConversationError('');
        const failed = (failure: unknown) => { if (!signal.aborted) setConversationError(errorMessage(failure)); };
        if (assistant.profile?.deleted) setMain(null);
        else if (assistant.profile && !main) post<Conversation>('/conversations/main', undefined, signal)
            .then(item => { if (!signal.aborted) setMain(item); }).catch(failed);
        api<Conversation[]>('/conversations', {signal})
            .then(items => { if (!signal.aborted) setConversations(items.filter(item => item.entry === 'CHAT')); }).catch(failed);
        return () => controller.abort();
    }, [revision, assistant.profile?.deleted]);

    function navigate(id: string, message?: string | null, writing = false) {
        const url = new URL(location.href);
        for (const key of ['activity', 'channel', 'kind', 'work', 'entry', 'thread', 'app']) url.searchParams.delete(key);
        url.searchParams.set('chat', id);
        if (message) url.searchParams.set('message', message);
        else url.searchParams.delete('message');
        if (url.href !== location.href) history.pushState(null, '', url);
        setSelected(id);
        setActivity(null);
        setChannel(null);
        setFocusMessage(message ?? null);
        setFocusRevision(value => value + 1);
        setOverlayOpen(false);
        if (!message) requestAnimationFrame(() => {
            const target = document.getElementById(writing ? 'message' : 'chat-title');
            target?.focus({preventScroll: true});
        });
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

    async function create() {
        if (createLock.current) return;
        createLock.current = true;
        setCreating(true);
        setError('');
        try {
            const item = await post<Conversation>('/conversations');
            setConversations(previous => [item, ...previous]);
            setRevision(value => value + 1);
            navigate(item.id, null, true);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            createLock.current = false;
            setCreating(false);
        }
    }

    async function organize(id: string, action: 'archive' | 'unarchive' | 'delete') {
        if (organizeLock.current.has(id)) return;
        if (action === 'delete' && !window.confirm('删除这段普通聊天？它将从历史和搜索结果中移除。')) return;
        organizeLock.current.add(id);
        setError('');
        try {
            await post(`/conversations/${id}/organize`, {action});
            setRevision(value => value + 1);
            if (action === 'delete' && new URLSearchParams(location.search).get('chat') === id && main) navigate(main.id);
            else setOrganized(previous => ({id, version: (previous?.version ?? 0) + 1}));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            organizeLock.current.delete(id);
        }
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

    return <div ref={workspace} className={`workspace${dockedHidden ? ' sidebar-collapsed' : ''}${mobileSidebar ? ' sidebar-overlay' : ''}`}
        style={{'--sidebar-width': `${sidebarWidth}px`} as CSSProperties}>
        <aside id="workspace-sidebar" className="sidebar" aria-label="会话" inert={!sidebarVisible}>
            <div className="sidebar-brand">
                <Brand/>
                <button type="button" className="icon-button" aria-label={isNarrow ? '关闭侧栏' : '隐藏侧栏'}
                    aria-keyshortcuts={mac ? 'Meta+B' : 'Control+B'}
                    title={isNarrow ? '关闭侧栏' : `隐藏侧栏（${modifier}B）`} onClick={toggleSidebar}><Icon name="side"/></button>
            </div>
            <nav className="sidebar-primary" aria-label="工作区导航">
                <button type="button" className="new-chat nav-action" onClick={() => void create()} disabled={creating}
                    aria-keyshortcuts={mac ? 'Meta+N' : 'Control+N'}>
                    <Icon name="plus"/>{creating ? '正在新建…' : '新建对话'}<kbd aria-hidden="true">{modifier}N</kbd>
                </button>
                <button ref={quickSearch} type="button" className="nav-action" aria-haspopup="dialog" aria-expanded={showSearch}
                    aria-keyshortcuts={mac ? 'Meta+K' : 'Control+K'} onClick={() => setShowSearch(true)}>
                    <Icon name="search"/>搜索<kbd aria-hidden="true">{modifier}K</kbd></button>
                {main && <button type="button" className="nav-action" aria-current={chatting && current === main.id ? 'page' : undefined}
                    onClick={() => navigate(main.id)}><AssistantAvatar profile={assistant.profile}/><span className="assistant-name">{assistant.profile?.displayName || main.title}</span></button>}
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
                    <h2><button type="button" className="session-fold" aria-expanded={showConversations} aria-controls="ordinary-conversations"
                        onClick={() => {
                            remember('conversations-folded', String(showConversations));
                            setShowConversations(!showConversations);
                        }}>对话<Icon name="chevron"/></button></h2>
                    <button type="button" className="icon-button" aria-label="添加会话" title="新建普通对话"
                        disabled={creating} onClick={() => void create()}><Icon name="plus"/></button>
                </div>
                <div id="ordinary-conversations" hidden={!showConversations}>
                    {conversations.length === 0 && <p className="session-empty">还没有普通对话</p>}
                    {conversations.map(item => <div className="session-row" key={item.id}>
                        <button type="button" title={item.title} className="session-link"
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
                        onClick={() => setSettingsSection('general')}><Icon name="gear"/>设置</button>
                    <div className="account">
                        <button type="button" className="account-name" title={username} aria-label={username + '，账号与安全'}
                            onClick={() => setSettingsSection('account')}>{username}</button>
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
        <main className="workspace-main" inert={mobileSidebar}>
            {error && <div className="workspace-error" role="alert">{error}</div>}
            {(conversationError || modelError) && <div className="workspace-error" role="alert">
                {conversationError ? '会话加载失败，' + conversationError : '模型加载失败，' + modelError}{' '}
                <button type="button" onClick={() => {
                    if (conversationError) setRevision(value => value + 1);
                    if (modelError) reloadModels();
                }}>重试</button>
            </div>}
            {!current && chatting && !conversationError && !modelError && <div className="workspace-loading" role="status">
                {assistant.profile?.deleted ? <>{sidebarButton}<button className="settings-button" onClick={() => setSettingsSection('assistant')}>重新创建私人助手</button></>
                    : assistant.error ? <button onClick={assistant.refresh}>助手设置读取失败，重试</button> : '正在打开工作区…'}
            </div>}
            {current && <PollingEnabled value={chatting}><div className="workspace-chat" hidden={!chatting}>
                <Chat key={current} composerPreferences={composerPreferences} assistant={assistant} releaseIntro={chatting && !mobileSidebar ? releases.intro : null}
                    releasePrompt={main?.id === current ? releasePrompt : undefined} clearPrompt={() => setReleasePrompt(undefined)} conversationId={current} owner={owner} models={models}
                    onActivity={() => {setRevision(value => value + 1); attention.refresh();}}
                    navigate={navigate} focusMessage={focusMessage} focusRevision={focusRevision}
                    selectedModel={choices[current]} onSelectModel={selectModel} onModelContext={setChatModel}
                    openSettings={setSettingsSection} organize={action => void organize(current, action)}
                    organizationVersion={organized?.id === current ? organized.version : 0}
                    openReceipt={entry => openActivity({tab: 'log', entry})}
                    openWorkActivity={work => openActivity({tab: 'watching', work})} sidebarButton={chatting ? sidebarButton : null}/>
            </div></PollingEnabled>}
            {channel && <ChannelView owner={owner} selection={channel} open={openChannel} models={models} sidebarButton={sidebarButton}/>}
            {activity && <Activity selection={activity} open={openActivity} models={models} mainId={main?.id} sidebarButton={sidebarButton}
                onChanged={attention.refresh} onSettings={() => setSettingsSection('connections')} onChannel={openChannel}
                onAssistant={() => {if (main) navigate(main.id);}}/>}
        </main>
        {releases.dialog(destination => {
            setOverlayOpen(false);
            if (destination === 'activity') openActivity({tab: 'pending'});
            else setSettingsSection(destination);
        }, text => {
            if (main) {
                setReleasePrompt(text);
                navigate(main.id, null, true);
            }
        })}
        <HistorySearch shown={showSearch} open={navigate} close={() => setShowSearch(false)} revision={revision}
            actions={[
                {title: '新建对话', detail: '普通聊天', shortcut: `${modifier}N`, run: () => void create()},
                {title: '活动', detail: '待处理的事项', run: () => openActivity({tab: 'pending'})},
                {title: 'Channel', detail: '渠道会话', run: () => openChannel(lastChannel(owner))},
                {title: '打开设置', detail: '通用设置', run: () => setSettingsSection('general')},
            ]}
            conversations={main ? [{...main, title: assistant.profile?.displayName || main.title}, ...conversations] : conversations}/>
        {settingsUsed && <Suspense fallback={null}><SettingsDialog composerPreferences={composerPreferences} onComposerChange={value => {
            setComposerPreferences(value);
            remember('followUp', value.followUp);
            remember('enter', value.enter);
        }} session={session} assistant={assistant} section={settingsSection} models={models} onModelsChange={setModels} choice={activeModel?.choice ?? choices[current ?? ''] ?? models[0]}
            onSelectModel={activeModel?.locked || !current ? undefined : selectModel} onClose={() => setSettingsSection(null)}
            appearance={appearance} onAppearanceChange={setAppearance}/></Suspense>}
    </div>;
}

function clearWorkspace(owner: string) {
    try {
        sessionStorage.removeItem('linkmind.channel.' + owner);
        const prefixes = ['pending', 'stop', 'recovery'].map(name => `linkmind.${name}.${owner}.`);
        prefixes.push('linkmind.work.control.', 'linkmind.voice.');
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
