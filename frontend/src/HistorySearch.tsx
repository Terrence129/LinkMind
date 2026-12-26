import {createContext, useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {KeyboardEvent, PointerEvent} from 'react';
import {api, errorMessage} from './api';
import type {Conversation, SearchPage} from './api';
import {usePrivateVisible} from './usePolling';

export const RefreshSearch = createContext<(() => void) | null>(null);

export function HistorySearch({shown, conversations, open, close, actions: commands, revision}: {
    shown: boolean;
    conversations: Conversation[];
    open: (conversationId: string, messageId?: string | null) => void;
    close: () => void;
    actions: {title: string; detail: string; shortcut?: string; run: () => void}[];
    revision: number;
}) {
    const dialog = useRef<HTMLDialogElement>(null);
    const input = useRef<HTMLInputElement>(null);
    const results = useRef<HTMLDivElement>(null);
    const outsideDown = useRef<{id: number; x: number; y: number} | null>(null);
    const request = useRef<AbortController | null>(null);
    const [draft, setDraft] = useState('');
    const [result, setResult] = useState<{term: string; page: SearchPage}>();
    const [pending, setPending] = useState(false);
    const [error, setError] = useState('');
    const [active, setActive] = useState(0);
    const [retry, setRetry] = useState(0);
    const [pressed, setPressed] = useState<{page?: SearchPage}>();
    const {active: visible} = usePrivateVisible(shown);
    const term = draft.trim();
    const matches = !visible ? undefined : pressed ? pressed.page : result?.term === term ? result.page : undefined;

    useLayoutEffect(() => {
        const box = dialog.current;
        if (!box) return;
        if (shown && !box.open) {
            setDraft('');
            setActive(0);
            setError('');
            box.showModal();
            input.current?.focus({preventScroll: true});
        } else if (!shown) {
            if (box.open) box.close();
            setDraft('');
        }
    }, [shown]);

    useLayoutEffect(() => {
        if (shown && results.current) results.current.scrollTop = 0;
    }, [shown, term]);

    async function search(text: string, previous?: SearchPage) {
        request.current?.abort();
        const controller = new AbortController();
        request.current = controller;
        setError('');
        setPending(true);
        try {
            const params = new URLSearchParams({q: text});
            if (previous?.next) {
                params.set('before', previous.next.before);
                params.set('beforeId', previous.next.beforeId);
            }
            const page = await api<SearchPage>(`/conversations/search?${params}`, {signal: controller.signal});
            if (controller.signal.aborted) return;
            setResult({term: text, page: previous ? {...page, hits: [...previous.hits, ...page.hits]} : page});
            if (!previous) setActive(0);
        } catch (failure) {
            if (!controller.signal.aborted) setError(errorMessage(failure));
        } finally {
            if (!controller.signal.aborted) setPending(false);
        }
    }

    // Clear both the page and the touch-down snapshot before a stale hit can paint or be selected.
    useLayoutEffect(() => {
        request.current?.abort();
        setPressed(undefined);
        setResult(undefined);
        setPending(visible && !!term);
        setError('');
        if (!visible || !term) return;
        const timer = window.setTimeout(() => void search(term), 160);
        return () => {
            window.clearTimeout(timer);
            request.current?.abort();
        };
    }, [visible, term, revision, retry]);

    // Search may include conversations outside the mounted work lists. Bound the lifetime of
    // these snippets while the palette stays open. Idle and empty searches make no requests.
    useEffect(() => {
        if (!visible || pending || !matches?.hits.length) return;
        const timer = window.setTimeout(() => setRetry(value => value + 1), 30000);
        return () => window.clearTimeout(timer);
    }, [visible, matches, pending]);

    function select(run: () => void) {
        dialog.current?.close();
        close();
        run();
    }

    const query = term.toLowerCase();
    const rows = term ? (matches?.hits ?? []).map(hit => ({key: hit.conversationId, title: hit.title,
        snippet: hit.snippet, detail: hit.archived ? '已归档' : '', run: () => open(hit.conversationId, hit.messageId)}))
        : conversations.slice(0, 40).map(item => ({key: item.id, title: item.title, snippet: '',
            detail: '', run: () => open(item.id)}));
    const actions = commands.filter(action => (action.title + ' ' + action.detail).toLowerCase().includes(query));
    const more = matches?.next ? {key: 'more', title: '更多结果', run: () => void search(term, matches)} : null;
    const options = more ? [...rows, ...actions, more] : [...rows, ...actions];
    const position = Math.min(active, options.length - 1);
    const optionId = (index: number) => `history-option-${index}`;

    function onKeyDown(event: KeyboardEvent<HTMLInputElement>) {
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (['ArrowUp', 'ArrowDown'].includes(event.key) && options.length) {
            event.preventDefault();
            const next = (position + (event.key === 'ArrowDown' ? 1 : options.length - 1)) % options.length;
            setActive(next);
            document.getElementById(optionId(next))?.scrollIntoView({block: 'nearest'});
        } else if (event.key === 'Enter') {
            event.preventDefault();
            const item = options[position];
            if (!item || (item === more && pending)) return;
            if (item === more) item.run();
            else select(item.run);
        } else if (event.key === 'Escape') {
            event.preventDefault();
            close();
        }
    }

    function isOutside(event: PointerEvent<HTMLDialogElement>) {
        if (event.target !== event.currentTarget) return false;
        const box = event.currentTarget.getBoundingClientRect();
        return event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom;
    }

    function optionProps(index: number) {
        return {id: optionId(index), tabIndex: -1, role: 'option', 'aria-selected': index === position,
            className: 'palette-option', onPointerDown: (event: PointerEvent) => {
                if (term && event.button === 0) setPressed({page: matches});
            }, onPointerMove: (event: PointerEvent) => {
                if (event.pointerType !== 'touch') setActive(index);
            }} as const;
    }

    return <dialog ref={dialog} className="workspace-dialog search-palette" aria-labelledby="palette-title"
        onClose={() => { if (!dialog.current?.open) close(); }}
        onPointerDown={event => {
            outsideDown.current = event.button === 0 && isOutside(event)
                ? {id: event.pointerId, x: event.clientX, y: event.clientY} : null;
        }} onPointerUp={event => {
            // Keep the pressed row in place through its click when remote results arrive.
            if (pressed) window.setTimeout(() => setPressed(undefined), 0);
            const start = outsideDown.current;
            outsideDown.current = null;
            if (start?.id === event.pointerId && isOutside(event) && Math.hypot(start.x - event.clientX, start.y - event.clientY) < 6) close();
        }} onPointerCancel={() => {outsideDown.current = null; setPressed(undefined);}}>
        <h2 id="palette-title">快速跳转</h2>
        <input ref={input} id="history-search" className="palette-search" type="search" role="combobox"
            aria-label="搜索聊天" placeholder="搜索对话和操作…" autoComplete="off" spellCheck={false} maxLength={160}
            aria-autocomplete="list" aria-expanded={shown} aria-controls="palette-results"
            aria-activedescendant={position >= 0 ? optionId(position) : undefined}
            value={draft} onChange={event => {
                setDraft(event.target.value);
                setActive(0);
            }} onKeyDown={onKeyDown}/>
        <div ref={results} id="palette-results" role="listbox" aria-label="快速切换结果" aria-busy={pending}>
            {rows.length > 0 && <div role="group" aria-label="对话">
                <h3>对话</h3>
                {rows.map((item, index) => <button key={item.key} type="button" {...optionProps(index)}
                    onClick={() => select(item.run)} title={item.title}>
                    <span className="palette-title"><strong>{item.title}</strong>{item.snippet && <span>{item.snippet}</span>}</span>
                    {item.detail && <small>{item.detail}</small>}
                    <kbd aria-hidden="true">↵</kbd>
                </button>)}
            </div>}
            {actions.length > 0 && <div role="group" aria-label="操作">
                <h3>操作</h3>
                {actions.map((item, index) => <button key={item.title} type="button" {...optionProps(rows.length + index)}
                    onClick={() => select(item.run)}>
                    <span className="palette-title">{item.title}</span><small>{item.detail}</small>
                    <kbd className={item.shortcut ? 'shortcut' : undefined} aria-hidden="true">{item.shortcut || '↵'}</kbd>
                </button>)}
            </div>}
            {more && <button type="button" {...optionProps(options.length - 1)} disabled={pending} onClick={more.run}>{more.title}</button>}
        </div>
        {error ? <div className="palette-status form-error" role="alert">{error}
            <button type="button" onClick={() => setRetry(value => value + 1)}>重试</button></div>
            : <p className="palette-status" role="status">{pending ? '正在搜索对话…'
                : matches && !options.length ? '没有匹配的对话或操作' : '↑ ↓ 选择 · Enter 打开 · Esc 关闭'}</p>}
    </dialog>;
}
