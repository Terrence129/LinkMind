import {Component, lazy, Suspense, useEffect, useMemo, useRef, useState, type KeyboardEvent, type ReactNode} from 'react';
import {resultApi, type Command, type Projection, type ResultNode} from '../api';
import {ResultMarkdown} from '../MessageMarkdown';
import {Icon} from '../WorkspaceControls';
import {DataTable, Evidence, ResultDialog, type Cell} from './Data';
import type {ViewProps} from './MessageResult';
import {Outputs} from './Outputs';
import {Parameter, readParameter} from './Parameters';
import {checkedPlan, controlsOf, uuid, validProjection} from './schema';
import {denied, resultProblem} from './session';

const Chart = lazy(() => import('./Chart'));

class ChartBoundary extends Component<{children: ReactNode}, {error: boolean}> {
    state = {error: false};
    static getDerivedStateFromError() {return {error: true};}
    render() {
        return this.state.error ? <p role="status">图形暂不可用，请查阅下方数据表。</p> : this.props.children;
    }
}

type Changes = Record<string, string>;

function usePreview({projection, signal, current, stop}: ViewProps['loaded']) {
    const [preview, set] = useState<Projection>();
    const [failure, fail] = useState('');
    const sequence = useRef(0);
    const queued = useRef<Changes | undefined>(undefined);
    const flight = useRef<AbortController | undefined>(undefined);
    const timer = useRef<number | undefined>(undefined);

    function discard() {
        sequence.current++;
        window.clearTimeout(timer.current);
        queued.current = undefined;
        flight.current?.abort();
        set(undefined);
        fail('');
    }
    useEffect(() => () => {
        window.clearTimeout(timer.current);
        flight.current?.abort();
    }, []);

    async function send() {
        const inputs = queued.current;
        if (!inputs || !current() || flight.current) return;
        queued.current = undefined;
        const requestSeq = sequence.current;
        const controller = flight.current = new AbortController();
        const link = projection.link;
        try {
            const result = await resultApi.preview(link, {requestSeq, baseRef: projection.baseRef,
                expectedRev: link.rev, privacyEpoch: link.privacyEpoch, inputs},
                AbortSignal.any([signal, controller.signal]));
            if (controller.signal.aborted || !current() || requestSeq !== sequence.current) return;
            const next = result.projection;
            if (next.hidden && !projection.hidden) {
                stop('显示权限已变化，请重新核对。');
                return;
            }
            if (result.requestSeq !== requestSeq || !validProjection(next, link) || next.baseRef !== projection.baseRef
                || next.hidden !== projection.hidden || next.asOf !== projection.asOf) {
                fail('预览与当前版本不一致，仍显示已确认值。');
                return;
            }
            set(next);
        } catch (error) {
            if (!controller.signal.aborted && current() && sequence.current === requestSeq) {
                if (denied(error)) stop(resultProblem(error));
                else fail(resultProblem(error));
            }
        } finally {
            flight.current = undefined;
            if (queued.current && current()) void send();
        }
    }

    function request(inputs?: Changes) {
        sequence.current++;
        queued.current = inputs;
        set(undefined);
        fail('');
        window.clearTimeout(timer.current);
        if (inputs) timer.current = window.setTimeout(send, 60);
    }
    return {preview, failure, discard, request};
}

const states = {base: '基准', scenario: '模拟', ended: '模拟已结束', expired: '已过期'};

export function ResultView({loaded, busy, canSelect, onSelect, execute}: ViewProps) {
    const base = loaded.projection;
    const {link} = base;
    // An archive has its own identity and CAS revision. Neither comes from link.headRev.
    const archive = base.research;
    const research = archive && uuid(archive.researchId) && Number.isSafeInteger(archive.expectedHead) && archive.expectedHead >= 0 ?
        {researchId: archive.researchId, expectedHead: String(archive.expectedHead)} : undefined;
    const [draft, setDraft] = useState<Changes>({});
    const [target, inspect] = useState<Cell | string>();
    const [dialog, show] = useState<Command['kind']>();
    const preview = usePreview(loaded);
    const view = preview.preview ?? base;
    const plan = useMemo(() => view !== base && base.plan ?
        checkedPlan({...view, plan: base.plan}) ?? checkedPlan(view) : checkedPlan(view), [base, view]);
    const controls = useMemo(() => controlsOf(base), [base]);
    const actions = controls.filter(c => c.kind === 'action' && c.enabled &&
        (c.id === 'hide' || link.active && (base.schemaVersion === 1 || c.id === 'end')));
    const allows = (id: Command['kind']) => actions.some(c => c.id === id);
    const params = controls.filter(c => c.kind !== 'action');
    const editable = base.schemaVersion === 1 && link.active && allows('apply');
    const dirty = !!Object.keys(draft).length;
    const select = !dirty && !busy ? inspect : undefined;
    const editor = useRef<HTMLDivElement>(null);

    function collect(values: Changes) {
        const changes: Changes = {};
        for (const [key, text] of Object.entries(values)) {
            const control = params.find(c => c.id === key && c.enabled);
            if (!control) return;
            const value = readParameter(control, text);
            if (value == null) return;
            changes[key] = value;
        }
        return changes;
    }
    const inputs = dirty && collect(draft);
    function change(id: string, text: string) {
        const values = {...draft, [id]: text};
        setDraft(values);
        preview.request(collect(values));
    }
    function discard() {
        preview.discard();
        setDraft({});
        editor.current?.focus({preventScroll: true});
    }
    function commit(kind: Command['kind'], values?: Changes) {
        if (!allows(kind) || (busy && kind !== 'hide') || !loaded.current()) return;
        show(undefined);
        preview.discard();
        setDraft({});
        execute(kind, base.baseRef, values);
    }
    function keydown(event: KeyboardEvent<HTMLDivElement>) {
        if (!dirty || event.nativeEvent.isComposing) return;
        if (event.key === 'Escape') {
            event.preventDefault();
            discard();
        } else if (event.key === 'Enter' && event.target instanceof HTMLInputElement && inputs && !preview.failure) {
            event.preventDefault();
            if (!event.repeat) commit('apply', inputs);
        }
    }

    const nodes = new Map(plan?.nodes.map(node => [node.id, node]));
    // Narrow the chart and its equivalent table together, preserving original cell IDs and full exports.
    const [since, setSince] = useState('');
    const root = plan && nodes.get(plan.root);
    const timeline = root?.kind === 'chart' && !root.group && !root.boundary &&
        view.datasets[root.dataset].columns.some(c => c.id === root.x && c.kind === 'date') ? root : undefined;
    const dates = timeline ? view.datasets[timeline.dataset].rows.map(r => r.cells[timeline.x]!).sort() : [];
    const start = dates.includes(since) ? since : '';
    const displayed = useMemo(() => {
        if (!timeline || !start) return view.datasets;
        const data = view.datasets[timeline.dataset];
        const rows = data.rows.filter(r => r.cells[timeline.x]! >= start);
        return {...view.datasets, [timeline.dataset]: {...data, rows}};
    }, [timeline, start, view.datasets]);
    const presented = new Set<string>();
    const rendered = new Set<string>();
    function parameter(id: string) {
        const control = params.find(c => c.id === id);
        if (!control || !editable) return null;
        rendered.add(id);
        return <Parameter key={id} control={control} draft={draft[id]} change={text => change(id, text)} locked={busy}/>;
    }
    function render(n: ResultNode): ReactNode {
        switch (n.kind) {
            case 'stack': case 'row': case 'disclosure': {
                const children = n.children.map(id => render(nodes.get(id)!)).filter(Boolean);
                if (!children.length) return null;
                if (n.kind === 'disclosure') return <details key={n.id}>
                    <summary>{n.children.every(id => nodes.get(id) && 'param' in nodes.get(id)!) ? '调整其他假设' : '查看详细比较'}</summary><div className="result-stack">{children}</div>
                </details>;
                return <div key={n.id} className={'result-' + n.kind}>{children}</div>;
            }
            case 'compare': case 'table': case 'keyValue': {
                const data = view.datasets[n.dataset];
                if (n.columns.length + 1 === data.columns.length) presented.add(n.dataset);
                return <DataTable key={n.id} name={n.dataset} data={data} columns={[n.label, ...n.columns]}
                    compare={n.kind === 'compare'} keyValue={n.kind === 'keyValue'} inspect={select}/>;
            }
            case 'chart': {
                const data = displayed[n.dataset];
                return <ChartBoundary key={n.id + start}><Suspense fallback={<p className="result-meta">正在绘图，数据表已可用。</p>}>
                    <Chart node={n} name={n.dataset} data={data} inspect={select}/>
                </Suspense></ChartBoundary>;
            }
            case 'number': case 'range': case 'select': case 'dateWindow': return parameter(n.param);
            // These slots are pinned outside collapsible layouts so exit and provenance stay reachable.
            case 'summary': case 'action': case 'evidence': return null;
        }
    }
    const body = plan && render(nodes.get(plan.root)!);
    const tables = Object.entries(displayed).filter(([id]) => !presented.has(id))
        .map(([id, data]) => <DataTable key={id} name={id} data={data} inspect={select}/>);
    const time = new Date(view.asOf);
    const date = time.toLocaleString('zh-CN', {year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit',
        minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZoneName: 'shortOffset'});

    return <div className="result-stack" tabIndex={-1} ref={editor} onKeyDown={keydown}>
        <header>
            <div className="result-summary"><ResultMarkdown text={view.summaryMarkdown}/></div>
            <div className="result-meta">
                <strong>{preview.preview ? '预览 · 未应用' : states[link.status]}</strong>
                <span>第 {link.rev} 版{!link.active && ' · 历史'}</span>
                <time dateTime={view.asOf}>{date}</time>
                <span>{view.freshness}</span>
                {view.hidden && <span><Icon name="eyeOff"/> 金额已隐藏</span>}
            </div>
        </header>
        {view.plan && !plan && <div className="result-meta">当前图示不可用，已保留原数据。</div>}
        {dates.length > 2 && <label className="result-meta">图表期间
            <select value={start} onChange={e => setSince(e.target.value)}>
                <option value="">全部 {dates.length} 期</option>
                {dates.slice(1, -1).map((date, i) => <option key={date} value={date}>
                    近 {dates.length - i - 1} 期 · 自 {date}
                </option>)}
            </select>
            <span>{start || dates[0]} 至 {dates.at(-1)}</span>
        </label>}
        {body}
        {!!tables.length && (plan && body ? <details><summary>查看数据表</summary>{tables}</details> : tables)}
        {editable && params.filter(c => !rendered.has(c.id)).map(c => parameter(c.id))}
        {dirty && !preview.preview && <div className={preview.failure ? 'result-error' : 'result-meta'} role="status">
            {!inputs ? '请核对输入，仍显示已确认值。' : preview.failure ?
                <>{preview.failure} 仍显示已确认值。 <button type="button" onClick={() => preview.request(inputs)}>重试预览</button></> :
                '正在试算，仍显示已确认值…'}
        </div>}
        {(editable && params.length > 0 || allows('end')) && <div className="result-actions">
            {editable && params.length > 0 && <button className="result-primary" type="button"
                disabled={busy || !inputs || !!preview.failure} onClick={() => inputs && commit('apply', inputs)}>应用</button>}
            {dirty && <button type="button" onClick={discard}>丢弃预览</button>}
            {allows('end') && <button type="button" disabled={busy} onClick={() => commit('end')}>结束模拟</button>}
        </div>}
        <div className="result-foot">
            {(view.sourceLabels.length > 0 || view.evidence.length > 0) && <details>
                <summary>查看口径与来源</summary>
                <div className="result-meta">{view.sourceLabels.join('、')}</div>
                {!dirty && view.evidence.map(e => <button type="button" key={e.id} disabled={busy}
                    onClick={() => inspect(e.id)}>{e.label}</button>)}
            </details>}
            <div className="result-actions">
                {allows('hide') && <button type="button" className="result-link"
                    title="其他设备将在下次核对权限时清除临时显示的金额"
                    onClick={() => commit('hide')}><Icon name="eyeOff"/>
                    {view.hidden ? '在所有设备隐藏金额' : '隐藏金额'}
                </button>}
                {!dirty && !busy && <>
                    {allows('reveal') && view.hidden && <button type="button" className="result-link"
                        onClick={() => commit('reveal')}><Icon name="eye"/>临时显示</button>}
                    {allows('refresh') && <button type="button" className="result-link" onClick={() =>
                        link.status === 'scenario' ? show('refresh') : commit('refresh')}>刷新</button>}
                    {allows('save') && <button type="button" className="result-link" onClick={() => show('save')}>保存研究</button>}
                    {allows('deleteResearch') && <button type="button" className="result-link" onClick={() => show('deleteResearch')}>删除研究</button>}
                    {canSelect && <button type="button" className="icon-button" title="引用此版" aria-label="引用此版"
                        onClick={() => {if (loaded.current()) onSelect({resultId: link.resultId, rev: link.rev});}}><Icon name="quote"/></button>}
                    <Outputs loaded={loaded}/>
                </>}
            </div>
        </div>
        {target && <Evidence target={target} loaded={loaded} canSelect={canSelect} onSelect={onSelect} close={() => inspect(undefined)}/>}
        {dialog === 'refresh' && <ResultDialog title="刷新后如何处理模拟？" close={() => show(undefined)}>
            <p>仅当取得完整的新数据时才会切换基准。</p>
            <div className="result-stack">
                <button type="button" onClick={() => commit('refresh', {scenarioPolicy: 'keep'})}>仅查看新快照，保留原模拟</button>
                <button type="button" onClick={() => commit('refresh', {scenarioPolicy: 'end'})}>结束模拟并刷新</button>
                <button type="button" onClick={() => commit('refresh', {scenarioPolicy: 'reapply'})}>在新基准上重新模拟</button>
            </div>
        </ResultDialog>}
        {(dialog === 'save' || dialog === 'deleteResearch') && <ResultDialog
            title={dialog === 'save' ? '保存研究' : '删除研究'} close={() => show(undefined)}>
            <p>{dialog === 'save' ? '确认保留本版获准的研究记录。保存不会开启跟进。' :
                '删除后将停止依赖此档案的跟进，已交付的副本无法收回。'}</p>
            {research ? <button type="button" onClick={() => commit(dialog, research)}>
                {dialog === 'save' ? '确认保存' : '确认删除'}</button> : <p role="status">此结果缺少已核对的研究档案版本，请在原对话中确认档案。</p>}
        </ResultDialog>}
    </div>;
}
