import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {PreviewImage} from './PreviewImage';
import {MessageAttachment} from './MessageAttachment';
import {api, errorMessage} from './api';
import {useHandoff, WechatComposer} from './WechatComposer';
import {ChannelTime, type ChannelThread} from './Channel';
import type {ChannelPreview} from './ChannelView';
import {ChannelAvatar, type Face} from './ChannelAvatar';
import {usePolling, usePollingVisible} from './usePolling';
import {Icon} from './WorkspaceControls';
import {useChannelActions, type Destination, type Message} from './ChannelActions';
import {ChannelVoice} from './ChannelVoice';
import {emojiText} from './channelEmoji';

type Page = {mediaVersion?:number|null; source?: 'platform' | 'fallback' | 'cache'; manual?:string[]; messages: Message[]; sent: string[]; nextCursor: string | null; partial: boolean;
    originalId: string | null; anchor: Message | null};
type Thread = Pick<ChannelThread, 'title' | 'id' | 'kind' | 'ownerLinked'> & {faces?: Face[]; agentUnreadIds?: string[]};

function MessageRow({message, mediaVersion, thread, manual, sent, original, account, toolbar, quoted, unread}: {
    mediaVersion:number|null; message: Message; thread: Thread; manual:boolean; sent: boolean; original: boolean; account: Face;
    toolbar: ReturnType<typeof useChannelActions>['toolbar'];
    quoted?: Message;
    unread: boolean;
}) {
    const voice = message.actions?.includes('voice') && message.revision;
    const outgoing = message.direction === 'outgoing';
    const direct = message.direction === 'incoming' && thread.kind === 'direct';
    const face = outgoing ? account : direct ? {name: thread.title, avatar: thread.faces?.[0]?.avatar ?? message.avatar}
        : {name: message.sender, avatar: message.avatar};
    const source = manual ? '本人手动发送' : sent ? '助手发出' : '本账号发出，来源未确认';
    const author = face.name || (outgoing ? '本账号' : '群成员');
    const quote = message.quote;
    const quotedAuthor = quote && ((quote.direction === 'outgoing' ? account.name : quoted?.sender || quote.sender)
        || (quote.direction === 'incoming' && thread.kind === 'direct' ? thread.title : '引用消息'));
    const excerpt = quote && <><strong>{quotedAuthor}</strong>{' · '}
        {emojiText(quoted && !quoted.revision ? quoted.text : quote.text)}</>;
    return <article className={'channel-message' + (outgoing ? ' outbound' : '')} data-original={original || undefined}
        data-voice={voice ? true : undefined} data-message={message.id} tabIndex={-1}>
        <ChannelAvatar preview faces={[face]}/>
        <div>
            <header>
                {original && <small>原消息</small>}
                <strong dir="auto">{author}</strong>
                {outgoing && face.name && <span>{source}</span>}
                <ChannelTime iso={message.createdAt} full/>
                {unread && <small>Agent 未读</small>}
                {toolbar(message, author)}
            </header>
            {message.media?.map((file,index)=>{
                if (!message.revision) return null;
                const query=new URLSearchParams({message:message.id,revision:message.revision,index:String(index)});
                const download='/api/channel/threads/'+thread.id+'/attachment?'+query;
                return <MessageAttachment key={download} channel file={{...file,download,preview:download+'&preview=true'}}/>;
            })}
            {voice ? <ChannelVoice key={voice+':'+mediaVersion} thread={thread.id} message={message.id}
                revision={voice} allowed={mediaVersion!==null}/> : message.share ? <div className="channel-share" aria-label="作品卡片">
                <small>抖音作品</small>
                <strong dir="auto">{message.share.title || '未提供标题'}</strong>
                <span>{message.share.author ? '作者 ID · ' + message.share.author : '未提供作者'}</span>
                <small>作品 ID · {message.share.id}</small>
            </div> : message.sticker ? <PreviewImage className="channel-sticker" alt="微信表情包"
                src={'/api/channel/threads/'+thread.id+'/sticker?message='+encodeURIComponent(message.id)}/> : message.text && !message.actions?.includes('preview') &&
                <p dir="auto">{emojiText(message.text)}</p>}
            {quote && <blockquote className="channel-quote" dir="auto">
                {quoted ? <button type="button" title="定位原消息" className="channel-jump" onClick={event => {
                    const target = event.currentTarget.closest('.channel-lines')?.querySelector<HTMLElement>(
                        '[data-message="' + CSS.escape(quoted.id) + '"]');
                    target?.scrollIntoView({block: 'center'});
                    target?.focus({preventScroll: true});
                }}>{excerpt}</button> : excerpt}
            </blockquote>}
        </div>
    </article>;
}

export function ChannelMessages({application, wechat, remoteHistory, thread, entry, active, account, destinations, refreshInbox, updatePreview}: {
    application:string; wechat:boolean; remoteHistory:boolean; thread: Thread; entry?: string; active: boolean; account: Face; destinations: Destination[]; refreshInbox: () => void;
    updatePreview: (id: string, preview: ChannelPreview | null) => void;
}) {
    const base = '/channel/threads/' + encodeURIComponent(thread.id);
    const path = base + '/messages';
    const visible = usePollingVisible();
    const params = new URLSearchParams();
    if (remoteHistory) params.set('history','true');
    if (entry) params.set('entry',entry);
    // Only opening, refreshing or paging a conversation requests platform history. Poll the local feed for arrivals.
    const {data, error, refresh} = usePolling<Page>(path + (params.size ? '?' + params : ''),
        active && (!remoteHistory || visible), remoteHistory ? 0 : 5000);
    const live = usePolling<Page>(path, active && remoteHistory && !!data && !error, 5000);
    const activity = usePolling<boolean>(base + '/typing', active, 1200);
    const typing = active && !activity.error && activity.data === true;
    const wasTyping = useRef(false);
    // Older servers lack both manual receipts and the handoff endpoint.
    const supportsHandoff = Array.isArray(data?.manual) && (application !== 'clawbot' || thread.ownerLinked);
    const handoff=useHandoff(thread.id,active && supportsHandoff,application);
    const {toolbar, panel, composing} = useChannelActions(thread, account.name, destinations, () => { refresh(); refreshInbox(); },handoff);
    const [find,setFind]=useState('');
    const [hit,setHit]=useState(0);
    useEffect(() => {
        if (typing !== wasTyping.current) {
            wasTyping.current = typing;
            if (active) { if (!remoteHistory) refresh(); refreshInbox(); }
        }
    }, [typing, active, remoteHistory, refresh, refreshInbox]);
    const [older, setOlder] = useState<Page[]>([]);
    const [loading, setLoading] = useState(false);
    const [pageError, setPageError] = useState('');
    const [away, setAway] = useState(false);
    const request = useRef<AbortController | null>(null);
    const scroll = useRef<HTMLDivElement>(null);
    const initial = useRef(true);
    const following = useRef(true);
    const offset = useRef<number | null>(null);
    const next = (older.at(-1) ?? data)?.nextCursor;

    useEffect(() => () => request.current?.abort(), []);
    useEffect(() => {
        if (!error && (!remoteHistory || data)) return;
        request.current?.abort();
        request.current = null;
        setLoading(false);
        setOlder([]);
        setPageError('');
        initial.current = true;
    }, [error, remoteHistory, !!data]);

    async function earlier() {
        if (!next || request.current || !data) return;
        const controller = new AbortController();
        request.current = controller;
        setLoading(true);
        setPageError('');
        try {
            const page = await api<Page>(path + (remoteHistory ? '?history=true&cursor=' : '?cursor=') + encodeURIComponent(next), {signal: controller.signal});
            if (controller.signal.aborted) return;
            if (page.nextCursor && (page.nextCursor === next || older.some(item => item.nextCursor === page.nextCursor))) {
                setPageError('无法继续翻页，请重新读取。');
                return;
            }
            const box = scroll.current;
            if (box) offset.current = box.scrollHeight - box.scrollTop;
            // Retain the boundary page if new arrivals push its oldest rows off the live page.
            setOlder(previous => previous.length ? [...previous, page] : [data, page]);
        } catch (failure) {
            if (!controller.signal.aborted) setPageError(errorMessage(failure));
        } finally {
            if (request.current === controller) {
                request.current = null;
                setLoading(false);
            }
        }
    }

    useLayoutEffect(() => {
        const box = scroll.current;
        if (!box || !data || error || !active) return;
        const original = box.querySelector<HTMLElement>('[data-original]');
        if (initial.current && original) original.scrollIntoView({block: 'center'});
        else if (offset.current !== null) box.scrollTop = box.scrollHeight - offset.current;
        else if (following.current) box.scrollTop = box.scrollHeight;
        offset.current = null;
        initial.current = false;
        following.current = box.scrollHeight - box.scrollTop - box.clientHeight < 32;
        setAway(!following.current);
    }, [active, data, error, older, typing, live.data]);

    // A confirmation panel or a narrower viewport can change both heights without a new page.
    useLayoutEffect(() => {
        const box = scroll.current;
        if (!box || !active) return;
        const observer = new ResizeObserver(() => {
            if (following.current) box.scrollTop = box.scrollHeight;
            following.current = box.scrollHeight - box.scrollTop - box.clientHeight < 32;
            setAway(!following.current);
        });
        observer.observe(box);
        if (box.firstElementChild) observer.observe(box.firstElementChild);
        return () => observer.disconnect();
    }, [active, !!data, !!error]);

    const seen = new Set<string>();
    const pages = data ? [data, ...older] : [];
    if (data && remoteHistory && live.data && !live.error) {
        const newest = data.messages[0]?.createdAt;
        // Do not replace the platform cursor with a local message ID.
        const arrivals = live.data.messages.filter(m => !newest || Date.parse(m.createdAt) > Date.parse(newest));
        if (arrivals.length) pages.unshift({...live.data, messages: arrivals});
    }
    const manual = new Set(pages.flatMap(page=>page.manual??[]));
    const sent = new Set(pages.flatMap(page => page.sent));
    const rows = pages.flatMap(page => page.messages.filter(message => !seen.has(message.id) && seen.add(message.id))).reverse();
    const latest = rows.at(-1);
    const author = latest?.direction === 'outgoing' ? account.name : latest?.sender;
    const summary = latest && (author ? author + ' · ' : '') + (latest.text || latest.media?.map(file=>file.name).join("、") || "").slice(0,160);
    const time = latest?.createdAt;
    const loaded = remoteHistory && !!data && !error;
    useLayoutEffect(() => {
        if (loaded) updatePreview(thread.id, time && summary ? {text: summary, createdAt: time} : null);
    }, [loaded, thread.id, time, summary, updatePreview]);

    if (error) return <div className="activity-empty"><p role="alert">{error}</p>
        <button type="button" onClick={refresh}>重新读取</button></div>;
    if (!data) return <p className="channel-hint" role="status">正在读取消息…</p>;

    const anchor = data.originalId && !seen.has(data.originalId) ? data.anchor : null;
    const messages = anchor ? [anchor, ...rows] : rows;
    const originals = new Map(messages.filter(message => message.serverId).map(message => [message.serverId, message]));
    const unread = new Set(thread.agentUnreadIds);
    function row(message: Message) {
        const quoted = message.quote && originals.get(message.quote.serverId);
        return <MessageRow mediaVersion={data?.mediaVersion ?? null} key={message.id} message={message} thread={thread} account={account} toolbar={toolbar} manual={manual.has(message.serverId)} unread={unread.has(message.id)}
            quoted={quoted !== message ? quoted : undefined} original={message.id === data?.originalId} sent={sent.has(message.serverId)}/>;
    }

    const matches=find.trim()?rows.filter(m=>[m.text,...m.media?.map(file=>file.name) ?? []].some(value=>value.toLowerCase().includes(find.trim().toLowerCase()))).reverse():[];
    return <div className="channel-history">
        {remoteHistory && <div className="channel-hint" role="status">
            {data.source === 'platform' ? (thread.kind==='direct'?'已读取私信历史，仅显示可解析的消息。':'已读取群聊历史，仅显示可解析的消息。')
                : data.source === 'fallback' ? '历史暂不可用，仅显示本机缓存。' : '当前仅显示本机缓存。'}
            <button type="button" className="channel-action" onClick={refresh}>刷新消息</button>
        </div>}
        <div className="wx-buttons wx-find">
            <input type="search" className="wx-search" aria-label="查找聊天记录" placeholder="查找聊天记录"
                value={find} onChange={e=>{setFind(e.target.value);setHit(0);}}/>
            {find && <><small>已加载 {matches.length} 条匹配</small>
                {!!matches.length && <button type="button" onClick={()=>{
                    const id=matches[hit%matches.length].id;
                    const node=scroll.current?.querySelector<HTMLElement>('[data-message="'+CSS.escape(id)+'"]');
                    node?.focus({preventScroll:true});node?.scrollIntoView({block:'center'});
                    following.current=false;setHit(hit+1);
                }}>定位下一条</button>}
                {next && <button type="button" disabled={loading} onClick={()=>void earlier()}>加载更早记录</button>}</>}
        </div>
        <div className="channel-viewport">
        <div className="channel-scroll" ref={scroll} role="region" aria-label="聊天记录" tabIndex={0}
            onScroll={event => {
                const box = event.currentTarget;
                following.current = box.scrollHeight - box.scrollTop - box.clientHeight < 32;
                setAway(!following.current);
            }}>
            <div className="channel-lines">
                {data.originalId && !seen.has(data.originalId) && (anchor ? <>
                    {row(anchor)}
                    <div className="channel-divider">以下为最近的聊天记录</div>
                </> : <p className="channel-hint" role="status">未找到对应原消息，以下为最近的聊天记录。</p>)}
                {!remoteHistory && (data.partial || older.some(page => page.partial)) && <p className="channel-hint">当前账号只提供了部分记录</p>}
                {next && <button className="channel-action channel-earlier" type="button" disabled={loading}
                    onClick={() => void earlier()}>{loading ? '正在读取…' : '查看更早消息'}</button>}
                {pageError && <p className="settings-error" role="alert">{pageError}</p>}
                {rows.length ? rows.map(row) : !typing && <div className="activity-empty">
                    {remoteHistory ? data.source === 'platform' ? '已加载的记录中没有可显示的消息' : '本机暂无缓存消息' : '暂无消息'}
                </div>}
                {typing && <div className="channel-message outbound channel-typing" role="status">
                    <ChannelAvatar preview faces={[account]}/>
                    <p>Agent 正在输入<span aria-hidden="true"><i/><i/><i/></span></p>
                </div>}
            </div>
        </div>
        {away && <button type="button" className="channel-latest" onClick={() => {
            if (scroll.current) scroll.current.scrollTop = scroll.current.scrollHeight;
        }}><Icon name="arrowDown"/>回到最新</button>}
        </div>
        {panel(messages)}
        {wechat && !supportsHandoff && <p className="channel-hint" role="status">接管和手动发送需要新版后端。</p>}
        {supportsHandoff && <div hidden={composing}><WechatComposer account={account.name} thread={thread} handoff={handoff}
            refresh={()=>{refresh();refreshInbox();}}/></div>}
    </div>;
}
