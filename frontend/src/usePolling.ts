import {createContext, useContext, useCallback, useEffect, useRef, useState} from 'react';
import type {SetStateAction} from 'react';
import {api, ApiError, errorMessage} from './api';

// A hidden workspace keeps drafts and SSE alive, but does not poll for inactive panels.
export const PollingEnabled = createContext(true);

export function usePolling<T>(path: string, enabled = true, interval = 0) {
    const active = useContext(PollingEnabled) && enabled;
    const [snapshot, setSnapshot] = useState<{path: string; data?: T; error?: string; status?: number}>();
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
        let delay = interval;
        async function read() {
            const version = changes.current;
            try {
                const data = await api<T>(path, {signal: controller.signal});
                if (!controller.signal.aborted && version === changes.current) {
                    delay = interval;
                    // Idle lists and typing indicators repeat often. Still publish recovery after an error.
                    setSnapshot(previous => {
                        if (previous?.path === path && previous.error === undefined) {
                            if (previous.data === data) return previous;
                            if (Array.isArray(data) && !data.length && Array.isArray(previous.data) && !previous.data.length) return previous;
                        }
                        return {path, data};
                    });
                }
            } catch (failure) {
                delay = Math.min(delay * 2, interval * 8);
                if (!controller.signal.aborted && version === changes.current) setSnapshot(previous => ({
                    path, data: previous?.path === path ? previous.data : undefined,
                    error: errorMessage(failure), status: failure instanceof ApiError ? failure.status : undefined,
                }));
            } finally {
                if (delay > 0 && !controller.signal.aborted) timer = window.setTimeout(read, delay);
            }
        }
        void read();
        return () => { controller.abort(); window.clearTimeout(timer); };
    }, [path, active, interval, once, revision]);

    function setData(update: SetStateAction<T | undefined>) {
        changes.current++;
        setSnapshot(previous => ({path, data: typeof update === 'function'
            ? (update as (value: T | undefined) => T | undefined)(previous?.path === path ? previous.data : undefined)
            : update}));
    }

    const current = snapshot?.path === path ? snapshot : undefined;
    return {data: current?.data, error: current?.error, status: current?.status, refresh, setData};
}
