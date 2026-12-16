import {useEffect, useId, useRef, useState} from 'react';
import type {CSSProperties, FormEvent, ReactNode} from 'react';
import {api, ApiError, errorMessage} from './api';
import type {App, Auth, Bundle, Catalog, Connection, Request} from './connector';
import {filterTools} from './connector';
import {Icon} from './WorkspaceControls';
import icons from './connector-icons.json';

// FreeHand's brandTile and service picker (MIT, see ../../CONNECTOR_NOTICES.md).
// Only use bundled artwork for known HTTPS hosts. Never fetch a directory entry's icon.
function serviceHost(endpoint: string) {
    try {
        const url = new URL(endpoint);
        return url.protocol === 'https:' ? url.host : '';
    } catch { return ''; }
}

export function ServiceMark({name, endpoint}: {name: string; endpoint?: string}) {
    const host = endpoint && serviceHost(endpoint);
    const icon = host && Object.hasOwn(icons, host) ? icons[host as keyof typeof icons] : null;
    return <span className="svc-mark" aria-hidden="true">
        {icon ? <span className={icon.mono ? 'model-logo mono' : 'model-logo'}
            style={{'--logo': 'url("data:image/svg+xml,' + encodeURIComponent(icon.svg) + '")'} as CSSProperties}/> :
            <span className="initial">{Array.from(name.trim())[0]?.toUpperCase() || '?'}</span>}
    </span>;
}

function Search({label, placeholder, value, change}: {
    label: string; placeholder?: string; value: string; change: (value: string) => void;
}) {
    return <label className="cx-search">
        <Icon name="search"/>
        <input type="search" value={value} maxLength={200} onChange={e => change(e.target.value)}
            placeholder={placeholder ?? label} aria-label={label}/>
    </label>;
}

export function Directory({add, bundles}: {bundles?: Bundle[]; add: (app?: App) => void}) {
    const [text, setText] = useState('');
    const [remote, setRemote] = useState('');
    const [result, setResult] = useState<Catalog>();
    const [refresh, setRefresh] = useState(0);
    const [error, setError] = useState('');
    const query = text.trim();
    useEffect(() => {
        const request = new AbortController();
        const params = new URLSearchParams({query, remote: String(!!remote)});
        setResult(undefined);
        setError('');
        const timer = window.setTimeout(() => {
            api<Catalog>('/connectors/catalog?' + params, {signal: request.signal}, remote ? 60000 : 8000)
                .then(data => { if (!request.signal.aborted) setResult(data); })
                .catch(failure => { if (!request.signal.aborted) setError(errorMessage(failure)); });
        }, query && !remote ? 200 : 0);
        return () => {request.abort(); window.clearTimeout(timer);};
    }, [query, remote, refresh]);

    const apps = new Map<string, App>();
    for (const app of result?.apps ?? []) {
        const bundle = bundles?.find(b => b.services.some(s => s.id === app.id));
        const key = bundle ? 'group/' + bundle.id : app.id;
        if (!apps.has(key)) apps.set(key, bundle ? {...app, name: bundle.name, description: bundle.services.map(s => s.name).join('、')} : app);
    }
    return <div>
        <Search label="搜索应用目录" placeholder="按名称或用途搜索" value={text}
            change={value => {setText(value); setRemote('');}}/>
        <div className="cx-row cx-directory-note">
            <p>{remote ? '包含公共 MCP 目录的结果。连接前请核对来源。' :
                '默认只搜索本地应用。输入至少三个字符后，可选择将搜索词发送给公共 MCP 目录。'}</p>
            {Array.from(query).length >= 3 && !remote &&
                <button className="settings-button" onClick={() => setRemote(query)}>联网搜索</button>}
        </div>
        {error ? <p role="alert">{error} <button className="settings-button" onClick={() => setRefresh(v => v + 1)}>重试</button></p>
            : !result ? <p role="status">正在查找应用…</p> : <>
                {result.warning && <p role="status">{result.warning}</p>}
                {!result.apps.length && <p role="status">暂无匹配的应用。可换个搜索词或添加自定义连接。</p>}
            </>}
        <div className="service-grid">
            {Array.from(apps.values()).map(app => <button type="button" className="service-tile" key={app.id}
                aria-label={'连接 ' + app.name} title={app.description + ' · ' + app.provider + ' · ' + app.endpoint}
                onClick={() => add(app)}>
                <ServiceMark name={app.name} endpoint={app.endpoint}/>
                <span className="words"><b>{app.name}</b><span>{serviceHost(app.endpoint) || app.provider}</span></span>
            </button>)}
            <button type="button" className="service-tile" aria-label="自定义连接" onClick={() => add()}>
                <ServiceMark name="+"/>
                <span className="words"><b>自定义连接</b><span>远程 MCP 或 OpenAPI</span></span>
            </button>
        </div>
    </div>;
}

function Field({name, note, children}: {name: string; note?: string; children: ReactNode}) {
    return <label className="settings-row">
        <span className="settings-label"><strong>{name}</strong>{note && <small>{note}</small>}</span>
        {children}
    </label>;
}

function Secret({apiKey = false}: {apiKey?: boolean}) {
    return <Field name={apiKey ? "API Key" : "访问令牌"}>
        <input type="password" maxLength={8192} autoComplete="off" name="token" required/>
    </Field>;
}

const missingClientNote = '此服务需要在 LinkMind 后端配置 OAuth 客户端。配置后请刷新页面。';

export function ServiceSetup({bundle, request, accounts, connect}: {
    bundle: Bundle; request?: Request; accounts: Connection[]; connect: (fields: object) => void;
}) {
    const [reuse, setReuse] = useState('');
    const [selected, setSelected] = useState<string[]>(request?.appId ? [request.appId] : []);
    const linked = accounts.filter(a => a.credentialId && bundle.services.some(s => s.id === a.serviceId));
    const keys = new Map(linked.map(a => [a.credentialId, a]));
    const existing = keys.get(reuse);
    const available = bundle.services.filter(s => !existing || !linked.some(a =>
        a.credentialId === existing.credentialId && a.serviceId === s.id));
    const chosen = available.filter(s => selected.includes(s.id));
    const target = request ? chosen.find(s => s.id === request.appId && s.endpoint === request.endpoint) : chosen[0];
    return <form className="cx-stack" onSubmit={e => {
        e.preventDefault();
        if (!target || (reuse && !existing)) return;
        const data = new FormData(e.currentTarget);
        connect({setup: {appId: target.id, endpoint: target.endpoint, auth: 'API_KEY', requestId: request?.id,
            account: existing?.account ?? data.get('account'), token: existing ? undefined : data.get('token')},
            services: chosen.map(({id, endpoint}) => ({id, endpoint})), reuse: existing?.id, version: existing?.version});
        const secret = e.currentTarget.elements.namedItem('token');
        if (secret instanceof HTMLInputElement) secret.value = '';
    }}>
        {request && <p>{request.reason}</p>}
        <div className="settings-card">
            {keys.size > 0 && <Field name="使用凭据">
                <select value={reuse} onChange={e => {setReuse(e.target.value); setSelected(request?.appId ? [request.appId] : []);}}>
                    <option value="">新增账号</option>
                    {Array.from(keys.values()).map(a => <option key={a.credentialId} value={a.credentialId}>{a.account} · {a.credentialId?.slice(0, 6)}</option>)}
                </select>
            </Field>}
            {!existing && <>
                <Field name="账号备注"><input name="account" required maxLength={160} defaultValue="个人"/></Field>
                <Secret apiKey/>
            </>}
        </div>
        <label className="cx-check"><input type="checkbox" checked={available.length > 0 && chosen.length === available.length}
            onChange={e => setSelected(e.target.checked ? available.map(s => s.id) : request?.appId ? [request.appId] : [])}/>
            <span>选择全部 MCP 服务</span></label>
        <div className="settings-card">
            {available.map(s => <label key={s.id} className="settings-row">
                <input type="checkbox" checked={selected.includes(s.id)} disabled={request?.appId === s.id}
                    onChange={e => setSelected(e.target.checked ? [...selected, s.id] : selected.filter(id => id !== s.id))}/>
                <span className="settings-label"><strong>{s.name}</strong><small>{s.description}</small>
                    <small className="cx-address">{s.endpoint}</small></span>
            </label>)}
            {!available.length && <p className="settings-row">该账号已连接所有服务。</p>}
        </div>
        {request && !target && <p role="alert">请返回核对已有连接或重新确认服务地址。</p>}
        <label className="cx-check" key={reuse + selected.join('/')}>
            <input required type="checkbox"/>
            <span>我同意将 API Key 提交给所选地址，启用首次发现的工具。声明只读且无破坏性的工具可自动查询，参数不限。本人直接委托的低风险操作可执行，高风险或风险不明时先确认。查询可能计费，结果会交给模型。</span>
        </label>
        <div className="settings-actions"><button className="settings-button ink" disabled={!target}>连接所选服务（{chosen.length}）</button></div>
    </form>;
}

type SetupProps = {missingClients?: string[]; app?: App; request?: Request; connect: (body: Record<string, unknown> & {auth: string}) => void};

export function Setup({app, request, connect, missingClients}: SetupProps) {
    const target = app ?? request;
    const appId = app?.id ?? request?.appId;
    const [endpoint, setEndpoint] = useState(target?.endpoint ?? '');
    const [customApi, setCustomApi] = useState(!!request?.spec);
    const missing = !customApi && missingClients?.includes(endpoint.trim());
    const [auth, setAuth] = useState<Auth>(customApi || missing ? 'TOKEN' : 'OAUTH');
    const [issue, setIssue] = useState('');
    const spec = useRef<HTMLTextAreaElement>(null);
    const addressLabel = customApi ? 'API 基础地址（含路径前缀）' : 'MCP 服务地址';

    function submit(event: FormEvent<HTMLFormElement>) {
        event.preventDefault();
        if (auth === 'OAUTH' && missing) return;
        const data = new FormData(event.currentTarget);
        const json = spec.current?.value.trim();
        if (json) {
            try {
                if (new Blob([json]).size > 512 * 1024) throw Error();
                JSON.parse(json);
            } catch {
                setIssue('请提供格式正确、大小不超过 512 KB 的 OpenAPI JSON。');
                spec.current?.focus();
                return;
            }
        }
        connect({...Object.fromEntries(data), endpoint: endpoint.trim(), auth, appId, spec: json, requestId: request?.id});
        const secret = event.currentTarget.elements.namedItem('token');
        if (secret instanceof HTMLInputElement) secret.value = '';
    }

    return <form className="cx-stack" onSubmit={submit}>
        {request && <p>{request.reason}</p>}
        {app && <p>{app.provider} · {app.description}</p>}
        <div className="settings-card">
            {!target && <div className="settings-row">
                <span className="settings-label"><strong>接入方式</strong></span>
                <div className="settings-segments" role="group" aria-label="接入方式">
                    {[false, true].map(value => <button type="button" key={String(value)}
                        className="settings-segment" aria-pressed={value === customApi} onClick={() => {
                            if (customApi === value) return;
                            setCustomApi(value); setIssue(''); setAuth(value ? 'TOKEN' : 'OAUTH');
                        }}>{value ? 'OpenAPI' : '远程 MCP'}</button>)}
                </div>
            </div>}
            {appId ? <input type="hidden" name="name" value={target?.name}/> :
                <Field name="应用名称" note="在连接列表中显示的名称。">
                    <input type="text" name="name" defaultValue={target?.name} readOnly={!!request}
                        required maxLength={120} pattern=".*\S.*"/>
                </Field>}
            {target?.endpoint ? <div className="settings-row">
                <span className="settings-label"><strong>{addressLabel}</strong></span>
                <bdi className="cx-address">{endpoint}</bdi>
            </div> : <Field name={addressLabel}>
                <input type="url" required value={endpoint} onChange={e => setEndpoint(e.target.value)} dir="ltr"
                    maxLength={2048} placeholder="https://…" autoComplete="off"/>
            </Field>}
            {customApi && <Field name="OpenAPI 描述（JSON）">
                <textarea required ref={spec} aria-invalid={!!issue} aria-describedby={issue ? 'cx-spec-issue' : undefined}
                    rows={7} spellCheck={false} defaultValue={request?.spec} readOnly={!!request?.spec}
                    onChange={() => setIssue('')}/>
                {issue && <span role="alert" id="cx-spec-issue">{issue}</span>}
            </Field>}
            <Field name="账号或工作区备注" note="用来区分同一应用的不同连接。授权时请核对实际账号。">
                <input type="text" name="account" required maxLength={160} pattern=".*\S.*" placeholder="例如 团队工作区"/>
            </Field>
            <Field name="认证方式" note={missing ? missingClientNote : undefined}>
                <select value={auth} onChange={e => setAuth(e.target.value as Auth)}>
                    {!customApi && <option value="OAUTH" disabled={missing}>使用 OAuth 登录{missing && "（未配置）"}</option>}
                    <option value="TOKEN">使用 Bearer 令牌</option>
                    <option value="NONE">无需凭据</option>
                </select>
            </Field>
            {auth === 'TOKEN' && <Secret/>}
        </div>
        <label className="cx-check" key={endpoint + auth}>
            <input required type="checkbox"/>
            <span>我信任上述服务地址，允许 LinkMind 向它{auth === 'TOKEN' ? '提交此令牌并' : ''}查询可用能力。{auth === 'OAUTH' && '默认申请该服务公布的全部权限，请在授权页核对。'}连接后默认启用全部工具。服务声明为只读的工具可自动读取，无需逐次确认，查询参数不限，数据可能返回给模型。本人明确委托的低风险写入可直接执行，高风险或风险不明时先确认。</span>
        </label>
        <div className="settings-actions">
            <button className="settings-button ink" disabled={auth === 'OAUTH' && missing}>{auth === 'OAUTH' ? '开始登录' : '连接并启用全部工具'}</button>
        </div>
    </form>;
}

type ManageProps = {
    missingClient?: boolean;
    connection: Connection; authorizationUrl?: string; forRequest: boolean;
    change: (action: string, fields?: object) => void;
};

export function Manage({connection, authorizationUrl, forRequest, change, missingClient}: ManageProps) {
    const [edit, setEdit] = useState(false);
    const [confirm, setConfirm] = useState<'authorize' | 'disconnect'>();
    const blocked = connection.auth === 'OAUTH' && missingClient;
    const shared = connection.auth === 'API_KEY';
    const pending = connection.status === 'DRAFT' && !shared;
    const paused = connection.status === 'PAUSED';
    const ready = connection.status === 'READY';
    const review = connection.status === 'REVIEW';
    return <>
        <div className="settings-label">
            <strong>{connection.kind === 'MCP' ? '远程 MCP' : 'OpenAPI'} · {connection.auth === 'OAUTH' ?
                'OAuth' : shared ? 'API Key · 共享 ' + connection.credentialId?.slice(0, 6) : connection.auth === 'TOKEN' ? '令牌' : '无需凭据'}</strong>
            <small><bdi className="cx-address">{connection.endpoint}</bdi></small>
            {(ready || paused) && <small>暂停、重新认证或修改权限会终止相关关注和待确认的操作。</small>}
        </div>
        {blocked && <p role="status">{missingClientNote}若服务支持访问令牌，也可通过「添加应用」另建令牌连接。</p>}
        {connection.error && <p role="alert">{connection.error}</p>}
        {pending && <div className="cx-row">
            <p role="status">请在新标签页完成登录后返回。若未自动打开，请点击授权链接。</p>
            {authorizationUrl && /^https:\/\//i.test(authorizationUrl) &&
                <a href={authorizationUrl} target="_blank" rel="noopener noreferrer">打开授权页（新标签页）</a>}
        </div>}
        {confirm === 'disconnect' ? <div className="cx-stack">
            <p>断开后，助手将失去此连接的访问权。已提交的外部操作不会撤销。</p>
            <div className="cx-row">
                <button className="settings-button danger" onClick={() => change('disconnect')}>确认断开</button>
                {shared && <button className="settings-button danger" onClick={() => change('disconnectAll')}>断开共用此 Key 的全部服务</button>}
                <button className="settings-button" onClick={() => setConfirm(undefined)}>取消</button>
            </div>
        </div> : confirm === 'authorize' ? <form className="cx-stack" onSubmit={e => {
            e.preventDefault();
            const data = new FormData(e.currentTarget);
            change('authorize', {...Object.fromEntries(data), enableAll: data.has('enableAll')});
            e.currentTarget.reset();
        }}>
            <p>{shared ? "更换 Key 会清除共用它的全部服务权限，停止相关关注和待确认操作。已暂停服务保持暂停，恢复前请重新检查工具。" : "重新认证会清除原有工具权限。"}{connection.auth === 'OAUTH' && '默认申请该服务公布的全部权限，请在授权页核对。'}</p>
            <label className="cx-check">
                <input type="checkbox" name="enableAll" defaultChecked={!shared}/>
                <span>重新认证后启用全部工具，只读工具可自动读取并将结果返回给模型。本人直接委托的低风险操作可执行，高风险或风险不明时先确认。取消勾选可在认证后自行选择工具。</span>
            </label>
            {(shared || connection.auth === 'TOKEN') && <div className="settings-card"><Secret apiKey={shared}/></div>}
            <div className="cx-row">
                <button className="settings-button ink" disabled={blocked}>确认重新认证</button>
                <button type="button" className="settings-button" onClick={() => setConfirm(undefined)}>取消</button>
            </div>
        </form> : <>
            <div className="cx-row conn-links">
                {ready && <button className="settings-button" onClick={() => change('pause')}>暂停</button>}
                {((ready && !forRequest) || paused) && <button className="settings-button" aria-expanded={edit} onClick={() => setEdit(v => !v)}>
                    {edit ? '放弃修改' : paused ? '核对并恢复' : '调整权限'}
                </button>}
                {!pending && <button className="settings-button" onClick={() => change('refresh')}>重新检查工具</button>}
                {connection.auth !== 'NONE' && <button className="settings-button" disabled={blocked} onClick={() => setConfirm('authorize')}>{shared ? '更换共享 Key' : '重新认证'}</button>}
                <button className="settings-button danger" onClick={() => setConfirm('disconnect')}>断开连接</button>
            </div>
            {review || edit || (ready && forRequest) ? <Permissions connection={connection} change={change} forRequest={forRequest}/> :
                (ready || paused) && <details className="settings-disclosure">
                    <summary>已授权 {connection.allowed.length} 项工具</summary>
                    {connection.tools.filter(tool => connection.allowed.includes(tool.name)).map(tool =>
                        <div className="settings-row" key={tool.name}>
                            <bdi>{tool.name}</bdi><small>{connection.automatic.includes(tool.name) ? '允许自动读取'
                                : tool.readOnly || tool.destructive ? '逐次确认' : '按风险确认'}</small>
                        </div>)}
                </details>}
        </>}
    </>;
}

type ProbeResult = {status: string; detail: string; data?: unknown};
const probeLabels: Record<string, string> = {
    RETURNED: '服务已返回', DENIED: '服务拒绝访问', NOT_FOUND: '服务返回 404', FAILED: '验证失败',
};

function Probe({connection, tool}: {connection: Connection; tool: string}) {
    const [text, setText] = useState('');
    const [result, setResult] = useState<ProbeResult>();
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const request = useRef<AbortController | null>(null);
    const input = useRef<HTMLTextAreaElement>(null);
    const issueId = useId();

    useEffect(() => () => request.current?.abort(), []);

    async function verify() {
        if (request.current) return;
        setResult(undefined); setError('');
        let args: unknown;
        try {
            args = JSON.parse(text);
            if (!args || typeof args !== 'object' || Array.isArray(args)) throw Error();
        } catch {
            setError('参数须为 JSON 对象。没有参数时请输入 {}。');
            input.current?.focus();
            return;
        }
        const controller = new AbortController();
        request.current = controller;
        setBusy(true);
        try {
            const response = await api<ProbeResult>('/connectors/' + connection.id + '/probe', {
                method: 'POST', signal: controller.signal, headers: {'Content-Type': 'application/json'},
                body: JSON.stringify({version: connection.version, tool, arguments: args}),
            }, 60000);
            if (!controller.signal.aborted) setResult(response);
        } catch (failure) {
            if (!controller.signal.aborted) setResult({status: 'FAILED', detail:
                failure instanceof ApiError && failure.status === 400 ? '请核对当前权限、版本和参数定义。' :
                    '没有收到可靠结果，可能已经发送。请先核实外部状态。'});
        } finally {
            request.current = null;
            if (!controller.signal.aborted) setBusy(false);
        }
    }

    return <details>
        <summary>验证只读接口</summary>
        <div className="cx-stack">
            <p>仅本次向 <bdi>{connection.endpoint}</bdi> 发送下方参数，调用 <bdi>{tool}</bdi>。请勿填写密钥。
                结果仅供核对，不证明账号身份，也不会启用工具或变更权限。</p>
            <label className="cx-field">验证参数（JSON 对象）
                <textarea ref={input} rows={3} placeholder="{}" spellCheck={false} autoComplete="off" value={text}
                    disabled={busy} aria-invalid={!!error} aria-describedby={error ? issueId : undefined}
                    onChange={e => {setText(e.target.value); setError(''); setResult(undefined);}}/>
            </label>
            {error && <span role="alert" id={issueId}>{error}</span>}
            <button type="button" className="settings-button" disabled={busy} onClick={() => void verify()}>
                {busy ? '正在验证…' : '仅验证一次'}
            </button>
            {result && <div>
                <p role={result.status === 'RETURNED' ? 'status' : 'alert'}>
                    <strong>{probeLabels[result.status] ?? result.status}</strong> · {result.detail}
                </p>
                {result.data != null && <pre>{JSON.stringify(result.data, null, 2)}</pre>}
                <button className="settings-button" type="button" onClick={() => {setResult(undefined); setText('');}}>清除本次验证</button>
            </div>}
        </div>
    </details>;
}

function Permissions({connection, change, forRequest}: Omit<ManageProps, 'authorizationUrl'>) {
    const [allowed, setAllowed] = useState(() => new Set(connection.allowed));
    const [automatic, setAutomatic] = useState(() => new Set(connection.automatic));
    const [query, setQuery] = useState('');
    const [facet, setFacet] = useState<'all' | 'allowed' | 'read' | 'review'>('all');
    const [limit, setLimit] = useState(20);
    const [issue, setIssue] = useState('');
    const visible = filterTools(connection.tools, {query, facet}, allowed);
    const toggle = (before: Set<string>, key: string, on: boolean) => {
        const next = new Set(before);
        if (on) next.add(key); else next.delete(key);
        return next;
    };

    return <form className="cx-stack" onSubmit={event => {
        event.preventDefault();
        if (!allowed.size) {setIssue('请选择至少一项工具。需要停止访问时，可暂停或断开连接。'); return;}
        change('activate', {allowed: Array.from(allowed), automatic: Array.from(automatic)});
    }}>
        <div><strong>选择助手可使用的工具</strong>
            <p>首次连接成功后，全部工具默认开启。声明只读且无破坏性的工具默认允许自动读取。本人直接委托的低风险操作可执行，高风险或风险不明时先确认。你可以逐项关闭自动读取或停用工具。</p></div>
        <div className="cx-row">
            <Search label="搜索工具" value={query} change={value => {setLimit(20); setQuery(value);}}/>
            <select value={facet} aria-label="筛选工具" onChange={e => {setLimit(20); setFacet(e.target.value as typeof facet);}}>
                <option value="all">全部工具</option><option value="read">声明只读</option>
                <option value="review">可写或未知</option><option value="allowed">已选择</option>
            </select>
        </div>
        <div className="settings-card">
            {visible.slice(0,limit).map(tool => <div className="cx-tool" key={tool.name}>
                <label className="settings-row">
                    <span className="settings-label"><strong><bdi>{tool.name}</bdi></strong>
                        <small>{tool.destructive ? '破坏性操作 · 逐次确认' : tool.readOnly ? '声明只读' : '未声明只读 · 按风险确认'} · {tool.description}</small>
                    </span>
                    <input className="settings-switch" type="checkbox" checked={allowed.has(tool.name)} onChange={e => {
                        setIssue('');
                        setAllowed(toggle(allowed, tool.name, e.target.checked));
                        if (!e.target.checked) setAutomatic(toggle(automatic, tool.name, false));
                    }}/>
                </label>
                {tool.readOnly && !tool.destructive && allowed.has(tool.name) && <label className="settings-row">
                    <span className="settings-label"><strong>允许此工具自动读取</strong>
                        <small>按工具授权，不限制不同查询参数。读取的数据可能返回给模型。</small>
                    </span>
                    <input className="settings-switch" type="checkbox" checked={automatic.has(tool.name)}
                        onChange={e => setAutomatic(toggle(automatic, tool.name, e.target.checked))}/>
                </label>}
                <details><summary>参数定义</summary><pre>{JSON.stringify(tool.inputSchema, null, 2)}</pre></details>
                {(connection.status === 'REVIEW' || (connection.status === 'READY' && connection.allowed.includes(tool.name))) &&
                    connection.kind === 'OPENAPI' && tool.readOnly === true &&
                    <Probe connection={connection} tool={tool.name}/>}
            </div>)}
            {!visible.length && <p className="settings-empty">没有匹配的工具。</p>}
        </div>
        {visible.length > limit && <button type="button" className="settings-button" onClick={() => setLimit(v => v + 20)}>显示更多工具</button>}
        {issue && <p role="alert">{issue}</p>}
        <label className="cx-check" key={JSON.stringify([Array.from(allowed),Array.from(automatic)])}>
            <input type="checkbox" required/>
            <span>我已核对服务、实际账号和数据范围，允许助手按上述设置使用这些工具。不会自动导入历史或开启持续关注。</span>
        </label>
        <div className="settings-actions">
            <small className="settings-note" role="status">已选 {allowed.size} 项 · 自动读取 {automatic.size} 项</small>
            <button className="settings-button ink">{forRequest ? '授权并继续原任务' : '保存并启用'}</button>
        </div>
    </form>;
}
