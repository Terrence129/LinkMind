import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {ApiError, resultApi, type Command, type CommandReceipt, type Projection, type ResultLink, type ResultSelection} from '../api';
import {validProjection} from './schema';
import {denied, resultProblem, type ResultSession} from './session';
import {ResultView} from './ResultView';
import './results.css';

type Props = {
    link: ResultLink; session: ResultSession; canSelect: boolean; onSelect: (value: ResultSelection) => void;
};
type Pending = Pick<Command, 'commandId' | 'kind'> & {checking: boolean; unknown?: boolean};
type Loaded = {
    projection: Projection; readers: ResultSession['readers']; key: string; signal: AbortSignal;
    current: () => boolean; stop: (reason: string) => void;
};

export default function MessageResult({link, session, canSelect, onSelect}: Props) {
    const root = useRef<HTMLDivElement>(null);
    const [near, setNear] = useState(false);
    const [cancelled, cancel] = useState(false);
    const [loaded, setLoaded] = useState<Loaded>();
    const [failure, setFailure] = useState('');
    const [retry, retryRead] = useState(0);
    const [notice, setNotice] = useState('');
    const [pending, setPending] = useState<Pending>();
    const [hideBase, setHideBase] = useState<string>();
    const [minimum, setMinimum] = useState(0);
    const lock = useRef<Pending | undefined>(undefined);
    const interrupted = useRef<Pending | undefined>(undefined);
    const command = useRef<AbortController | null>(null);
    const stopReading = useRef<Loaded['stop'] | undefined>(undefined);
    const returnFocus = useRef(false);
    const readers = session.readers;
    const key = JSON.stringify([link.turnId, link.messageId, link.messageRevision, link.resultId, link.boundRev, link.rev,
        link.headRev, link.active, link.privacyEpoch, link.rightsEpoch, link.status]);
    const expired = link.status === 'expired' || Date.parse(link.expiresAt) <= Date.now();
    const ready = near && !cancelled && !expired && readers && link.rev >= minimum;
    const current = ready && loaded?.key === key && loaded.readers === readers && loaded.current() ? loaded : undefined;

    useLayoutEffect(() => {
        const element = root.current!;
        const observer = new IntersectionObserver(([entry]) => {
            if (!entry.isIntersecting && !element.contains(document.activeElement)) {
                // Preserve the reading position without retaining the old table or chart.
                element.style.minHeight = element.offsetHeight + 'px';
                setNear(false);
            } else {
                element.style.removeProperty('min-height');
                setNear(true);
            }
        }, {rootMargin: '360px'});
        observer.observe(element);
        return () => observer.disconnect();
    }, []);

    useLayoutEffect(() => {
        if (!ready || !readers) return;
        const controller = new AbortController();
        const {signal} = controller;
        let lease: ReturnType<typeof readers.watch>;
        function stop(reason: string) {
            controller.abort();
            lease?.close();
            setLoaded(undefined);
            setFailure(reason);
        }
        stopReading.current = stop;
        setFailure('');
        const start = performance.now();
        void resultApi.read(link, signal).then(projection => {
            if (signal.aborted) return;
            if (!validProjection(projection, link)) {
                stop('结果版本或数据格式已变化，请重新核对。');
                return;
            }
            lease = readers.watch(projection.link, start, stop);
            if (lease) setLoaded({readers, projection, signal, key, stop,
                current: () => !signal.aborted && !!lease?.valid()});
        }).catch(error => {
            if (!signal.aborted) stop(resultProblem(error));
        });
        return () => {
            stopReading.current = undefined;
            controller.abort();
            lease?.close();
            setLoaded(undefined);
        };
    }, [key, ready, readers, retry]);

    useLayoutEffect(() => {
        if (!session.active) command.current?.abort();
        return () => command.current?.abort();
    }, [session.active]);

    useLayoutEffect(() => {
        if (current && returnFocus.current) {
            returnFocus.current = false;
            root.current?.focus({preventScroll: true});
        }
    }, [current]);

    function track(item?: Pending) {
        lock.current = item;
        setPending(item);
    }

    function settle(item: Pending, receipt?: CommandReceipt, error?: unknown) {
        if (lock.current?.commandId !== item.commandId) return;
        // Focus or another tab can replace the reader while a receipt check is in flight.
        if (denied(error)) stopReading.current?.(resultProblem(error));
        if (item.checking && error instanceof ApiError && error.status === 409) {
            setNotice('原操作尚未确认，请核对回执。');
            track({...item, unknown: true});
            session.revoked();
            return;
        }
        if (error instanceof ApiError && error.status >= 400 && error.status < 500 && ![408, 429].includes(error.status)) {
            setNotice(resultProblem(error));
            track();
            if (denied(error)) session.reload();
            return;
        }
        if (!receipt || receipt.commandId !== item.commandId || receipt.state === 'unknown') {
            setNotice('还没确认操作结果。请核对原回执，避免重复提交。');
            track({...item, checking: true, unknown: true});
            return;
        }
        if (receipt.state === 'running' || receipt.state === 'registered') {
            track({...item, checking: true});
            return;
        }
        const hidden = item.kind === 'hide' && receipt.state === 'succeeded';
        track(hidden ? interrupted.current : undefined);
        if (hidden) {
            interrupted.current = undefined;
            setHideBase(undefined);
        }
        if (receipt.state === 'failed') {
            setNotice('操作未完成，仍为上次确认的结果。');
            return;
        }
        if (receipt.state === 'superseded') setNotice('操作已过时，请核对新版。');
        else if (receipt.state === 'succeeded') {
            setMinimum(previous => Math.max(previous, receipt.rev ?? 0));
            setNotice(({apply: '已应用', end: '已结束模拟', hide: '已更新所有设备的隐藏设置', reveal: '已核对临时显示请求',
                refresh: '刷新检查已完成', save: '已保存研究', deleteResearch: '已删除研究'})[item.kind]);
        } else {
            setNotice('无法确认回执。');
            return;
        }
        returnFocus.current = true;
        if (hidden) session.invalidate();
        else session.revoked();
        if (canSelect && link.active && receipt.state === 'succeeded' && receipt.rev && receipt.rev >= link.rev
                && ['apply', 'refresh'].includes(item.kind)) {
            session.select({resultId: link.resultId, rev: receipt.rev});
        }
    }

    function execute(kind: Command['kind'], baseRef: string, inputs: Command['inputs'] = {}) {
        if (!session.active || (!current?.current() && !(kind === 'hide' && hideBase))) return;
        if (lock.current) {
            if (kind !== 'hide' || lock.current.kind === 'hide') return;
            // Hide immediately. Resume only by receipt ID, never by dispatching the original inputs again.
            interrupted.current = {...lock.current, checking: true};
            command.current?.abort();
        }
        const item = {commandId: crypto.randomUUID(), kind, checking: false};
        track(item);
        setNotice('');
        if (kind === 'hide') {
            setHideBase(baseRef);
            session.conceal();
        }
        const request = command.current = new AbortController();
        void resultApi.command(link, {commandId: item.commandId, expectedRev: link.rev, privacyEpoch: link.privacyEpoch,
            kind, baseRef, inputs}, request.signal)
            .then(receipt => {
                if (command.current === request) settle(item, receipt);
            }, error => {
                if (command.current !== request) return;
                if (request.signal.aborted || !(error instanceof ApiError)) track({...item, checking: true});
                else settle(item, undefined, error);
            });
    }

    useEffect(() => {
        if (!session.active || !pending?.checking || pending.unknown) return;
        const controller = new AbortController();
        const timer = window.setTimeout(async () => {
            try {
                const receipt = await resultApi.status(link, pending.commandId, controller.signal);
                if (!controller.signal.aborted) settle(pending, receipt);
            } catch (error) {
                if (!controller.signal.aborted) settle(pending, undefined, error);
            }
        }, 750);
        return () => {controller.abort(); window.clearTimeout(timer);};
    }, [pending, session.active, key]);

    return <div ref={root} className="message-result" data-protected-result="" tabIndex={-1}>
        <div role="status" className="result-status">{pending && !pending.unknown ?
            (pending.kind === 'refresh' ? '正在检查新数据，仍显示原基准…' : '正在确认操作…') : notice}</div>
        {pending?.unknown && <button type="button" onClick={() => track({...pending, unknown: false})}>核对回执</button>}
        {session.sealed ? <div className="result-meta">已清除显示内容。
            {hideBase && !pending && <button type="button" onClick={() => execute('hide', hideBase)}>重新隐藏</button>}
        </div> : expired ? <p className="result-meta">资料已过期，请重新提供或获取。</p>
            : !session.active ? <div className="result-meta">恢复连接后重新核对结果。</div>
            : !near ? null
            : link.rev < minimum ? <div className="result-meta" role="status">正在等待最新版本。
                <button type="button" onClick={session.reload}>重新核对</button>
            </div> : current ? <ResultView key={key} loaded={current} busy={!!pending} execute={execute}
                canSelect={canSelect} onSelect={onSelect}/>
            : failure ? <div className="result-meta" role="status">{failure}
                <button type="button" onClick={() => {cancel(false); session.reload(); retryRead(n => n + 1);}}>重新核对</button>
            </div> : <div className="result-meta" role="status">正在核对结果和资料权限…
                <button type="button" onClick={() => {cancel(true); setFailure('已停止读取。');}}>停止</button></div>}
    </div>;
}

export type ViewProps = Pick<Props, 'canSelect' | 'onSelect'> & {
    loaded: Loaded; busy: boolean; execute: (kind: Command['kind'], baseRef: string, inputs?: Command['inputs']) => void;
};
