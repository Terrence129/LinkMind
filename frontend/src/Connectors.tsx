import {lazy, Suspense, useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {ReactNode, Ref} from 'react';
import {api, errorMessage} from './api';
import {formatDateTime} from './dateTime';
import {usePolling} from './usePolling';
import type {App, Bundle, Change, Confirmation, Connection, Request, Snapshot} from './connector';
import {dateTime, frequency, logStatus, requestTitle, status} from './connector';
import {Icon} from './WorkspaceControls';
import './connectors.css';

const loadSetup = () => import('./ConnectorSetup');
const Directory = lazy(() => loadSetup().then(m => ({default: m.Directory})));
const Manage = lazy(() => loadSetup().then(m => ({default: m.Manage})));
const ServiceMark = lazy(() => loadSetup().then(m => ({default: m.ServiceMark})));
const ServiceSetup = lazy(() => loadSetup().then(m => ({default: m.ServiceSetup})));
const Setup = lazy(() => loadSetup().then(m => ({default: m.Setup})));

const path = '/connectors';
type View = {page: 'list' | 'catalog'} | {page: 'review'; requestId: string} |
    {page: 'add'; app?: App; repeat?: Pick<Connection, 'name' | 'endpoint'>; credential?: string; requestId?: string} |
    {page: 'detail'; id: string; service?: boolean; requestId?: string; authorizationUrl?: string};

// A receipt can be enqueued shortly after approval. Refresh history when it arrives.
// Ownership comes from the server, never a prefix in a user-authored message.
export function useConnectorReceipts(conversation: string, reload: () => void) {
    const {data} = usePolling<string[]>(path + '/receipts?conversationId=' + encodeURIComponent(conversation), true, 6000);
    const previous = useRef<Set<string>>(new Set());
    useEffect(() => {
        if (data && data.some(id => !previous.current.has(id))) {
            previous.current = new Set(data);
            reload();
        }
    }, [data, reload]);
    return new Set(data ?? []);
}

type Feed = Pick<Snapshot, 'watches' | 'history'> & {
    connections: Pick<Connection, 'id' | 'account' | 'name'>[];
};

export function ConnectorActivity({tab, settings}: {tab: 'watching' | 'log'; settings: () => void}) {
    const {data, error, refresh} = usePolling<Feed>(path + '/activity', true, 12000);
    const [filter, setFilter] = useState('');
    if (error) return <p role="alert">{error} <button onClick={refresh}>重试读取应用操作</button></p>;
    if (!data || !(tab === 'log' ? data.history.length : data.watches.length)) return null;
    const items = tab === 'log' ? data.history : data.watches;
    const accounts = data.connections.filter(account => items.some(item => item.connectionId === account.id));
    const selected = accounts.find(account => account.id === filter)?.id;
    const feed = {...data, history: tab === 'log' ? data.history : [], watches: tab === 'watching' ? data.watches : []};
    return <section aria-label="应用连接记录" className="cx cx-activity">
        <div className="cx-row">
            <h3>{tab === 'log' ? '应用操作' : '应用关注'}</h3>
            {accounts.length > 1 && <select aria-label="筛选应用账号" value={selected ?? ''} onChange={e => setFilter(e.target.value)}>
                <option value="">全部账号</option>
                {accounts.map(item => <option key={item.id} value={item.id}>{item.name} · {item.account}</option>)}
            </select>}
            <button className="cx-button" onClick={settings}>管理应用连接</button>
        </div>
        <Activity data={feed} connectionId={selected}/>
    </section>;
}

export function ConnectorRequests({conversationId, changed, onCount}: {
    conversationId?: string; changed: () => void; onCount?: (count: number) => void;
}) {
    const query = conversationId ? '?conversationId=' + encodeURIComponent(conversationId) : '';
    const {data, refresh, error} = usePolling<Request[]>(path + '/requests' + query, true, 4000);
    useEffect(() => { if (data) onCount?.(data.length); }, [data, onCount]);
    const [selected, setSelected] = useState<string>();
    const previous = useRef<Request[]>([]);
    const modal = useRef<HTMLDialogElement>(null);
    useEffect(() => {
        if (!data) return;
        // Another window (or settings) may resolve a request and wake the conversation.
        if (previous.current.some(item => !data.some(next => next.id === item.id))) changed();
        previous.current = data;
    }, [data, changed]);
    useLayoutEffect(() => {
        if (selected) modal.current?.showModal();
    }, [selected]);
    if (!selected && !data?.length && !error) return null;
    return <section className="work-items cx" aria-label="应用请求">
        {error && <p role="alert">暂时无法读取应用请求。 <button onClick={refresh}>重试</button></p>}
        {data?.map(item => <RequestCard key={item.id} item={item} review={() => setSelected(item.id)}/>)}
        {selected && <dialog className="settings-dialog cx-dialog" aria-label="核对应用请求" ref={modal}
            onClose={() => {setSelected(undefined); refresh();}}>
            <div className="settings-page">
                <div className="settings-content">
                    <Connectors initialRequest={selected} finish={() => modal.current?.close()}/>
                </div>
            </div>
            <button type="button" className="settings-close" aria-label="关闭" onClick={() => modal.current?.close()}>
                <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"/></svg>
            </button>
        </dialog>}
    </section>;
}

function RequestCard({item, review}: {item: Request; review: () => void}) {
    return <article className="settings-card settings-row">
        <div className="settings-label">
            <strong>{item.confirmation ? '服务请求确认' : requestTitle[item.kind]} · {item.name}</strong>
            <small>{item.reason}</small>
        </div>
        <button className="cx-button" onClick={review}>查看请求</button>
    </article>;
}

function Review({request, data, act, open}: {
    request: Request; data: Snapshot; act: (action: string, connection?: Connection, followPages?: boolean, gmailHistory?: boolean) => void; open: (view: View) => void;
}) {
    const [gmailHistory, setGmailHistory] = useState(false);
    const [followPages, setFollowPages] = useState(false);
    const prompt = request.confirmation;
    const promptTitle = useRef<HTMLHeadingElement>(null);
    useLayoutEffect(() => { promptTitle.current?.focus(); }, [prompt?.id]);
    const connect = request.kind === 'CONNECT';
    const account = data.connections.find(item => item.id === request.connectionId);
    const matches = data.connections.filter(item => request.compatibleIds?.includes(item.id) && item.status !== 'INVALID');
    return <>
        <div className="settings-card">
            <div className="settings-row">
                <ServiceMark name={request.name} endpoint={account?.endpoint ?? request.endpoint}/>
                <div className="settings-label">
                    <strong>{request.name}</strong>
                    <small>{request.reason}</small>
                    <small>{dateTime(request.createdAt)}</small>
                </div>
            </div>
            {connect && request.endpoint && <div className="settings-row">
                <span className="settings-label"><strong>目标地址</strong></span>
                <bdi className="cx-address">{request.endpoint}</bdi>
            </div>}
            {connect && matches.map(entry => <div className="settings-row" key={entry.id}>
                <div className="settings-label">
                    <strong>{entry.account}</strong><small>{status[entry.status]}</small>
                </div>
                {entry.status === 'READY'
                    ? <button className="settings-button ink" onClick={() => act('use', entry)}>使用此连接继续</button>
                    : <button className="settings-button" onClick={() =>
                        open({page: 'detail', id: entry.id, requestId: request.id})}>核对此连接</button>}
            </div>)}
            {!connect && account && <>
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>{account.name} · {account.account} · {status[account.status]}</strong>
                        <small><bdi className="cx-address">{account.endpoint}</bdi></small>
                    </div>
                </div>
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>工具 · <bdi>{request.tool}</bdi></strong>
                        {request.kind === 'WATCH' && request.intervalSeconds && <small>检查频率 · {frequency(request.intervalSeconds)}</small>}
                        <pre>{JSON.stringify(request.arguments ?? {}, null, 2)}</pre>
                        {request.kind === 'WATCH' && request.pageField && <label className="cx-check">
                            <input type="checkbox" checked={followPages} onChange={e => { setFollowPages(e.target.checked); setGmailHistory(false); }}/>
                            <span>允许自动翻页，每次最多读取 8 页。只更换服务返回的分页标记（{request.pageField}），保持其他查询条件不变。</span>
                        </label>}
                        {followPages && request.gmailHistoryAvailable && <label className="cx-check">
                            <input type="checkbox" checked={gmailHistory} onChange={e => setGmailHistory(e.target.checked)}/>
                            <span>同时通过 Gmail API 核对整个邮箱的变更序号，用于发现离线期间的活动。邮件内容仍按上面的查询条件读取。</span>
                        </label>}
                    </div>
                </div>
            </>}
        </div>
        {connect ? <>
            {request.spec && <details className="settings-disclosure">
                <summary>查看助手提出的 OpenAPI 描述</summary><pre>{request.spec}</pre>
            </details>}
            <div className="settings-actions">
                <button className="settings-button quiet-btn" onClick={() => act('cancel')}>取消请求</button>
                <button className="settings-button" onClick={() => act('draft')}>先看草稿</button>
                <button className={'settings-button' + (matches.length ? '' : ' ink')} onClick={() =>
                    open({page: 'add', requestId: request.id})}>{matches.length ? '连接另一账号' : '检查并连接'}</button>
            </div>
        </> : prompt ? <section key={prompt.id} className="cx-confirmation" aria-labelledby="cx-confirmation-title">
            <h3 id="cx-confirmation-title" ref={promptTitle} tabIndex={-1}>服务请求额外确认</h3>
            <p>请核对上方账号、地址和参数。下方内容由外部服务提供。</p>
            <pre dir="auto">{prompt.message}</pre>
            <strong dir="auto">{prompt.question}</strong>
            <div className="settings-actions">
                <button type="button" className="settings-button" onClick={() => act('cancel')}>不允许</button>
                <button type="button" className="settings-button ink" disabled={account?.status !== 'READY'}
                    onClick={() => act('approve')}>仅允许本次</button>
            </div>
        </section> : <>
            {!account ? <p role="alert">该账号已断开，不能继续操作。</p> :
                <p>{request.kind === 'WATCH' ? '确认后，助手会按上面的参数定期查询。可在应用连接中停止关注。' :
                    '确认后将向此账号的服务提交上述参数一次。如果超时，请先核对实际结果，避免重复提交。'}</p>}
            <div className="settings-actions">
                <button className="settings-button quiet-btn" onClick={() => act('cancel')}>取消请求</button>
                <button disabled={account?.status !== 'READY'} className="settings-button ink"
                    onClick={() => act('approve', undefined, followPages, gmailHistory)}>{request.kind === 'WATCH' ? '确认持续关注' : '确认本次操作'}</button>
            </div>
        </>}
    </>;
}

function Activity({data, connectionId, stop, acknowledge}: {
    data: Feed; connectionId?: string; stop?: (id: string) => void; acknowledge?: (id: string) => void;
}) {
    const watches = data.watches.filter(item => !connectionId || item.connectionId === connectionId);
    const history = data.history.filter(item => !connectionId || item.connectionId === connectionId);
    const [confirm, setConfirm] = useState<string>();
    const identity = (id: string | null) => {
        if (!id) return '连接请求';
        const entry = data.connections.find(item => item.id === id);
        return entry ? entry.name + ' · ' + entry.account : '原连接 · ' + id;
    };
    return <>
        {!!watches.length && <section>
            {stop && <h3>正在关注</h3>}
            <div className="settings-card">{watches.map(item => <div key={item.id} className="settings-row">
                <div className="settings-label">
                    <strong>{identity(item.connectionId)} · {item.tool}</strong>
                    <small>{logStatus[item.status] ?? item.status} · {frequency(item.intervalSeconds)} {item.detail}</small>
                    {item.checkedAt && <small>最近取回 {dateTime(item.checkedAt)} · {item.followPages ? '允许自动翻页' : '仅按原参数查询'}</small>}
                    {item.gapStart && item.gapEnd && <small>检查中断 {dateTime(item.gapStart)} 至 {dateTime(item.gapEnd)}。快照无法确认期间的全部变化。</small>}
                </div>
                {stop && (confirm === item.id ? <div className="cx-row">
                    <button className="settings-button danger" onClick={() => stop(item.id)}>确认停止</button>
                    <button className="settings-button" onClick={() => setConfirm(undefined)}>取消</button>
                </div> : <button className="settings-button" onClick={() => setConfirm(item.id)}>停止关注</button>)}
            </div>)}</div>
        </section>}
        {!!history.length && <details className="settings-disclosure">
            <summary>最近操作 · {history.length}</summary>
            {history.map(item => <div key={item.id} className="cx-log">
                <strong>{identity(item.connectionId)} · {item.tool}</strong>
                <p>{dateTime(item.createdAt)} · {logStatus[item.status] ?? item.status}</p>
                {item.detail && <pre>{item.detail}</pre>}
                {acknowledge && item.status === 'UNKNOWN' && <>
                    <p>记录号 · {item.id}</p>
                    {confirm === item.id ? <>
                        <p>确认后只解除相同参数的新请求限制，不证明原操作成功，也不会重发。请先核对外部服务中的实际结果。</p>
                        <div className="cx-row">
                            <button className="settings-button" onClick={() => setConfirm(undefined)}>取消</button>
                            <button className="settings-button ink" onClick={() => acknowledge(item.id)}>确认已核对</button>
                        </div>
                    </> : <button className="settings-button" onClick={() => setConfirm(item.id)}>我已核对外部记录</button>}
                </>}
            </div>)}
        </details>}
    </>;
}

type Application = {id: string; name: string; bundle?: Bundle; accounts: Map<string,Connection[]>};

function groupApps(data: Snapshot, rows: Connection[]) {
    const apps = new Map<string,Application>();
    for (const row of rows) {
        const bundle = data.bundles?.find(b => b.services.some(s => s.id === row.serviceId));
        const id = row.appScope ?? bundle?.id ?? row.id;
        const app = apps.get(id) ?? {id, name: bundle?.name ?? row.name, bundle, accounts: new Map<string,Connection[]>()};
        const account = row.credentialId ?? row.id;
        const services = app.accounts.get(account) ?? [];
        services.push(row);
        app.accounts.set(account, services);
        apps.set(id, app);
    }
    return Array.from(apps.values());
}

const modes: Record<string,string> = {LOW:'允许低风险操作', READ:'仅自动读取', ASK:'每次询问'};
function Approval({label, value, inherited, change}: {
    label: string; value?: string; inherited?: string; change: (mode: string) => void;
}) {
    return <label className="settings-row">
        <span className="settings-label"><strong>{label}</strong></span>
        <select aria-label={label} value={value ?? (inherited ? '' : 'LOW')} onChange={e => change(e.target.value)}>
            {inherited && <option value="">沿用上级 · {modes[inherited]}</option>}
            {Object.entries(modes).map(([key,title]) => <option key={key} value={key}>{title}</option>)}
        </select>
    </label>;
}

// FreeHand's model-conn disclosure, using a native button for keyboard and pointer input.
function AccountRow({app, active, toggle, ref, children}: {
    app: Application; active: boolean; toggle: () => void; ref?: Ref<HTMLButtonElement>; children?: ReactNode;
}) {
    const rows = Array.from(app.accounts.values()).flat();
    const item = rows[0];
    const label = app.accounts.size > 1 ? app.accounts.size + ' 个账号' : item.account;
    const same = rows.every(a => a.status === item.status);
    const warning = rows.some(a => a.status !== 'READY' && a.status !== 'PAUSED');
    const summary = same ? status[item.status] : warning ? '部分需要检查' : '部分已暂停';
    const state = warning ? 'warn' : same && item.status === 'READY' ? 'ok' : '';
    return <>
        <button type="button" ref={ref} className={'settings-row svc model-conn' + (active ? ' open' : '')}
            aria-label={'管理 ' + app.name + ' ' + label} aria-expanded={active}
            aria-description={summary} onClick={toggle}>
            <ServiceMark name={app.name} endpoint={item.endpoint}/>
            <span className="what">
                <b>{app.name}</b>
                <span className="svc-line">
                    <span className="svc-detail" title={label}>{label}</span>
                    <span className={'state ' + state}>{summary}</span>
                </span>
            </span>
            <Icon name="down"/>
        </button>
        {active && <div className="conn-sub cx-stack">{children}</div>}
    </>;
}

type SourceOffer = {
    version: string; rightsRef?: string; family: string; protocol: string; market: string; dataset: string;
    region: string; connectionId?: string; expiresAt: string; fields: string[]; uses: string[];
    basis: string; attribution: string; unitCostMicros?: number; daily: number; delaySeconds: number;
    cacheSeconds: number; available: boolean;
};

const scopeLabels: Record<string,string> = {
    READ:'读取', DISPLAY:'展示', CALCULATE:'计算', RETAIN:'留存', RETAIN_RAW:'原文留存', RETAIN_DERIVED:'派生留存',
    RETAIN_IDENTIFIER:'保留标识', RETAIN_DIGEST:'保留摘要', REPLAY:'回放', OBSERVE:'观察', MODEL:'模型输入',
    EXPORT:'导出', SHARE:'分享', SEND_IDENTIFIER:'发送查询标识',
};
const datasets: Record<string,string> = {
    identity:'证券关系', filing:'披露原件', quote:'报价', daily:'日线', cash:'现金流量表',
    income:'利润表', balance:'资产负债表', fx:'汇率',
};

function QuoteCredentials() {
    return <>{['key','secret','token'].map((name,i) => <label className="settings-row" key={name}>
        {['App Key','App Secret','Access Token'][i]}
        <input name={name} type="password" autoComplete="new-password" maxLength={4096} required/>
    </label>)}</>;
}

function quoteCredentials(form: FormData) {
    return {key:form.get('key'), secret:form.get('secret'), token:form.get('token')};
}

function QuoteAccount({row, change}: {row: Connection; change: (action: string, fields?: object) => void}) {
    const [disconnect, setDisconnect] = useState(false);
    return <>
        <strong>Longbridge · 只读报价</strong>
        <small>仅允许行情请求。暂停或换密钥会使原数据授权失效，恢复后需要重新核准用途。</small>
        <small>连接编号 {row.id} · 版本 {row.version}</small>
        <div className="cx-row">
            {row.status === 'READY' && <button type="button" className="settings-button"
                onClick={() => change('pause')}>暂停报价</button>}
            {(row.status === 'PAUSED' || row.status === 'REVIEW') && row.tools.length > 0 &&
                <button type="button" className="settings-button"
                    onClick={() => change('activate', {allowed:['quote'], automatic:['quote']})}>允许读取报价</button>}
            {disconnect ? <>
                <button type="button" className="settings-button danger" onClick={() => change('disconnect')}>确认断开</button>
                <button type="button" className="settings-button" onClick={() => setDisconnect(false)}>取消</button>
            </> : <button type="button" className="settings-button" onClick={() => setDisconnect(true)}>断开连接</button>}
        </div>
        {row.status === 'PAUSED' ? <small>请先恢复报价权限再更换凭据。</small> : <details className="settings-disclosure">
            <summary>更换专用行情凭据</summary>
            <form className="cx-stack" autoComplete="off" onSubmit={event => {
                event.preventDefault();
                const credentials = quoteCredentials(new FormData(event.currentTarget));
                event.currentTarget.reset();
                change('authorize', {token: JSON.stringify(credentials), enableAll:true});
            }}>
                <QuoteCredentials/>
                <button type="submit" className="settings-button">更新凭据并使旧授权失效</button>
            </form>
        </details>}
    </>;
}

function FinancialSources({connections, submit}: {
    connections: Connection[]; submit: (route: string, fields: object, done: () => void) => Promise<void>;
}) {
    const [open,setOpen] = useState(false);
    const [notice,setNotice] = useState('');
    const {data,error,refresh} = usePolling<SourceOffer[]>(path + '/financial-sources', open, 30000);
    return <details className="settings-card settings-disclosure" onToggle={e => {
        if (e.target === e.currentTarget) setOpen(e.currentTarget.open);
    }}>
        <summary>金融数据与用途授权</summary>
        {open && <div className="cx-stack">
            <small>本人在对话中查询公开 A 股时，同花顺可按已授权的工具和操作确认设置，将股票简称或代码用于查询，并将所选公开字段交给当前模型分析。下列专项授权单独管理，授权不会开启自动关注。</small>
            {notice && <p role="status">{notice}</p>}
            {error && <p role="alert">{error} <button type="button" className="settings-button" onClick={refresh}>重试</button></p>}
            {!data && !error && <p role="status">正在核对数据来源…</p>}
            {data?.length === 0 && <small>暂无专项授权。仍可在对话中导入本地表格。</small>}
            {data?.map(o => <details key={o.version} className="settings-disclosure">
                <summary>{o.attribution} · {o.market} · {datasets[o.dataset] ?? o.dataset}
                    {o.rightsRef ? ' · 已授权' : o.available ? ' · 待确认' : ' · 已失效'}</summary>
                <div className="cx-stack">
                    <small>{o.family} · {o.protocol} · {o.region}
                        {o.connectionId && ' · ' + (connections.find(c => c.id === o.connectionId)?.account ?? '连接不可用')}</small>
                    <small>{o.basis} · 有效至 {formatDateTime(o.expiresAt)}</small>
                    <span>{o.fields.join('、')}</span>
                    <ul>{o.uses.map(use => {
                        const [action,target] = use.split(' · ');
                        return <li key={use}>{scopeLabels[action] ?? action} · {target === 'OWNER_WEB' ? '本人网页' : target}</li>;
                    })}</ul>
                    <small>缓存上限 {o.cacheSeconds} 秒。{o.protocol !== 'LOCAL' && <>
                        每日额度 {o.daily || '未核实'} 次。{o.delaySeconds >= 0 ? '延迟 ' + o.delaySeconds + ' 秒。' : '延迟未知。'}
                        {o.unitCostMicros === 0 ? '仅限免费请求。' : '未核实免费额度，查询停用。'}
                    </>}</small>
                    <button type="button" className={'settings-button ' + (o.rightsRef ? 'danger' : 'ink')}
                        disabled={!o.available && !o.rightsRef} onClick={() => {
                            setNotice('');
                            void submit('/financial-sources/' + (o.rightsRef ? 'revoke' : 'approve'),
                                {version:o.version, rightsRef:o.rightsRef}, () => {
                                    refresh(); setNotice(o.rightsRef ? '已撤回授权。' : '已按所列范围授权。');
                                });
                        }}>{o.rightsRef ? '撤回授权' : '允许所列用途'}</button>
                </div>
            </details>)}
            <details className="settings-disclosure">
                <summary>连接 Longbridge 只读报价</summary>
                <form autoComplete="off" className="cx-stack" onSubmit={event => {
                    event.preventDefault();
                    const form = new FormData(event.currentTarget);
                    event.currentTarget.reset();
                    setNotice('');
                    void submit('/financial-sources/quote-key', {account:form.get('account'), credentials:quoteCredentials(form)}, () => { refresh(); setNotice('已保存报价凭据。数据授权和可用性仍需核对。'); });
                }}>
                    <small>只使用专用行情凭据。若凭据也能交易或查仓，请勿连接。保存时不会请求报价。</small>
                    <label className="settings-row">账号备注<input name="account" maxLength={160} required/></label>
                    <QuoteCredentials/>
                    <button className="settings-button" type="submit">保存专用凭据</button>
                </form>
            </details>
        </div>}
    </details>;
}

export function Connectors({children, initialRequest, finish}: {
    children?: ReactNode; initialRequest?: string; finish?: () => void;
}) {
    const [view, setView] = useState<View>(initialRequest ? {page: 'review', requestId: initialRequest} : {page: 'list'});
    const [busy, setBusy] = useState(false);
    const [problem, setProblem] = useState('');
    const [notice, setNotice] = useState('');
    const title = useRef<HTMLHeadingElement>(null);
    const expanded = useRef<HTMLButtonElement>(null);
    const alert = useRef<HTMLParagraphElement>(null);
    const inFlight = useRef(false);
    const {data, error, refresh, setData} = usePolling<Snapshot>(path, !busy, view.page === 'detail' ? 4000 : 15000);
    const requestId = 'requestId' in view ? view.requestId : undefined;
    const request = data?.requests.find(value => value.id === requestId);
    const detail = view.page === 'detail' ? data?.connections.find(value => value.id === view.id) : undefined;
    const home = view.page === 'list';
    const listing = home || (view.page === 'detail' && !requestId);
    const accounts = listing ? data?.connections ?? [] : detail ? [detail] : [];
    const policies = data?.approval?.modes ?? {};
    const adding = view.page === 'catalog' || view.page === 'add';
    const heading = listing ? '你的连接' : view.page === 'catalog' ? '添加应用' :
        view.page === 'add' ? '连接 ' + (view.app?.name || view.repeat?.name || request?.name || '自定义服务') :
        view.page === 'review' ? (request?.kind === 'CONNECT' ? '连接 ' + request.name : request ? requestTitle[request.kind] : '应用请求') : '核对连接';

    useEffect(() => {
        window.addEventListener('focus', refresh);
        return () => window.removeEventListener('focus', refresh);
    }, [refresh]);
    useLayoutEffect(() => {
        if (expanded.current) expanded.current.focus();
        else if (!home || notice) title.current?.focus();
    }, [view, home, notice]);
    useLayoutEffect(() => {
        if (problem) alert.current?.focus();
    }, [problem]);

    const appId = (view.page === 'add' && view.app?.id) || request?.appId;
    const bundle = data?.bundles?.find(b => b.services.some(s => s.id === appId));
    const inline = view.page === 'review' && request?.kind === 'CONNECT' && request.appId
        && !request.compatibleIds?.length && (bundle || data?.presetAuth?.[request.endpoint ?? '']);

    useEffect(() => {
        if (view.page === 'detail' && view.requestId && data && !request && !busy) {
            if (finish) finish(); else setView({page:'list'});
        }
    }, [view, request, data, busy, finish]);

    function open(next: View, success = '') {
        setView(next); setProblem(''); setNotice(success);
    }
    function exit(message = '') {
        if (finish) finish(); else open({page: 'list'}, message);
    }
    function back() {
        if (requestId && view.page !== 'review' && request) open({page: 'review', requestId});
        else if (view.page === 'add' && !requestId) open({page: 'catalog'});
        else exit();
    }

    async function submit<T = Change>(route: string, fields: object, done: (result: T) => void) {
        if (inFlight.current) return;
        inFlight.current = true;
        setBusy(true); setProblem(''); setNotice('');
        try {
            const result = await api<T>(path + route, {method: 'POST', headers: {'Content-Type':'application/json'},
                body: JSON.stringify(fields)}, route === '/connect-services' || route.endsWith('/authorize') ? 210000 : 60000);
            done(result);
        } catch (failure) {
            setProblem(failure instanceof DOMException && failure.name === 'TimeoutError'
                ? '操作超时，正在重新核对。请先检查最近操作和外部结果。' : errorMessage(failure));
        } finally {
            inFlight.current = false;
            setBusy(false); refresh();
        }
    }
    function approval(scope: string, mode: string, item?: Connection) {
        void submit('/approval', {scope, mode:mode || null, revision:data?.approval?.revision,
            connectionId:item?.id, version:item?.version}, () => setNotice('已保存确认设置。'));
    }
    function show(result: Change) {
        const {connection, authorizationUrl} = result;
        setData(previous => previous && {...previous, connections: [
            connection, ...previous.connections.filter(item => item.id !== connection.id),
        ]});
        open({page: 'detail', id: connection.id, service:true, requestId, authorizationUrl});
    }
    async function startLogin(route: string, fields: object) {
        if (inFlight.current) return;
        // Reserve the tab during the click, before the OAuth request loses user activation.
        const tab = window.open('about:blank', '_blank');
        let redirected = false;
        try {
            if (tab) {
                tab.opener = null;
                tab.document.title = '正在打开授权页';
                tab.document.body.textContent = '正在连接登录服务…';
            }
            await submit(route, fields, result => {
                show(result);
                const url = result.authorizationUrl;
                if (tab && !tab.closed && url && /^https:\/\//i.test(url)) {
                    const link = tab.document.createElement("a");
                    link.href = url;
                    link.rel = "noreferrer";
                    link.click();
                    redirected = true;
                }
            });
        } finally {
            if (tab && !redirected) tab.close();
        }
    }
    function update(action: string, fields?: object) {
        if (!detail) return;
        const route = '/' + detail.id + '/' + action;
        const body = {version: detail.version, requestId, ...fields};
        if (action === 'authorize' && detail.auth === 'OAUTH') return void startLogin(route, body);
        void submit(route, body, result => {
            if (action === 'disconnectAll') exit('已断开共用此 Key 的全部服务。厂商侧 Key 仍由你管理。');
            else if (action === 'disconnect') exit('已断开连接。');
            else if (action === 'activate') exit(requestId ? '已提交授权，原任务将重新核对条件。' : '已保存工具权限。');
            else show(result);
        });
    }
    function act(action: string, connection?: Connection, followPages?: boolean, gmailHistory?: boolean) {
        if (!request) return;
        const fields = connection ? {connectionId: connection.id, version: connection.version} :
            {confirmationId: request.confirmation?.id, followPages: followPages || undefined, gmailHistory: gmailHistory || undefined};
        void submit<{confirmation?: Confirmation}>('/requests/' + request.id + '/' + action, fields, result => {
            if (result.confirmation) {
                setData(previous => previous && {...previous, requests: previous.requests.map(item =>
                    item.id === request.id ? {...item, confirmation: result.confirmation} : item)});
                return;
            }
            setData(previous => previous && {...previous, requests: previous.requests.filter(item => item.id !== request.id)});
            exit('已处理应用请求。');
        });
    }
    function acknowledge(id: string) {
        void submit('/requests/' + id + '/acknowledge', {}, () => {
            setNotice('已记录核对。原操作不会重发。');
        });
    }
    function stop(id: string) {
        void submit('/watches/' + id + '/stop', {}, () => {
            setData(previous => previous && {...previous, watches: previous.watches.filter(item => item.id !== id)});
            setNotice('已停止关注。');
        });
    }

    return <>
        <div className="cx">
            {view.page === 'add' && <button className="settings-button quiet-btn back-link" type="button"
                onClick={back} disabled={busy}><Icon name="chevron"/>{requestId ? '返回' : '选择其他服务'}</button>}
            <div className="section-head">
                <h3 ref={title} tabIndex={-1}>{heading}</h3>
                <div className="section-tools">
                    {listing && <button className="settings-button quiet-btn" disabled={busy} onClick={() => open({page: 'catalog'})}>
                        <Icon name="plus"/>添加应用
                    </button>}
                    {adding && !requestId &&
                        <button className="settings-button quiet-btn" disabled={busy} onClick={() => exit()}>取消</button>}
                    {!listing && !adding &&
                        <button className="settings-button quiet-btn" disabled={busy} onClick={back}>
                            {finish && view.page === 'review' ? '稍后处理' : '返回'}
                        </button>}
                </div>
            </div>
            {notice && <p role="status">{notice}</p>}
            {problem && <p ref={alert} role="alert" tabIndex={-1}>{problem}</p>}
            {error && <p role="alert">{error} <button className="settings-button" onClick={refresh}>刷新</button></p>}
            {!data && !error && <p role="status">正在读取连接…</p>}
            {busy && <p role="status" className="cx-busy">正在处理，请稍候…</p>}
            {data && <Suspense fallback={<p role="status">正在打开连接设置…</p>}><fieldset
                className="cx-stack" aria-busy={busy} disabled={busy || !!error}>
                {listing && data.requests.map(item => <RequestCard key={item.id} item={item}
                    review={() => open({page: 'review', requestId: item.id})}/>)}
                {view.page === 'catalog' && <Directory bundles={data.bundles} add={app => open({page: 'add', app})}/>}
                {requestId && !request ? <p role="status">该请求已失效或已处理。请查看原对话中的最新进展。</p> : <>
                    {(view.page === 'add' || inline) && bundle && <ServiceSetup bundle={bundle} request={request} accounts={data.connections} credential={view.page === 'add' ? view.credential : undefined}
                        connect={body => void submit<Connection[]>('/connect-services', body, rows => {
                            const target = rows.find(a => a.serviceId === request?.appId);
                            if (target) show({connection: target});
                            else exit('已启用 ' + rows.filter(a => a.status === 'READY').length + ' / ' + rows.length + ' 个服务。请核对各项状态。');
                        })}/>}
                    {(view.page === 'add' || inline) && !bundle && <Setup repeat={view.page === 'add' ? view.repeat : undefined} accounts={data.connections} presetAuth={data.presetAuth} missingClients={data.missingOAuthClients} connect={body => (body.auth === 'OAUTH' || body.auth === 'AUTO')
                        ? void startLogin('/connect', body) : void submit('/connect', body, show)} app={view.page === 'add' ? view.app : undefined} request={request}/>}
                    {inline && <div className="settings-actions">
                        <button className="settings-button quiet-btn" onClick={() => act('cancel')}>取消请求</button>
                        <button className="settings-button" onClick={() => act('draft')}>先看草稿</button>
                    </div>}
                    {view.page === 'review' && request && !inline && <Review key={request.id} request={request} data={data} act={act} open={open}/>}
                    {view.page === 'detail' && !detail && <p role="status">此连接已断开或不可用。</p>}
                    {home && <FinancialSources connections={data.connections} submit={submit}/>}
                    {home && data.delivery && <details className="settings-card settings-disclosure">
                        <summary>默认收件邮箱{data.delivery.email && ' · 已设置'}</summary>
                        <form key={data.delivery.revision} className="cx-stack" onSubmit={event => {
                            event.preventDefault();
                            const email = String(new FormData(event.currentTarget).get('email') ?? '').trim();
                            void submit('/delivery-preference', {email, revision: data.delivery?.revision}, () =>
                                setNotice(email ? '已保存收件偏好。' : '已清除收件偏好。'));
                        }}>
                            <label className="settings-row">收件邮箱
                                <input type="email" name="email" maxLength={254} defaultValue={data.delivery.email}/>
                            </label>
                            <small>私人助手按需读取。此地址未验证归属，发信仍需核对。留空保存可清除。</small>
                            <button type="submit" className="settings-button">保存收件偏好</button>
                        </form>
                    </details>}
                    {home && !data.connections.length && <p className="settings-card settings-empty">
                        还没有连接。选择「添加应用」，从目录选择服务或接入自定义服务。
                    </p>}
                    {!!accounts.length && <div className="settings-card cx-connections">
                        {groupApps(data,accounts).map(app => {
                            const account = detail?.credentialId ?? detail?.id;
                            const services = account && app.accounts.get(account);
                            const active = !!services && !!detail && view.page === 'detail';
                            const first = Array.from(app.accounts.values())[0][0];
                            const group = app.bundle;
                            const mode = policies['account/'+account] ?? policies[app.id] ?? policies.default ?? 'LOW';
                            return <AccountRow key={app.id} app={app} active={active} ref={active ? expanded : null}
                                toggle={() => active ? back() : open({page:'detail', id:first.id})}>
                                {active && <>
                                    {app.accounts.size > 1 && <label className="settings-row">
                                        <span className="settings-label">选择账号</span>
                                        <select aria-label="选择账号" value={account} onChange={e => open({page:'detail',id:app.accounts.get(e.target.value)![0].id})}>
                                            {Array.from(app.accounts, ([key, rows]) => <option key={key} value={key}>
                                                {rows[0].account} · {key.slice(0,6)}</option>)}
                                        </select>
                                    </label>}
                                    {!group && !request && detail.kind === 'MCP' && <div className="cx-row">
                                        <button type="button" className="settings-button" onClick={() => open({page:'add',
                                            repeat:{name:detail.name,endpoint:detail.endpoint}})}>添加账号</button>
                                    </div>}
                                    {group && !request && <>
                                        <div className="cx-row">
                                            <strong>已启用 {services.filter(a => a.status === 'READY').length} / {services.length} 项服务</strong>
                                            <button type="button" className="settings-button" onClick={() => open({page:'add',
                                                credential:services.length < group.services.length ? account : '',
                                                app:{...group.services[0], name:group.name, provider:'预置目录'}})}>
                                                {services.length < group.services.length ? '添加服务' : '添加账号'}
                                            </button>
                                        </div>
                                        <div className="cx-services">
                                            {group.services.map(service => {
                                                const row = services.find(a => a.serviceId === service.id);
                                                if (!row) return null;
                                                const selected = view.service && row.id === detail.id;
                                                return <button key={row.id} type="button" className="settings-row" aria-pressed={!!selected}
                                                    onClick={() => open({page:'detail', id:row.id, service:!selected})}>
                                                    <span>{service.name}</span><small>{status[row.status]}</small>
                                                </button>;
                                            })}
                                        </div>
                                        <Manage key={'shared'+detail.id+detail.version} connection={detail} change={update} forRequest={false} sharedOnly/>
                                    </>}
                                    {(!group || request || view.service) && <div className="cx-stack">
                                        {group && <strong>{detail.name}</strong>}
                                        {detail.serviceId === 'longbridge.quotes'
                                            ? <QuoteAccount key={detail.id + detail.version} row={detail} change={update}/>
                                            : <Manage key={detail.id + detail.version} missingClient={data.missingOAuthClients?.includes(detail.endpoint)}
                                                connection={detail} change={update} forRequest={!!request} alwaysAsk={mode === 'ASK'} authorizationUrl={view.authorizationUrl}/>}
                                        {detail.serviceId?.startsWith('hithink-') && <small>金融数据使用范围须另行确认。连接编号 {detail.id} · 版本 {detail.version}</small>}
                                        <Activity data={data} connectionId={detail.id} stop={stop} acknowledge={acknowledge}/>
                                    </div>}
                                    {!request && data.approval && <details className="settings-disclosure">
                                        <summary>操作确认 · {modes[mode]}</summary>
                                        <Approval label="此应用" value={policies[app.id]} inherited={policies.default ?? 'LOW'}
                                            change={mode => approval('app',mode,detail)}/>
                                        <Approval label="此账号" value={policies['account/'+account]} inherited={policies[app.id] ?? policies.default ?? 'LOW'}
                                            change={mode => approval('account',mode,detail)}/>
                                    </details>}
                                </>}
                            </AccountRow>;
                        })}
                    </div>}
                    {listing && data.approval && <details className="settings-disclosure">
                        <summary>默认操作确认 · {modes[policies.default ?? 'LOW']}</summary>
                        <Approval label="所有应用的默认设置" value={policies.default} change={mode => approval('default',mode)}/>
                        <p className="settings-note">仅适用于已授权的操作。仅自动读取限已允许自动读取的工具。高风险或风险不明时仍需确认。已单独批准的持续关注可在活动中停止。</p>
                    </details>}
                    {listing && !detail && <Activity data={data} stop={stop} acknowledge={acknowledge}/>}
                </>}
            </fieldset></Suspense>}
        </div>
        {listing && children}
    </>;
}
