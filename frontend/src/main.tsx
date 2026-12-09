import {useEffect, useState} from 'react';
import type {FormEvent} from 'react';
import {createRoot} from 'react-dom/client';
import {api, ApiError, errorMessage, post} from './api';
import type {AvailableModel, Conversation} from './api';
import {Chat} from './Chat';
import {HistorySearch} from './HistorySearch';
import './styles.css';

type Session = {owner: string};

function ConnectionStatus() {
    const [state, setState] = useState('正在检查连接');
    const [attempt, setAttempt] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        api<{status: string}>('/health', {signal: controller.signal})
            .then(result => setState(result.status === 'up' ? '连接正常' : '连接不可用'))
            .catch(() => { if (!controller.signal.aborted) setState('连接不可用'); });
        return () => controller.abort();
    }, [attempt]);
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

function Workspace({owner, onSignOut}: {owner: string; onSignOut: () => void}) {
    const [main, setMain] = useState<Conversation | null>(null);
    const [conversations, setConversations] = useState<Conversation[]>([]);
    const [models, setModels] = useState<AvailableModel[]>([]);
    const [selected, setSelected] = useState(locationChat);
    const [focusMessage, setFocusMessage] = useState(() => new URLSearchParams(location.search).get('message'));
    const [revision, setRevision] = useState(0);
    const [error, setError] = useState('');
    const [creating, setCreating] = useState(false);
    const [sidebar, setSidebar] = useState(false);
    const current = selected ?? main?.id;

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
            setFocusMessage(new URLSearchParams(location.search).get('message'));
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

    function navigate(id: string, message?: string | null) {
        const url = new URL(location.href);
        url.searchParams.set('chat', id);
        if (message) url.searchParams.set('message', message);
        else url.searchParams.delete('message');
        if (url.href !== location.href) history.pushState(null, '', url);
        setSelected(id);
        setFocusMessage(message ?? null);
        setSidebar(false);
    }

    async function create() {
        setCreating(true);
        setError('');
        try {
            const item = await post<Conversation>('/conversations');
            setConversations(previous => [item, ...previous]);
            setRevision(value => value + 1);
            navigate(item.id);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setCreating(false);
        }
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

    return <div className="workspace">
        <header className="mobile-header">
            <button type="button" aria-expanded={sidebar} aria-controls="workspace-sidebar"
                onClick={() => setSidebar(value => !value)}>会话列表</button>
            <strong>LinkMind</strong>
        </header>
        <aside id="workspace-sidebar" className={sidebar ? 'sidebar open' : 'sidebar'}>
            <div className="brand">LinkMind</div>
            <button className="new-chat" onClick={create} disabled={creating}>{creating ? '正在新建…' : '＋ 新建对话'}</button>
            <HistorySearch open={navigate} revision={revision}/>
            <nav aria-label="会话列表">
                {main && <button aria-current={current === main.id ? 'page' : undefined}
                    onClick={() => navigate(main.id)}>{main.title}</button>}
                <h2>历史对话</h2>
                {conversations.length === 0 && <p className="muted">还没有普通对话</p>}
                {conversations.map(item => <button key={item.id} title={item.title}
                    aria-current={current === item.id ? 'page' : undefined}
                    onClick={() => navigate(item.id)}>{item.title}</button>)}
            </nav>
            <div className="sidebar-footer">
                <ConnectionStatus/>
                <div className="account"><span>{owner}</span><button onClick={signOut}>退出</button></div>
            </div>
        </aside>
        <main className="workspace-main">
            {error && <div className="workspace-error" role="alert">{error}</div>}
            {current && <Chat key={current} conversationId={current} owner={owner} models={models}
                onActivity={() => setRevision(value => value + 1)} navigate={navigate} focusMessage={focusMessage}
                goHome={() => {if (main) navigate(main.id);}}/>}
        </main>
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
