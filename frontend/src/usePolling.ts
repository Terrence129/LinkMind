import {createContext, useContext, useCallback, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore} from 'react';
import type {SetStateAction} from 'react';
import {flushSync} from 'react-dom';
import {apiSnapshot, ApiError, errorMessage} from './api';

// A hidden workspace keeps drafts and SSE alive, but does not poll for inactive panels.
export const PollingEnabled = createContext(true);

function subscribeVisibility(notify: () => void) {
    document.addEventListener('visibilitychange', notify);
    return () => document.removeEventListener('visibilitychange', notify);
}

export function usePollingVisible(once = false) {
    const visible = useSyncExternalStore(subscribeVisibility, () => once || !document.hidden);
    return useContext(PollingEnabled) && visible;
}

export function usePolling<T>(path: string, enabled = true, interval = 0, query = '', retainOnError = true) {
    const active = useContext(PollingEnabled) && enabled;
    const visible = useSyncExternalStore(subscribeVisibility, () => interval === 0 || !document.hidden);
    const [snapshot, setSnapshot] = useState<{path: string; data?: T; error?: string; status?: number; disclosure?: string}>();
    const [revision, setRevision] = useState(0);
    const changes = useRef(0);
    const once = interval === 0;
    const refresh = useCallback(() => {
        changes.current++;
        if (once) setSnapshot(undefined);
        setRevision(value => value + 1);
    }, [once]);

    useEffect(() => {
        if (!active) {
            if (once) setSnapshot(undefined);
            return;
        }
        const controller = new AbortController();
        let timer: number | undefined;
        // Opening a resource is a one-time read. Only subsequent polling needs a visible tab.
        let delay = visible ? interval : 0;
        async function read() {
            const version = changes.current;
            try {
                const {data, disclosure} = await apiSnapshot<T>(path + query, {signal: controller.signal});
                if (!controller.signal.aborted && version === changes.current) {
                    delay = visible ? interval : 0;
                    // Idle lists and typing indicators repeat often. Still publish recovery after an error.
                    setSnapshot(previous => {
                        if (previous?.path === path && previous.error === undefined && previous.disclosure === disclosure) {
                            if (previous.data === data) return previous;
                            if (Array.isArray(data) && !data.length && Array.isArray(previous.data) && !previous.data.length) return previous;
                        }
                        return {path, data, disclosure};
                    });
                }
            } catch (failure) {
                delay = Math.min(delay * 2, interval * 8);
                if (!controller.signal.aborted && version === changes.current) setSnapshot(previous => ({
                    path, data: retainOnError && previous?.path === path ? previous.data : undefined,
                    error: errorMessage(failure), status: failure instanceof ApiError ? failure.status : undefined,
                }));
            } finally {
                if (delay > 0 && !controller.signal.aborted) timer = window.setTimeout(read, delay);
            }
        }
        void read();
        return () => { controller.abort(); window.clearTimeout(timer); };
    }, [path, query, active, visible, interval, once, revision, retainOnError]);

    function setData(update: SetStateAction<T | undefined>) {
        changes.current++;
        setSnapshot(previous => ({path, data: typeof update === 'function'
            ? (update as (value: T | undefined) => T | undefined)(previous?.path === path ? previous.data : undefined)
            : update}));
    }

    const current = snapshot?.path === path ? snapshot : undefined;
    // A POST may finish after a poll has removed material without changing the business version.
    // Only update the snapshot the user acted on, then read fresh authorization from the server.
    function accept(update: (value: T) => T) {
        setSnapshot(previous => previous !== current || previous?.data === undefined || previous.error ? previous
            : {...previous, data: update(previous.data)});
        refresh();
    }

    return {data: current?.data, disclosure: current?.disclosure, error: current?.error, status: current?.status, refresh, setData, accept};
}

export function usePrivateVisible(enabled: boolean) {
    const [suspended, suspend] = useState(!navigator.onLine);
    useEffect(() => {
        if (!enabled) return;
        const pause = () => flushSync(() => suspend(true));
        const resume = () => suspend(!navigator.onLine);
        resume();
        window.addEventListener('offline', pause);
        window.addEventListener('pagehide', pause);
        window.addEventListener('online', resume);
        window.addEventListener('pageshow', resume);
        document.addEventListener('freeze', pause);
        document.addEventListener('resume', resume);
        return () => {
            window.removeEventListener('offline', pause);
            window.removeEventListener('pagehide', pause);
            window.removeEventListener('online', resume);
            window.removeEventListener('pageshow', resume);
            document.removeEventListener('freeze', pause);
            document.removeEventListener('resume', resume);
        };
    }, [enabled]);
    return {active: usePollingVisible() && enabled && !suspended, suspended};
}

// A hidden panel or a restored page must never paint its old deliveries before a fresh read.
export function usePrivatePolling<T>(path: string, enabled: boolean, interval: number) {
    const {active, suspended} = usePrivateVisible(enabled);
    const poll = usePolling<T>(path, active, interval, '', false);
    useLayoutEffect(() => {
        if (!active) poll.setData(undefined);
    }, [active]);
    return {data: active && !poll.error ? poll.data : undefined, disclosure: active ? poll.disclosure : undefined, suspended,
        error: enabled && suspended ? '连接中断，请联网后重试' : active ? poll.error : undefined,
        refresh: poll.refresh, accept: poll.accept};
}
