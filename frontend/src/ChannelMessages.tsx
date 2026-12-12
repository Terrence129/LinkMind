import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {api, errorMessage} from './api';
import {ChannelTime, type ChannelThread} from './Channel';
import {ChannelAvatar, type Face} from './ChannelAvatar';
import {usePolling} from './usePolling';
import {Icon} from './WorkspaceControls';
import {useChannelActions, type Destination, type Message} from './ChannelActions';
import {emojiText} from './channelEmoji';

type Page = {messages: Message[]; sent: string[]; nextCursor: string | null; partial: boolean;
    originalId: string | null; anchor: Message | null};
type Thread = Pick<ChannelThread, 'title' | 'id' | 'kind'> & {faces?: Face[]};

function Sticker({id, thread}: {id: string; thread: string}) {
    const [failed, setFailed] = useState(false);
    return failed ? <p className="channel-missing">[表情包暂不可用]</p> :
        <img className="channel-sticker" alt="微信表情包" loading="lazy" decoding="async"
            src={'/api/channel/threads/' + encodeURIComponent(thread) + '/sticker?message=' + encodeURIComponent(id)}
            onError={() => setFailed(true)}/>;
}

function MessageRow({message, thread, sent, original, account, toolbar, quoted}: {
    message: Message; thread: Thread; sent: boolean; original: boolean; account: Face;
    toolbar: ReturnType<typeof useChannelActions>['toolbar'];
    quoted?: Message;
}) {
    const outgoing = message.direction === 'outgoing';
    const direct = message.direction === 'incoming' && thread.kind === 'direct';
    const face = outgoing ? account : direct ? thread.faces?.[0] ?? {name: thread.title}
        : {name: message.sender, avatar: message.avatar};
    const source = sent ? '助手发出' : '本账号发出';
    const author = face.name || (outgoing ? source : message.avatar ? '群成员' : '未知发送者');
    const quote = message.quote;
    const quotedAuthor = quote && ((quote.direction === 'outgoing' ? account.name : quoted?.sender || quote.sender)
        || (quote.direction === 'incoming' && thread.kind === 'direct' ? thread.title : '引用消息'));
    const excerpt = quote && <><strong>{quotedAuthor}</strong>{' · '}
        {emojiText(quoted && !quoted.revision ? quoted.text : quote.text)}</>;
    return <article className={'channel-message' + (outgoing ? ' outbound' : '')} data-original={original || undefined}
        data-message={message.id} tabIndex={-1}>
        <ChannelAvatar faces={[face]}/>
        <div>
            <header>
                {original && <small>原消息</small>}
                <strong dir="auto">{author}</strong>
                {outgoing && face.name && <span>{source}</span>}
                <ChannelTime iso={message.createdAt} full/>
                {toolbar(message, author)}
            </header>
            {message.share ? <div className="channel-share" aria-label="作品卡片">
                <small>抖音作品</small>
                <strong dir="auto">{message.share.title || '未提供标题'}</strong>
                <span>{message.share.author ? '作者 ID · ' + message.share.author : '未提供作者'}</span>
                <small>作品 ID · {message.share.id}</small>
            </div> : message.sticker ? <Sticker thread={thread.id} id={message.id}/> : <p dir="auto">{emojiText(message.text)}</p>}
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

export function ChannelMessages({thread, entry, active, account, destinations, refreshInbox}: {
    thread: Thread; entry?: string; active: boolean; account: Face; destinations: Destination[]; refreshInbox: () => void;
}) {
    const base = '/channel/threads/' + encodeURIComponent(thread.id);
    const path = base + '/messages';
    const {data, error, refresh} = usePolling<Page>(path + (entry ? '?entry=' + encodeURIComponent(entry) : ''), active, 5000);
    const activity = usePolling<boolean>(base + '/typing', active, 1200);
    const typing = active && !activity.error && activity.data === true;
    const wasTyping = useRef(false);
    const {toolbar, panel} = useChannelActions(thread, account.name, destinations, () => { refresh(); refreshInbox(); });
    useEffect(() => {
        if (typing !== wasTyping.current) {
            wasTyping.current = typing;
            if (active) { refresh(); refreshInbox(); }
        }
    }, [typing, active, refresh, refreshInbox]);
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
        if (!error) return;
        request.current?.abort();
        request.current = null;
        setLoading(false);
        setOlder([]);
        initial.current = true;
    }, [error]);

    async function earlier() {
        if (!next || request.current || !data) return;
        const controller = new AbortController();
        request.current = controller;
        setLoading(true);
        setPageError('');
        try {
            const page = await api<Page>(path + '?cursor=' + encodeURIComponent(next), {signal: controller.signal});
            if (controller.signal.aborted) return;
            if (page.nextCursor && older.some(item => item.nextCursor === page.nextCursor)) {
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
    }, [active, data, error, older, typing]);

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

    if (error) return <div className="activity-empty"><p role="alert">{error}</p>
        <button type="button" onClick={refresh}>重新读取</button></div>;
    if (!data) return <p className="channel-hint" role="status">正在读取消息…</p>;

    const seen = new Set<string>();
    const pages = [data, ...older];
    const sent = new Set(pages.flatMap(page => page.sent));
    const rows = pages.flatMap(page => page.messages.filter(message => !seen.has(message.id) && seen.add(message.id))).reverse();
    const anchor = data.originalId && !seen.has(data.originalId) ? data.anchor : null;
    const messages = anchor ? [anchor, ...rows] : rows;
    const originals = new Map(messages.filter(message => message.serverId).map(message => [message.serverId, message]));
    function row(message: Message) {
        const quoted = message.quote && originals.get(message.quote.serverId);
        return <MessageRow key={message.id} message={message} thread={thread} account={account} toolbar={toolbar}
            quoted={quoted !== message ? quoted : undefined} original={message.id === data?.originalId} sent={sent.has(message.serverId)}/>;
    }

    return <div className="channel-history">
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
                {(data.partial || older.some(page => page.partial)) && <p className="channel-hint">当前账号只提供了部分记录</p>}
                {next && <button className="channel-action channel-earlier" type="button" disabled={loading}
                    onClick={() => void earlier()}>{loading ? '正在读取…' : '查看更早消息'}</button>}
                {pageError && <p className="settings-error" role="alert">{pageError}</p>}
                {rows.length ? rows.map(row) : !typing && <div className="activity-empty">暂无消息</div>}
                {typing && <div className="channel-message outbound channel-typing" role="status">
                    <ChannelAvatar faces={[account]}/>
                    <p>Agent 正在输入<span aria-hidden="true"><i/><i/><i/></span></p>
                </div>}
            </div>
        </div>
        {away && <button type="button" className="channel-latest" onClick={() => {
            if (scroll.current) scroll.current.scrollTop = scroll.current.scrollHeight;
        }}><Icon name="arrowDown"/>回到最新</button>}
        {panel(messages)}
    </div>;
}
