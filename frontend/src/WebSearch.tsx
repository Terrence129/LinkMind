import {createContext, lazy, memo, Suspense, useContext, useEffect, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import type {ReactNode} from 'react';
import type {ToolProgress, WebSearchMode, WebSource} from './api';
import {Icon, useAnchoredPopup} from './WorkspaceControls';
import './web-search.css';

const options = [
    ['AUTO', '自动联网', '需要时由助手搜索或阅读网页'],
    ['SEARCH', '联网搜索', '本条消息主动查找公开资料'],
    ['OFF', '关闭联网', '此对话停用网页搜索和阅读'],
] as const;

export function useWebSearch(owner: string, conversation: string) {
    const key = `linkmind.webSearch.${owner}.${conversation}`;
    function saved(): WebSearchMode {
        try { return localStorage.getItem(key) === 'OFF' ? 'OFF' : 'AUTO'; }
        catch { return 'AUTO'; }
    }
    const [mode, setMode] = useState<WebSearchMode>(saved);
    useEffect(() => {
        function sync(event: StorageEvent) { if (event.key === key) setMode(saved()); }
        window.addEventListener('storage', sync);
        return () => window.removeEventListener('storage', sync);
    }, [key]);
    function select(next: WebSearchMode) {
        setMode(next);
        if (next === 'SEARCH') return;
        try { localStorage.setItem(key, next); } catch { /* Keep the in-memory preference. */ }
    }
    return {mode, select, sent: () => setMode(current => current === 'SEARCH' ? saved() : current)};
}

export function WebSearchControl({mode, available, disabled, select}: {
    mode: WebSearchMode; available: boolean; disabled: boolean; select: (mode: WebSearchMode) => void;
}) {
    const menu = useAnchoredPopup({preferAbove: true, alignment: 'center'});
    const label = available ? options.find(row => row[0] === mode)![1] : '联网不可用';
    useEffect(() => { if (disabled && menu.open) menu.close(); }, [disabled, menu.open]);
    return <>
        <button type="button" className="web-choice" data-mode={available ? mode : 'OFF'} ref={menu.anchor}
            aria-label={`联网设置 · ${label}`} aria-controls={menu.id} aria-expanded={menu.open} aria-haspopup="dialog"
            disabled={disabled} title={label} onClick={() => menu.open ? menu.close() :
                menu.show(menu.popup.current?.querySelector<HTMLButtonElement>('[aria-pressed=true]') ?? menu.popup.current)}>
            <Icon name="globe"/>{label}<Icon name="down"/>
        </button>
        <div ref={menu.popup} id={menu.id} role="dialog" aria-label="联网设置" tabIndex={-1}
            popover="auto" onToggle={menu.sync} className="anchored-popup action-menu web-menu">
            {available && options.map(([id, title, hint]) =>
                <button key={id} type="button" disabled={disabled} aria-pressed={mode === id}
                    onClick={() => {select(id); menu.close(true);}}>
                    <span>{title}<small>{hint}</small></span>{mode === id && <Icon name="check"/>}
                </button>)}
            <p>{available ? '搜索词或公开网址会发送至 DeepSeek。设置对新发送的消息生效。'
                : '请使用支持工具调用的模型，并在后端配置 DEEPSEEK_API_KEY。'}</p>
        </div>
    </>;
}

export function isWebTool(tool: ToolProgress) {
    return tool.tool === 'web_search' || tool.tool === 'web_fetch';
}

type Source = WebSource & {read: boolean; host: string; turn: string; site: string};

function sourcesOf(tools: ToolProgress[]) {
    const sources = new Map<string, Source>();
    for (const tool of tools) {
        if (!isWebTool(tool) || tool.state !== 'SUCCEEDED') continue;
        for (const entry of tool.receipt?.sources ?? []) {
            try {
                const url = new URL(entry.url);
                if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password) continue;
                const previous = sources.get(url.href);
                const read = tool.tool === 'web_fetch';
                if (!previous || read) sources.set(url.href, {...entry, read, turn: tool.turnId, host: url.hostname,
                    site: entry.site || previous?.site || url.hostname.replace(/^www\./, ''),
                    title: entry.title || previous?.title || url.hostname, date: entry.date ?? previous?.date});
            } catch { /* A malformed URL cannot become a source. */ }
        }
    }
    return sources;
}

// A local monogram avoids contacting every cited site when the conversation opens.
function SiteMark({source}: {source: Source}) {
    const name = source.host.replace(/^www\./, '').split('.').at(-2) || source.host;
    return <span className="web-mark" aria-hidden="true" data-tone={name.charCodeAt(0) % 5}>
        {name.slice(0, 1).toUpperCase()}</span>;
}

function SourceLink({source}: {source: Source}) {
    const excerpt = source.snippet.replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
        .replace(/(^|\s)#{1,6}\s+|\*\*|`/g, ' ').replace(/\s+/g, ' ').trim();
    return <a className="web-source" href={source.url} target="_blank" rel="noopener noreferrer">
        <span className="web-origin"><SiteMark source={source}/><span>{source.host}</span>
            {source.date && <time>{source.date.slice(0, 10)}</time>}<Icon name="external"/></span>
        <strong>{source.title}</strong>
        {excerpt && <span className="web-excerpt">{excerpt}</span>}
        <small>{source.read ? '网页正文' : '搜索摘要'}</small>
    </a>;
}

function Citation({source}: {source: Source}) {
    const preview = useAnchoredPopup<HTMLAnchorElement>({alignment: 'center'});
    const timer = useRef<number>(undefined);
    const touch = useRef(false);
    useEffect(() => () => clearTimeout(timer.current), []);
    function leave() {
        clearTimeout(timer.current);
        timer.current = window.setTimeout(() => {
            if (!preview.popup.current?.contains(document.activeElement)) preview.close();
        }, 180);
    }
    return <>
        <a ref={preview.anchor} className="web-cite" href={source.url} data-turn={source.turn}
            target="_blank" rel="noopener noreferrer" aria-label={source.title + ' · ' + source.host}
            aria-expanded={preview.open} aria-controls={preview.id} aria-haspopup="dialog"
            onPointerDown={e => {touch.current = e.pointerType === 'touch';}}
            onPointerEnter={e => {
                if (e.pointerType !== 'mouse') return;
                clearTimeout(timer.current);
                timer.current = window.setTimeout(() => preview.show(), 160);
            }}
            onPointerLeave={e => {if (e.pointerType === 'mouse') leave();}}
            onFocus={e => {if (e.currentTarget.matches(':focus-visible')) preview.show();}}
            onBlur={leave}
            onClick={event => {
                if (touch.current && event.detail !== 0) {
                    event.preventDefault();
                    clearTimeout(timer.current);
                    preview.show();
                }
            }}>{source.site}</a>
        {createPortal(<div className="anchored-popup web-preview" ref={preview.popup} id={preview.id}
            role="dialog" aria-label="来源预览" popover="auto" onToggle={preview.sync}
            onPointerEnter={() => clearTimeout(timer.current)} onPointerLeave={e => {if (e.pointerType === 'mouse') leave();}}
            onBlur={leave}><SourceLink source={source}/></div>, document.body)}
    </>;
}

const SourceContext = createContext(new Map<string, Source>());

function WebLink({href, children}: {href?: string; children?: ReactNode}) {
    const sources = useContext(SourceContext);
    try {
        const source = href && sources.get(new URL(href).href);
        if (source) return <Citation source={source}/>;
    } catch { /* Keep the label as text. */ }
    return <>{children}</>;
}

const MessageMarkdown = lazy(() => import('./MessageMarkdown'));

export const MessageBody = memo(function MessageBody({text, tools}: {text: string; tools?: ToolProgress[]}) {
    const sources = tools?.length ? sourcesOf(tools) : null;
    return <Suspense fallback={text}>
        {sources?.size ? <SourceContext value={sources}><MessageMarkdown text={text} link={WebLink}/></SourceContext>
            : <MessageMarkdown text={text}/>}
    </Suspense>;
}, ({text, tools = []}, {text: nextText, tools: nextTools = []}) =>
    text === nextText && tools.length === nextTools.length && tools.every((tool, i) => tool === nextTools[i]));

const errors: Record<string, string> = {
    WEB_TIMEOUT: '请求超时', WEB_RATE_LIMITED: '请求过于频繁', WEB_PAGE_UNAVAILABLE: '网页无法读取',
    WEB_ACCOUNT_UNAVAILABLE: '请检查 DeepSeek 密钥或余额', WEB_CANCELLED: '已停止',
    WEB_TOO_LARGE: '网页内容过大', TOOL_ARGUMENTS: '搜索词或网址无效',
};

export function WebActivity({tools}: {tools: ToolProgress[]}) {
    const drawer = useRef<HTMLDialogElement>(null);
    const [cited, setCited] = useState<string[]>([]);
    const calls = tools.filter(isWebTool);
    if (!calls.length) return null;
    const sources = sourcesOf(calls);
    const active = calls.find(tool => tool.state === 'DISPATCHED');
    const failures = calls.filter(tool => tool.state !== 'SUCCEEDED' && tool.state !== 'DISPATCHED');
    const queries = calls.filter(call => call.receipt?.query);
    const referenced = cited.flatMap(url => sources.get(url) ?? []);
    const others = [...sources].filter(([url]) => !cited.includes(url)).map(([, source]) => source);
    const sites = [...new Map([...sources.values()].map(source => [source.host, source])).values()];
    const status = active ? (active.tool === 'web_search' ? '正在搜索网页…' : '正在阅读网页…')
        : failures.length ? '联网查询未完成 · ' + (errors[failures[0].reason ?? ''] ?? '服务不可用')
        : sources.size ? '' : '未找到相关网页';

    function showSources() {
        // Use actual rendered citations, ignoring example URLs in code blocks and unverified links.
        const links = document.querySelectorAll<HTMLAnchorElement>(`a.web-cite[data-turn="${calls[0].turnId}"]`);
        setCited([...new Set(Array.from(links, link => link.href))]);
        drawer.current?.showModal();
    }
    return <>
        {status && <span className="web-status" role="status"><Icon name="globe"/>{status}</span>}
        {!!(sources.size || queries.length) && <button type="button" className="web-sources" onClick={showSources}
            aria-haspopup="dialog" aria-label={`查看来源，共 ${sources.size} 个网页`}>
            <span className="web-stack">{sites.slice(0, 3).map(site => <SiteMark key={site.host} source={site}/>)}</span>
            {sources.size ? '来源' : '搜索记录'}
        </button>}
        {createPortal(<dialog ref={drawer} className="web-drawer" aria-label="网页来源"
            onClick={event => {if (event.target === event.currentTarget) drawer.current?.close();}}>
            <div className="web-drawer-body">
                <header><h2>来源</h2><button type="button" className="icon-button" aria-label="关闭来源"
                    onClick={() => drawer.current?.close()}><Icon name="close"/></button></header>
                <div className="web-source-list">
                    {!!referenced.length && <h3>回答引用 · {referenced.length}</h3>}
                    {referenced.map(source => <SourceLink key={source.url} source={source}/>)}
                    {!!others.length && <h3>{referenced.length ? '其他相关网页' : '相关网页'} · {others.length}</h3>}
                    {others.map(source => <SourceLink key={source.url} source={source}/>)}
                    {!!queries.length && <details><summary>搜索记录 · {queries.length}</summary>
                        {queries.map(call => <p key={call.operationId}>{call.receipt?.query}</p>)}</details>}
                </div>
            </div>
        </dialog>, document.body)}
    </>;
}
