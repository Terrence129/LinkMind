import {useEffect, useLayoutEffect, useMemo, useState} from 'react';
import {flushSync} from 'react-dom';
import {ApiError, resultApi, type ResultLink, type ResultSelection} from '../api';
import {usePollingVisible} from '../usePolling';
import {sameLink, validLink} from './schema';

export function resultProblem(error: unknown) {
    if (!(error instanceof ApiError)) return '连接中断，请重试。';
    switch (error.status) {
        case 401: case 403: case 404: return '此结果暂不可见，请核对登录及资料权限。';
        case 409: return '版本已变化，请核对最新结果。';
        case 410: return '资料已到期，请在对话中重新提供或获取。';
        case 422: return '此组合无法计算。请核对参数范围和资料口径。';
        default: return '暂时无法读取，请重试。';
    }
}

export function denied(error: unknown) {
    return error instanceof ApiError && [401, 403, 404, 409, 410].includes(error.status);
}

type Lease = {link: ResultLink; until: number; stop: (reason: string) => void};

// No projection cache. Only currently mounted readers participate in a conversation check.
class Readers {
    private leases = new Set<Lease>();
    private timer?: number;
    private checking?: AbortController;

    constructor(private conversation: string, private reload: () => void) {}

    private deadline(link: ResultLink, start: number) {
        return start + Math.min(15000, Date.parse(link.expiresAt) - Date.now(), Date.parse(link.validUntil) - Date.now());
    }

    watch(link: ResultLink, start: number, stop: Lease['stop']) {
        const lease = {link, until: this.deadline(link, start), stop};
        if (lease.until <= performance.now()) {
            stop('显示期限已过，请重新核对。');
            return;
        }
        this.leases.add(lease);
        this.schedule();
        return {
            valid: () => this.leases.has(lease) && performance.now() < lease.until,
            close: () => {
                if (this.leases.delete(lease)) this.schedule();
            },
        };
    }

    clear(reason: string) {
        this.checking?.abort();
        this.checking = undefined;
        window.clearTimeout(this.timer);
        const old = [...this.leases];
        this.leases.clear();
        old.forEach(lease => lease.stop(reason));
    }

    private schedule() {
        window.clearTimeout(this.timer);
        if (!this.leases.size) {
            this.checking?.abort();
            this.checking = undefined;
            return;
        }
        const left = Math.min(...Array.from(this.leases, l => l.until)) - performance.now();
        this.timer = window.setTimeout(() => {
            for (const lease of this.leases) {
                if (performance.now() < lease.until) continue;
                this.leases.delete(lease);
                lease.stop('显示期限已过，请重新核对。');
            }
            if (this.checking || !this.leases.size) this.schedule();
            else void this.check();
        }, this.checking || left < 500 ? Math.ceil(left) : left * 0.72);
    }

    private async check() {
        const batch = [...this.leases];
        const start = performance.now();
        const controller = this.checking = new AbortController();
        this.schedule();
        try {
            const links = await resultApi.check(this.conversation, batch.map(l => l.link), controller.signal);
            if (controller.signal.aborted) return;
            let changed = false;
            for (const lease of batch) {
                if (!this.leases.has(lease)) continue;
                // rightsEpoch also changes when a temporary device reveal ends.
                const link = links.find(l => validLink(l) && sameLink(l, lease.link));
                const until = link ? this.deadline(link, start) : 0;
                if (performance.now() >= Math.min(until, lease.until)) {
                    this.leases.delete(lease);
                    lease.stop('结果或权限已更新。');
                    changed = true;
                } else lease.until = until;
            }
            if (changed) this.reload();
        } catch (error) {
            if (!controller.signal.aborted) this.clear(resultProblem(error));
        } finally {
            if (controller === this.checking) {
                this.checking = undefined;
                this.schedule();
            }
        }
    }
}

export function useResultSession(owner: string, conversation: string, enabled: boolean, reload: () => void) {
    const visible = usePollingVisible();
    const [suspended, suspend] = useState(!navigator.onLine);
    const [generation, reset] = useState(0);
    const [sealed, seal] = useState(false);
    const [selection, select] = useState<ResultSelection>();
    const [channel, setChannel] = useState<BroadcastChannel>();
    const active = enabled && visible && !suspended;
    const readers = useMemo(() => active && !sealed ? new Readers(conversation, reload) : null,
        [owner, conversation, active, sealed, generation]);

    useLayoutEffect(() => () => readers?.clear('正在重新核对…'), [readers]);
    useEffect(() => {
        if (!active || sealed) select(undefined);
    }, [active, sealed]);

    useEffect(() => {
        if (!enabled) return;
        const signal = typeof BroadcastChannel === 'function' ? new BroadcastChannel('linkmind.results.' + owner) : undefined;
        setChannel(signal);
        if (signal) signal.onmessage = () => {
            select(undefined);
            reset(n => n + 1);
            reload();
        };
        // pagehide/freeze can suspend React before the next paint.
        const pause = () => flushSync(() => suspend(true));
        const resume = () => {
            suspend(!navigator.onLine);
            reset(n => n + 1);
        };
        // A native clipboard operation must not bypass the purpose-specific projection.
        const copy = (event: Event) => {
            if (event.target instanceof Element && event.target.closest('[data-protected-result]')) {
                event.preventDefault();
                return;
            }
            const selection = window.getSelection();
            if (!selection?.rangeCount || selection.isCollapsed) return;
            const range = selection.getRangeAt(0);
            for (const result of document.querySelectorAll('[data-protected-result]')) {
                if (range.intersectsNode(result)) {
                    event.preventDefault();
                    return;
                }
            }
        };
        window.addEventListener('pagehide', pause);
        window.addEventListener('offline', pause);
        window.addEventListener('linkmind-session-expired', pause);
        window.addEventListener('online', resume);
        window.addEventListener('pageshow', resume);
        window.addEventListener('focus', resume);
        document.addEventListener('freeze', pause);
        document.addEventListener('resume', resume);
        document.addEventListener('copy', copy);
        document.addEventListener('cut', copy);
        document.addEventListener('dragstart', copy);
        return () => {
            signal?.close();
            window.removeEventListener('pagehide', pause);
            window.removeEventListener('offline', pause);
            window.removeEventListener('linkmind-session-expired', pause);
            window.removeEventListener('online', resume);
            window.removeEventListener('pageshow', resume);
            window.removeEventListener('focus', resume);
            document.removeEventListener('freeze', pause);
            document.removeEventListener('resume', resume);
            document.removeEventListener('copy', copy);
            document.removeEventListener('cut', copy);
            document.removeEventListener('dragstart', copy);
        };
    }, [owner, conversation, enabled]);

    function invalidate() {
        readers?.clear('正在重新核对…');
        reset(n => n + 1);
        select(undefined);
        channel?.postMessage('changed');
        reload();
    }
    return {active, readers, sealed, selection, select, reload, revoked: invalidate,
        invalidate: () => {seal(false); invalidate();},
        conceal: () => flushSync(() => {readers?.clear('正在隐藏…'); select(undefined); seal(true);})};
}

export type ResultSession = ReturnType<typeof useResultSession>;
