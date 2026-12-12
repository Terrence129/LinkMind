import {useEffect, useRef, useState} from 'react';
import {api, ApiError, errorMessage} from './api';
import type {MemoryActivityEntry, MemoryActivityKind, ToolProgress} from './api';
import {Icon, useAnchoredPopup} from './WorkspaceControls';

const labels: Record<MemoryActivityKind, string> = {READ: '读取', ADD: '新增', UPDATE: '更新', FORGET: '忘记'};

export function MemoryIndicator({turnId, tools}: {turnId: string; tools: ToolProgress[]}) {
    const popup = useAnchoredPopup({alignment: 'center'});
    const [retry, setRetry] = useState(0);
    const [opening, setOpening] = useState(0);
    const [result, setResult] = useState<{signature: string; entries?: MemoryActivityEntry[]; error?: string}>();
    const pinned = useRef(false);
    const activeRequest = useRef<AbortController | null>(null);
    const leaveTimer = useRef<number | undefined>(undefined);
    const receipts = tools.filter(tool => tool.state === 'SUCCEEDED' && (tool.memoryActivity?.count ?? 0) > 0);
    const kinds = new Set(receipts.map(tool => tool.memoryActivity!.kind));
    const read = kinds.has('READ');
    const updated = [...kinds].some(kind => kind !== 'READ');
    const label = read && updated ? '已读取并更新记忆' : read ? '已读取记忆' : '已更新记忆';
    const signature = `${turnId}/${opening}/${retry}/${receipts.map(tool => `${tool.operationId}:${tool.memoryActivity?.count}`).join(',')}`;

    useEffect(() => {
        if (!popup.open) return;
        const request = new AbortController();
        activeRequest.current = request;
        api<MemoryActivityEntry[]>(`/turns/${turnId}/memory-activity`, {signal: request.signal})
            .then(entries => {if (!request.signal.aborted) setResult({signature, entries});})
            .catch(failure => {
                if (request.signal.aborted) return;
                if (failure instanceof ApiError && [404, 410].includes(failure.status)) setResult({signature, entries: []});
                else setResult({signature, error: errorMessage(failure)});
            });
        return () => {
            request.abort();
            if (activeRequest.current === request) activeRequest.current = null;
        };
    }, [popup.open, signature, turnId]);

    useEffect(() => () => window.clearTimeout(leaveTimer.current), []);

    function reset() {
        pinned.current = false;
        window.clearTimeout(leaveTimer.current);
        activeRequest.current?.abort();
        setResult(undefined);
    }

    function open() {
        if (popup.popup.current?.matches(':popover-open')) return;
        setOpening(value => value + 1);
        popup.show();
    }

    function close(returnFocus = false) {
        popup.close(returnFocus);
        reset();
    }

    function preview(pointer: string) {
        if (pointer !== 'mouse') return;
        window.clearTimeout(leaveTimer.current);
        open();
    }

    function leave(pointer: string) {
        if (pointer !== 'mouse' || pinned.current) return;
        window.clearTimeout(leaveTimer.current);
        leaveTimer.current = window.setTimeout(() => close(), 150);
    }

    const display = result?.signature === signature ? result : undefined;
    if (!receipts.length) return null;
    return <div className="memory-indicator">
        <button type="button" ref={popup.anchor} className="memory-capsule" aria-haspopup="dialog"
            aria-expanded={popup.open} aria-controls={popup.id}
            onPointerEnter={event => preview(event.pointerType)} onPointerLeave={event => leave(event.pointerType)}
            onClick={event => {
                if (popup.open && pinned.current) {close(true); return;}
                window.clearTimeout(leaveTimer.current);
                pinned.current = true;
                open();
                if (event.detail === 0) popup.popup.current?.focus({preventScroll: true});
            }}><Icon name="book"/><span>{label}</span></button>
        <div className="anchored-popup memory-popup" ref={popup.popup} id={popup.id}
            popover="auto" role="dialog" aria-label="本轮记忆" tabIndex={-1} onToggle={() => {
                if (!popup.popup.current?.matches(':popover-open')) reset();
                popup.sync();
            }} onPointerEnter={event => preview(event.pointerType)} onPointerLeave={event => leave(event.pointerType)}>
            <h3>本轮记忆</h3>
            {!display && <p role="status">正在检查可展示的记忆…</p>}
            {display?.error && <p role="alert">{display.error} <button type="button"
                onClick={() => setRetry(value => value + 1)}>重试</button></p>}
            {display?.entries?.length === 0 && <p role="status">这轮的记忆明细已不可用。</p>}
            {!!display?.entries?.length && <ul className="memory-entries" aria-label="记忆明细">
                {display.entries.map(entry => <li key={entry.id}>
                    <span className="memory-operation" data-kind={entry.kind}>{labels[entry.kind]}</span>
                    <div className="memory-entry-text">
                        <p>{entry.text}</p>
                        {entry.sources.length > 0 && <details>
                            <summary>查看出处</summary>
                            {entry.sources.map((source, index) => <blockquote key={`${source.sourceId}-${index}`}>
                                {source.revision !== null && <small>{source.pending ? '待核实 · ' : ''}第 {source.revision} 版</small>}
                                <p>{source.quote}</p>
                            </blockquote>)}
                        </details>}
                    </div>
                </li>)}
            </ul>}
        </div>
    </div>;
}
