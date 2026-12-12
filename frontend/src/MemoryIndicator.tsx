import {useEffect, useRef} from 'react';
import {usePolling} from './usePolling';
import type {MemoryActivityEntry, MemoryActivityKind, ToolProgress} from './api';
import {Icon, useAnchoredPopup} from './WorkspaceControls';

const labels: Record<MemoryActivityKind, string> = {READ: '读取', ADD: '新增', UPDATE: '更新', FORGET: '忘记'};

export function MemoryIndicator({turnId, tools}: {turnId: string; tools: ToolProgress[]}) {
    const popup = useAnchoredPopup({alignment: 'center'});
    const pinned = useRef(false);
    const leaveTimer = useRef<number | undefined>(undefined);
    const receipts = tools.filter(tool => tool.state === 'SUCCEEDED' && (tool.memoryActivity?.count ?? 0) > 0);
    const kinds = new Set(receipts.map(tool => tool.memoryActivity!.kind));
    const read = kinds.has('READ');
    const updated = [...kinds].some(kind => kind !== 'READ');
    const label = read && updated ? '已读取并更新记忆' : read ? '已读取记忆' : '已更新记忆';
    const signature = receipts.map(tool => `${tool.operationId}:${tool.memoryActivity?.count}`).join(',');

    useEffect(() => () => window.clearTimeout(leaveTimer.current), []);

    function reset() {
        pinned.current = false;
        window.clearTimeout(leaveTimer.current);
    }

    function close(returnFocus = false) {
        popup.close(returnFocus);
        reset();
    }

    function preview(pointer: string) {
        if (pointer !== 'mouse') return;
        window.clearTimeout(leaveTimer.current);
        popup.show();
    }

    function leave(pointer: string) {
        if (pointer !== 'mouse' || pinned.current) return;
        window.clearTimeout(leaveTimer.current);
        leaveTimer.current = window.setTimeout(() => close(), 150);
    }

    if (!receipts.length) return null;
    return <div className="memory-indicator">
        <button type="button" ref={popup.anchor} className="memory-capsule" aria-haspopup="dialog"
            aria-expanded={popup.open} aria-controls={popup.id}
            onPointerEnter={event => preview(event.pointerType)} onPointerLeave={event => leave(event.pointerType)}
            onClick={event => {
                if (popup.open && pinned.current) {close(true); return;}
                window.clearTimeout(leaveTimer.current);
                pinned.current = true;
                popup.show();
                if (event.detail === 0) popup.popup.current?.focus({preventScroll: true});
            }}><Icon name="book"/><span>{label}</span></button>
        <div className="anchored-popup memory-popup" ref={popup.popup} id={popup.id}
            popover="auto" role="dialog" aria-label="本轮记忆" tabIndex={-1} onToggle={() => {
                if (!popup.popup.current?.matches(':popover-open')) reset();
                popup.sync();
            }} onPointerEnter={event => preview(event.pointerType)} onPointerLeave={event => leave(event.pointerType)}>
            <h3>本轮记忆</h3>
            {popup.open && <MemoryDetails key={signature} turnId={turnId}/>}
        </div>
    </div>;
}

function MemoryDetails({turnId}: {turnId: string}) {
    const {data, error, status, refresh} = usePolling<MemoryActivityEntry[]>(`/turns/${turnId}/memory-activity`);
    if (status === 404 || status === 410 || data?.length === 0) return <p role="status">这轮的记忆明细已不可用。</p>;
    if (error) return <p role="alert">{error} <button type="button" onClick={refresh}>重试</button></p>;
    if (!data) return <p role="status">正在检查可展示的记忆…</p>;
    return <ul className="memory-entries" aria-label="记忆明细">
        {data.map(entry => <li key={entry.id}>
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
    </ul>;
}
