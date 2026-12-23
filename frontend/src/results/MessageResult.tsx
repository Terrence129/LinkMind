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
    const lock = useRef(false);
    const command = useRef<AbortController | null>(null);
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

    function settle(item: Pending, receipt?: CommandReceipt, error?: unknown) {
        if (error instanceof ApiError && error.status >= 400 && error.status < 500 && ![408, 429].includes(error.status)) {
            setNotice(resultProblem(error));
            lock.current = false;
            setPending(undefined);
            if (denied(error)) {
                loaded?.stop(resultProblem(error));
                session.reload();
            }
            return;
        }
        if (!receipt || receipt.commandId !== item.commandId || receipt.state === 'unknown') {
            setNotice('还没确认操作结果。请核对原回执，避免重复提交。');
            setPending({...item, checking: true, unknown: true});
            return;
        }
        if (receipt.state === 'running' || receipt.state === 'registered') {
            setPending({...item, checking: true});
            return;
        }
        setPending(undefined);
        lock.current = false;
        if (receipt.state === 'failed') {
            setNotice('操作未完成，仍为上次确认的结果。');
            return;
        }
        if (receipt.state === 'superseded') setNotice('操作已过时，请核对新版。');
        else if (receipt.state === 'succeeded') {
            setHideBase(undefined);
            setMinimum(receipt.rev ?? 0);
            setNotice(({apply: '已应用', end: '已结束模拟', hide: '已更新所有设备的隐藏设置', reveal: '已在本设备临时显示',
                refresh: '刷新检查已完成', save: '已保存研究', deleteResearch: '已删除研究'})[item.kind]);
        } else {
            setNotice('无法确认回执。');
            return;
        }
        returnFocus.current = true;
        session.invalidate();
        if (canSelect && receipt.state === 'succeeded' && receipt.rev && ['apply', 'refresh'].includes(item.kind)) {
            session.select({resultId: link.resultId, rev: receipt.rev});
        }
    }

    function execute(kind: Command['kind'], baseRef: string, inputs: Command['inputs'] = {}) {
        if (lock.current || !session.active || (!current?.current() && !(kind === 'hide' && hideBase))) return;
        lock.current = true;
        const item = {commandId: crypto.randomUUID(), kind, checking: false};
        setPending(item);
        setNotice('');
        if (kind === 'hide') {
            setHideBase(baseRef);
            session.conceal();
        }
        const request = command.current = new AbortController();
        void resultApi.command(link, {commandId: item.commandId, expectedRev: link.rev, privacyEpoch: link.privacyEpoch,
            kind, baseRef, inputs}, request.signal)
            .then(receipt => settle(item, receipt), error => {
                if (request.signal.aborted || !(error instanceof ApiError)) setPending({...item, checking: true});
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
        {pending?.unknown && <button type="button" onClick={() => setPending({...pending, unknown: false})}>核对回执</button>}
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
