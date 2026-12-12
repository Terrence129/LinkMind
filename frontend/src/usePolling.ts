import {useCallback, useEffect, useRef, useState} from 'react';
import type {SetStateAction} from 'react';
import {api, errorMessage} from './api';

export function usePolling<T>(path: string, active: boolean, interval: number) {
    const [snapshot, setSnapshot] = useState<{path: string; data?: T; error?: string}>();
    const [revision, setRevision] = useState(0);
    const changes = useRef(0);
    const refresh = useCallback(() => {
        changes.current++;
        setRevision(value => value + 1);
    }, []);

    useEffect(() => {
        if (!active) return;
        const controller = new AbortController();
        let timer: number | undefined;
        let delay = interval;
        async function read() {
            const version = changes.current;
            try {
                const data = await api<T>(path, {signal: controller.signal});
                delay = interval;
                if (!controller.signal.aborted && version === changes.current) setSnapshot({path, data});
            } catch (failure) {
                delay = Math.min(delay * 2, interval * 8);
                if (!controller.signal.aborted && version === changes.current) setSnapshot(previous => ({
                    path, data: previous?.path === path ? previous.data : undefined, error: errorMessage(failure),
                }));
            } finally {
                if (!controller.signal.aborted) timer = window.setTimeout(read, delay);
            }
        }
        void read();
        return () => { controller.abort(); window.clearTimeout(timer); };
    }, [path, active, interval, revision]);

    function setData(update: SetStateAction<T | undefined>) {
        changes.current++;
        setSnapshot(previous => ({path, data: typeof update === 'function'
            ? (update as (value: T | undefined) => T | undefined)(previous?.path === path ? previous.data : undefined)
            : update}));
    }

    const current = snapshot?.path === path ? snapshot : undefined;
    return {data: current?.data, error: current?.error, refresh, setData};
}
