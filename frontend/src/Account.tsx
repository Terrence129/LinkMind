import {Brand} from './Brand';
import {useCallback, useEffect, useState, type FormEvent, type ReactNode} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {Icon} from './WorkspaceControls';
import './account.css';

export type Session = {owner: string; username: string; role: 'USER' | 'ADMIN' | 'REPLAY'};
type Mode = 'login' | 'register' | 'recover' | 'change' | 'generate';
type Field = 'username' | 'password' | 'confirmation' | 'code' | 'currentPassword';
type Errors = Partial<Record<Field, string>>;
const passwordHint = '15 至 128 个字符，可以用一句好记的话';
const nameHint = '3 至 32 个英文字母、数字、下划线或短横线';
const action = {login: '登录', register: '创建账号', recover: '重置密码', change: '保存新密码', generate: '生成恢复码'};

// Adapted from LibreChat LoginForm, Registration and SecretInput (MIT, ../LICENSE.LibreChat).
function AccountField({id, label, autoComplete, error, hint, initial, focus}: {
    id: Field; label: string; autoComplete: string; error?: string; hint?: string; initial?: string; focus: boolean;
}) {
    const [isVisible, setIsVisible] = useState(false);
    const toggleVisibility = useCallback(() => setIsVisible(prev => !prev), []);
    const secret = id !== 'username';
    const errorId = id + '-error';
    return <div className="account-field">
        <div className="account-input">
            <input id={id} name={id} type={!secret || isVisible ? 'text' : 'password'}
                autoCapitalize="none" autoCorrect="off" spellCheck={false} autoComplete={autoComplete}
                required aria-invalid={!!error} aria-describedby={error ? errorId : hint ? id + '-hint' : undefined}
                defaultValue={initial} autoFocus={focus} placeholder=" "/>
            <label htmlFor={id}>{label}</label>
            {secret && <button type="button" className="icon-button reveal-secret"
                onClick={toggleVisibility} aria-label={(isVisible ? '隐藏' : '显示') + label}>
                <Icon name={isVisible ? 'eyeOff' : 'eye'}/>
            </button>}
        </div>
        {error ? <small id={errorId} className="form-error" role="alert">{error}</small>
            : hint && <small id={id + '-hint'}>{hint}</small>}
    </div>;
}

function AccountForm({mode, username, onDone, onSignIn, onUsername, focus, children}: {
    mode: Mode; username?: string; onDone?: (message: string, code?: string) => void; onSignIn?: (session: Session) => void;
    onUsername?: (name: string) => void; focus?: Field; children?: ReactNode;
}) {
    const [busy, setBusy] = useState(false);
    const [errors, setErrors] = useState<Errors>({});
    const [error, setError] = useState('');
    const settings = mode === 'change' || mode === 'generate';
    const newPassword = mode === 'register' || mode === 'recover' || mode === 'change';

    async function submit(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        if (busy) return;
        const form = event.currentTarget;
        const values = new FormData(form);
        const read = (field: Field) => String(values.get(field) ?? '');
        const name = read('username').trim();
        const password = read('password');
        const currentPassword = read('currentPassword');
        const code = read('code').trim();
        const invalid: Errors = {};
        if (!settings && !name) invalid.username = '请输入用户名';
        else if (mode === 'register' && !/^[a-zA-Z0-9_-]{3,32}$/.test(name)) invalid.username = nameHint;
        if (settings && !currentPassword) invalid.currentPassword = '请输入当前密码';
        if (mode === 'recover' && !code) invalid.code = '请输入事先保存的恢复码';
        if (mode === 'login' && !password) invalid.password = '请输入密码';
        if (newPassword) {
            const length = Array.from(password.normalize()).length;
            if (!password.trim() || length < 15 || length > 128) invalid.password = passwordHint;
            if (read('confirmation') !== password) invalid.confirmation = '两次输入的密码不一致';
        }
        setError('');
        setErrors(invalid);
        const first = Object.keys(invalid)[0];
        if (first) {
            (form.elements.namedItem(first) as HTMLInputElement).focus();
            return;
        }
        setBusy(true);
        try {
            if (mode === 'recover') {
                await post('/session/recover', {username: name, code, newPassword: password});
                onDone?.('密码已重置，请使用新密码登录');
            } else if (mode === 'change') {
                await post('/session/password', {currentPassword, newPassword: password});
                onDone?.('密码已更新，其他设备已退出。请重新生成恢复码。');
            } else if (mode === 'generate') {
                const result = await post<{code: string}>('/session/recovery-code', {currentPassword});
                onDone?.('请保存恢复码，关闭后将无法再次查看。', result.code);
            } else {
                const session = await post<Session>(mode === 'login' ? '/session' : '/session/register',
                    {username: name, password});
                onSignIn?.(session);
            }
        } catch (failure) {
            if (mode === 'register' && failure instanceof ApiError && failure.status === 409) {
                setErrors({username: failure.message});
                (form.elements.namedItem('username') as HTMLInputElement).select();
            } else {
                setError(errorMessage(failure));
            }
        } finally {
            setBusy(false);
        }
    }

    function field(id: Field, label: string, autoComplete: string, hint?: string) {
        return <AccountField key={id} id={id} label={label} autoComplete={autoComplete} error={errors[id]} hint={hint}
            initial={id === 'username' ? username : undefined} focus={id === focus}/>;
    }

    return <form className="account-form" noValidate method="post" onSubmit={submit} onInput={event => {
        const id = (event.target as HTMLInputElement).name as Field;
        if (id === 'username') onUsername?.((event.target as HTMLInputElement).value);
        setErrors(current => ({...current, [id]: undefined, ...(id === 'password' && {confirmation: undefined})}));
        setError('');
    }}>
        <fieldset disabled={busy}>
            {settings ? <>
                <input hidden readOnly autoComplete="username" name="username" value={username}/>
                {field('currentPassword', '当前密码', 'current-password')}
            </> : field('username', '用户名', 'username', mode === 'register' ? nameHint : undefined)}
            {mode === 'recover' && field('code', '恢复码', 'off')}
            {mode !== 'generate' && field('password', mode === 'change' || mode === 'recover' ? '新密码' : '密码',
                newPassword ? 'new-password' : 'current-password', newPassword ? passwordHint : undefined)}
            {newPassword && field('confirmation', '确认密码', 'new-password')}
            {error && <p className="form-error" role="alert">{error}</p>}
            <button type="submit" className={settings ? 'settings-button ink' : 'account-submit'} disabled={busy}>
                {busy ? '正在提交…' : action[mode]}
            </button>
        </fieldset>
        {children && <fieldset className="account-navigation" disabled={busy}>{children}</fieldset>}
    </form>;
}

type Entry = 'login' | 'register' | 'recover';

export function SignIn({onSignIn, initialError, children}: {
    onSignIn: (session: Session) => void; initialError: string; children: ReactNode;
}) {
    const [mode, setMode] = useState<Entry>('login');
    const [notice, setNotice] = useState('');
    const [name, setName] = useState('');
    const [focus, setFocus] = useState<Field>();
    function switchTo(next: Entry, message = '') {
        setFocus(name ? next === 'recover' ? 'code' : 'password' : 'username');
        setMode(next);
        setNotice(message);
    }

    return <main className="sign-in">
        <header><Brand/>{children}</header>
        <section aria-labelledby="access-title">
            <h1 id="access-title">{{login: '欢迎回来', register: '创建账号', recover: '重置密码'}[mode]}</h1>
            {mode === 'recover' && <p className="access-help">输入你在「账号与安全」中保存的一次性恢复码。重置后，所有设备都需要重新登录。</p>}
            {!focus && initialError && <p role="alert" className="form-error">{initialError}</p>}
            {notice && <p role="status" className="access-notice">{notice}</p>}
            <AccountForm key={mode} mode={mode} username={name} focus={focus} onUsername={setName}
                onSignIn={onSignIn} onDone={message => switchTo('login', message)}>
                {mode === 'login' && <button type="button" className="access-link forgot" onClick={() => switchTo('recover')}>忘记密码？</button>}
                <div className="access-switch">
                    {mode === 'login' ? <>还没有账号？<button type="button" className="access-link" onClick={() => switchTo('register')}>注册</button></>
                        : <>{mode === 'register' && '已有账号？'}<button type="button" className="access-link" onClick={() => switchTo('login')}>返回登录</button></>}
                </div>
            </AccountForm>
        </section>
    </main>;
}

type Member = {owner: string; username: string; enabled: boolean};

function Members() {
    const [users, setUsers] = useState<Member[]>();
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const [confirm, setConfirm] = useState<string>();
    const [revision, setRevision] = useState(0);
    useEffect(() => {
        const controller = new AbortController();
        setError('');
        api<Member[]>('/session/users', {signal: controller.signal}).then(setUsers)
            .catch(failure => { if (!controller.signal.aborted) setError(errorMessage(failure)); });
        return () => controller.abort();
    }, [revision]);

    async function toggle(user: Member) {
        if (user.enabled && confirm !== user.owner) return setConfirm(user.owner);
        setBusy(true);
        try {
            await api('/session/users/' + user.owner, {method: 'PUT', headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({enabled: !user.enabled})});
            setConfirm(undefined);
            setRevision(value => value + 1);
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setBusy(false);
        }
    }

    return <section className="settings-block">
        <h3>用户管理</h3>
        {error && <p className="settings-error" role="alert">{error} <button onClick={() => setRevision(v => v + 1)}>重试</button></p>}
        {!users && !error && <p className="settings-note">正在读取用户…</p>}
        {users && <div className="settings-card">
            {users.length === 0 && <div className="settings-row settings-note">还没有其他注册用户</div>}
            {users.map(user => <div className="settings-row" key={user.owner}>
                <div className="settings-label"><strong>{user.username}</strong>
                    <small>{confirm === user.owner ? '停用会让该用户退出登录，已有数据会保留。' : user.enabled ? '正常' : '已停用'}</small>
                </div>
                {confirm === user.owner && <button className="settings-button" onClick={() => setConfirm(undefined)}>取消</button>}
                <button className={'settings-button' + (user.enabled ? ' danger' : '')} disabled={busy} onClick={() => void toggle(user)}>
                    {user.enabled ? confirm === user.owner ? '确认停用' : '停用' : '启用'}
                </button>
            </div>)}
        </div>}
    </section>;
}

export function AccountSettings({session}: {session: Session}) {
    const [mode, setMode] = useState<'change' | 'generate'>();
    const [notice, setNotice] = useState('');
    const [code, setCode] = useState('');
    const [copied, setCopied] = useState(false);
    const admin = session.role === 'ADMIN';

    function show(next?: 'change' | 'generate', message = '', recovery = '') {
        setMode(next);
        setNotice(message);
        setCode(recovery);
        setCopied(false);
    }

    return <>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label"><strong>{session.username ?? session.owner}</strong>
                    <small>{admin ? '管理员' : '普通用户'}</small></div>
            </div>
            {session.role !== 'REPLAY' && <>
                <div className="settings-row">
                    <div className="settings-label"><strong>登录密码</strong><small>修改后其他设备会退出。</small></div>
                    <button className="settings-button" onClick={() => show(mode === 'change' ? undefined : 'change')}>
                        {mode === 'change' ? '取消' : '修改密码'}</button>
                </div>
                <div className="settings-row">
                    <div className="settings-label"><strong>一次性恢复码</strong><small>用于重置密码。新码会替换旧码。</small></div>
                    <button className="settings-button" onClick={() => show(mode === 'generate' ? undefined : 'generate')}>
                        {mode === 'generate' ? '取消' : '生成恢复码'}</button>
                </div>
            </>}
        </div>
        {mode && <section className="account-edit">
            <h3>{mode === 'change' ? '修改密码' : '验证当前密码'}</h3>
            <AccountForm key={mode} mode={mode} username={session.username} onDone={(message, value) => show(undefined, message, value)}/>
        </section>}
        {notice && <p role="status" className="settings-note">{notice}</p>}
        {code && <div className="recovery-code">
            <code>{code}</code>
            <button className="settings-button" type="button" onClick={async () => {
                try { await navigator.clipboard.writeText(code); setCopied(true); }
                catch { setNotice('无法复制，请手动选中并保存恢复码。'); }
            }}>{copied ? '已复制' : '复制'}</button>
            <button className="settings-button" onClick={() => show()}>关闭</button>
        </div>}
        {admin && <Members/>}
    </>;
}
