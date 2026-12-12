import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {CSSProperties, FormEvent, KeyboardEvent, PointerEvent} from 'react';
import {createRoot} from 'react-dom/client';
import {api, ApiError, errorMessage, post} from './api';
import type {AvailableModel, Choice, Conversation} from './api';
import {Chat, type ChatModelContext} from './Chat';
import {HistorySearch} from './HistorySearch';
import {SettingsDialog} from './SettingsDialog';
import type {SettingsSection, Theme} from './SettingsDialog';
import {ActionMenu, Icon} from './WorkspaceControls';
import {Activity, activityLocation, type ActivityLocation} from './Activity';
import {usePolling} from './usePolling';
import './styles.css';
import {useReleases} from './Releases';
import './activity.css';

type Session = {owner: string};

function ConnectionStatus({failuresOnly = false}: {failuresOnly?: boolean}) {
    const [state, setState] = useState('正在检查连接');
    const [attempt, setAttempt] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        api<{status: string}>('/health', {signal: controller.signal})
            .then(result => setState(result.status === 'up' ? '连接正常' : '连接不可用'))
            .catch(() => { if (!controller.signal.aborted) setState('连接不可用'); });
        return () => controller.abort();
    }, [attempt]);
    if (failuresOnly && state !== '连接不可用') return null;
    return <div className="connection">
        <span role="status" data-state={state}>{state}</span>
        {state === '连接不可用' && <button onClick={() => {
            setState('正在检查连接');
            setAttempt(value => value + 1);
        }}>重新检查连接</button>}
    </div>;
}

type LoginOptions = {quickLogin: boolean; passwordLogin: boolean};

function SignIn({onSignIn, initialError}: {onSignIn: (session: Session) => void; initialError: string}) {
    const [options, setOptions] = useState<LoginOptions>();
    const [optionsError, setOptionsError] = useState('');
    const [attempt, setAttempt] = useState(0);
    const [error, setError] = useState(initialError);
    const [busy, setBusy] = useState(false);

    useEffect(() => {
        const controller = new AbortController();
        setOptionsError('');
        api<LoginOptions>('/session/options', {signal: controller.signal})
            .then(setOptions)
            .catch(failure => { if (!controller.signal.aborted) setOptionsError(errorMessage(failure)); });
        return () => controller.abort();
    }, [attempt]);

    async function signIn(path: string, credentials?: Record<string, FormDataEntryValue>) {
        setBusy(true);
        setError('');
        try {
            onSignIn(await post<Session>(path, credentials));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setBusy(false);
        }
    }

    function submitPassword(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        void signIn('/session', Object.fromEntries(new FormData(event.currentTarget)));
    }

    return <main className="sign-in">
        <div className="brand">LinkMind</div>
        <h1>登录本机工作区</h1>
        {options?.quickLogin && <button className="primary quick-sign-in" type="button" disabled={busy}
            onClick={() => void signIn('/session/local')}>以 local 进入</button>}
        {options?.passwordLogin && <form onSubmit={submitPassword}>
            <label>身份<input name="username" required autoComplete="username"/></label>
            <label>密码<input name="password" type="password" required autoComplete="current-password"/></label>
            <button className={options.quickLogin ? undefined : 'primary'} disabled={busy}>
                {busy ? '正在登录…' : '登录'}
            </button>
        </form>}
        {options && !options.quickLogin && !options.passwordLogin &&
            <p className="form-error" role="alert">此环境需要配置本机登录密码。</p>}
        {optionsError && <>
            <p className="form-error" role="alert">{optionsError}</p>
            <button type="button" onClick={() => setAttempt(value => value + 1)}>重新加载登录方式</button>
        </>}
        {!options && !optionsError && <p className="muted" role="status">正在加载登录方式…</p>}
        {error && <p className="form-error" role="alert">{error}</p>}
        <ConnectionStatus/>
    </main>;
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

function Workspace({owner, onSignOut}: {owner: string; onSignOut: () => void}) {
    const [main, setMain] = useState<Conversation | null>(null);
    const [conversations, setConversations] = useState<Conversation[]>([]);
    const [models, setModels] = useState<AvailableModel[]>([]);
    const releases = useReleases();
    const [releasePrompt, setReleasePrompt] = useState<string>();
    const [selected, setSelected] = useState(locationChat);
    const [activity, setActivity] = useState(activityLocation);
    const attention = usePolling<{pending: number}>('/activity/attention', true, 5000);
    const [focusMessage, setFocusMessage] = useState(() => new URLSearchParams(location.search).get('message'));
    const [focusRevision, setFocusRevision] = useState(0);
    const [revision, setRevision] = useState(0);
    const [error, setError] = useState('');
    const [creating, setCreating] = useState(false);
    const [dockedHidden, setDockedHidden] = useState(() => preference('sidebar-hidden') === 'true');
    const [sidebarWidth, setSidebarWidth] = useState(() => Number(preference('sidebar-width')) || defaultSidebarWidth);
    const [isNarrow, setIsNarrow] = useState(() => matchMedia(overlayWidth).matches);
    const [overlayOpen, setOverlayOpen] = useState(false);
    const [showConversations, setShowConversations] = useState(true);
    const [showSearch, setShowSearch] = useState(false);
    const [settingsSection, setSettingsSection] = useState<SettingsSection | null>(null);
    const [theme, setTheme] = useState<Theme>(() => {
        const value = preference('theme');
        return value === 'dark' || value === 'light' ? value : 'system';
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
        if (theme === 'system') delete document.documentElement.dataset.theme;
        else document.documentElement.dataset.theme = theme;
        remember('theme', theme);
        return () => {delete document.documentElement.dataset.theme;};
    }, [theme]);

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
        const controller = new AbortController();
        const {signal} = controller;
        Promise.all([post<Conversation>('/conversations/main', undefined, signal), api<AvailableModel[]>('/models', {signal})])
            .then(([assistant, choices]) => {
                setMain(assistant);
                setModels(choices);
            }).catch(failure => { if (!signal.aborted) setError(errorMessage(failure)); });
        const pop = () => {
            setSelected(locationChat());
            setActivity(activityLocation());
            setFocusMessage(new URLSearchParams(location.search).get('message'));
            setFocusRevision(value => value + 1);
            setOverlayOpen(false);
        };
        window.addEventListener('popstate', pop);
        return () => {
            window.removeEventListener('popstate', pop);
            controller.abort();
        };
    }, []);

    useEffect(() => {
        const controller = new AbortController();
        api<Conversation[]>('/conversations', {signal: controller.signal})
            .then(items => setConversations(items.filter(item => item.entry === 'CHAT')))
            .catch(failure => { if (!controller.signal.aborted) setError(errorMessage(failure)); });
        return () => controller.abort();
    }, [revision]);

    function navigate(id: string, message?: string | null, writing = false) {
        const url = new URL(location.href);
        for (const key of ['activity', 'work', 'entry', 'thread', 'app']) url.searchParams.delete(key);
        url.searchParams.set('chat', id);
        if (message) url.searchParams.set('message', message);
        else url.searchParams.delete('message');
        if (url.href !== location.href) history.pushState(null, '', url);
        setSelected(id);
        setActivity(null);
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
        url.searchParams.set('activity', destination.tab);
        for (const key of ['work', 'entry', 'thread', 'app'] as const) {
            const value = destination[key];
            if (value) url.searchParams.set(key, value);
            else url.searchParams.delete(key);
        }
        if (url.href !== location.href) history.pushState(null, '', url);
        setActivity(destination);
        setOverlayOpen(false);
        if (!activity || destination.entry !== activity.entry || (destination.tab === 'watching' && destination.work !== activity.work)) {
            requestAnimationFrame(() => document.getElementById('activity-title')?.focus({preventScroll: true}));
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
        const value = Math.max(minSidebarWidth, Math.min(maxSidebarWidth, width));
        setSidebarWidth(value);
        remember('sidebar-width', String(value));
    }

    function beginResize(event: PointerEvent<HTMLDivElement>) {
        if (event.button !== 0) return;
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
            const prefixes = ['pending', 'stop', 'recovery'].map(name => `linkmind.${name}.${owner}.`);
            for (const key of Object.keys(sessionStorage)) {
                if (prefixes.some(prefix => key.startsWith(prefix))) sessionStorage.removeItem(key);
            }
            history.replaceState(null, '', location.pathname);
            onSignOut();
        } catch (failure) {
            setError(errorMessage(failure));
        }
    }

    function selectModel(model: Choice) {
        if (current) setChoices(previous => ({...previous, [current]: model}));
    }

    const sidebarButton = <button ref={headerToggle} className="icon-button show-sidebar" type="button"
        aria-label={isNarrow ? '会话列表' : '显示侧栏'} aria-controls="workspace-sidebar" aria-expanded={sidebarVisible}
        onClick={toggleSidebar}><Icon name={isNarrow ? 'menu' : 'side'}/></button>;
    const pending = attention.data?.pending ?? 0;

    return <div ref={workspace} className={`workspace${dockedHidden ? ' sidebar-collapsed' : ''}${mobileSidebar ? ' sidebar-overlay' : ''}`}
        style={{'--sidebar-width': `${sidebarWidth}px`} as CSSProperties}>
        <aside id="workspace-sidebar" className="sidebar" aria-label="会话" inert={!sidebarVisible}>
            <div className="sidebar-brand">
                <span className="brand">LinkMind</span>
                <button type="button" className="icon-button" aria-label={isNarrow ? '关闭侧栏' : '隐藏侧栏'}
                    title={isNarrow ? '关闭侧栏' : `隐藏侧栏（${modifier}B）`} onClick={toggleSidebar}><Icon name="side"/></button>
            </div>
            <nav className="sidebar-primary" aria-label="工作区导航">
                <button type="button" className="new-chat nav-action" onClick={() => void create()} disabled={creating}
                    aria-keyshortcuts={mac ? 'Meta+N' : 'Control+N'}>
                    <Icon name="plus"/>{creating ? '正在新建…' : '新建对话'}<kbd aria-hidden="true">{modifier}N</kbd>
                </button>
                <button ref={quickSearch} type="button" className="nav-action" aria-haspopup="dialog"
                    aria-keyshortcuts={mac ? 'Meta+K' : 'Control+K'} onClick={() => setShowSearch(true)}>
                    <Icon name="search"/>搜索<kbd aria-hidden="true">{modifier}K</kbd></button>
                {main && <button type="button" className="nav-action" aria-current={!activity && current === main.id ? 'page' : undefined}
                    onClick={() => navigate(main.id)}><Icon name="assistant"/>{main.title}</button>}
                <button type="button" className="nav-action" aria-current={activity ? 'page' : undefined}
                    onClick={() => openActivity({tab: 'pending'})}>
                    <Icon name="activity"/>活动{pending > 0 && <span className="activity-count" aria-label={`${pending} 条待处理`}>
                        {pending > 99 ? '99+' : pending}</span>}
                </button>
            </nav>
            <nav className="session-list" aria-label="会话列表">
                <div className="session-heading">
                    <h2><button type="button" aria-expanded={showConversations} aria-controls="ordinary-conversations"
                        onClick={() => setShowConversations(!showConversations)}>对话<Icon name="chevron"/></button></h2>
                    <button type="button" className="icon-button" aria-label="添加会话" title="新建普通对话"
                        disabled={creating} onClick={() => void create()}><Icon name="plus"/></button>
                </div>
                <div id="ordinary-conversations" hidden={!showConversations}>
                    {conversations.length === 0 && <p className="session-empty">还没有普通对话</p>}
                    {conversations.map(item => <div className="session-row" key={item.id}>
                        <button type="button" title={item.title} className="session-link"
                            aria-current={!activity && current === item.id ? 'page' : undefined} onClick={() => navigate(item.id)}>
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
                    <div className="account"><span title={owner}>{owner}</span><button type="button" onClick={signOut}>退出</button></div>
                </div>
                <ConnectionStatus failuresOnly/>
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
            {!current && !activity && <div className="workspace-loading" role="status">正在打开工作区…</div>}
            {current && <div className="workspace-chat" hidden={Boolean(activity)}>
                <Chat key={current} releaseIntro={!activity && !mobileSidebar ? releases.intro : null}
                    releasePrompt={main?.id === current ? releasePrompt : undefined} clearPrompt={() => setReleasePrompt(undefined)} conversationId={current} owner={owner} models={models}
                    onActivity={() => {setRevision(value => value + 1); attention.refresh();}}
                    navigate={navigate} focusMessage={focusMessage} focusRevision={focusRevision}
                    selectedModel={choices[current]} onSelectModel={selectModel} onModelContext={setChatModel}
                    openSettings={setSettingsSection} organize={action => void organize(current, action)}
                    organizationVersion={organized?.id === current ? organized.version : 0}
                    openWorkActivity={work => openActivity({tab: 'watching', work})} sidebarButton={!activity ? sidebarButton : null}/>
            </div>}
            {activity && <Activity selection={activity} open={openActivity} models={models} mainId={main?.id} sidebarButton={sidebarButton}
                onChanged={attention.refresh} onSettings={() => setSettingsSection('connections')}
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
        <HistorySearch shown={showSearch} open={navigate} close={() => setShowSearch(false)}
            create={() => void create()} settings={() => setSettingsSection('general')} revision={revision}
            conversations={main ? [main, ...conversations] : conversations}/>
        <SettingsDialog section={settingsSection} models={models} choice={activeModel?.choice ?? choices[current ?? ''] ?? models[0]}
            onSelectModel={activeModel?.locked || !current ? undefined : selectModel} onClose={() => setSettingsSection(null)}
            theme={theme} onThemeChange={setTheme}/>
    </div>;
}

function App() {
    const [session, setSession] = useState<Session | null>();
    const [error, setError] = useState('');
    useEffect(() => {
        api<Session>('/session').then(setSession).catch(failure => {
            if (!(failure instanceof ApiError && failure.status === 401)) setError(errorMessage(failure));
            setSession(null);
        });
    }, []);

    if (session === undefined) return <main className="sign-in" role="status">正在连接 LinkMind…</main>;
    return session ? <Workspace key={session.owner} owner={session.owner} onSignOut={() => setSession(null)}/>
        : <SignIn onSignIn={setSession} initialError={error}/>;
}

createRoot(document.getElementById('root')!).render(<App/>);
