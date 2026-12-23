import {useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode} from 'react';
import {resultApi, type Projection, type ResultDetail, type ResultRow, type ResultSelection} from '../api';
import {Icon} from '../WorkspaceControls';
import {denied, resultProblem} from './session';
import {columnLabel, formatCell} from './values';
import type {ViewProps} from './MessageResult';

export type Cell = NonNullable<ResultSelection['cellId']>;
export type DataProps = {name: string; data: Projection['datasets'][string]; inspect?: (cell: Cell) => void};

export function DataTable({name, data, inspect, columns = data.columns.map(c => c.id), compare, keyValue}: DataProps & {
    columns?: string[]; compare?: boolean; keyValue?: boolean;
}) {
    const [first, ...rest] = columns.map(id => data.columns.find(c => c.id === id)!);
    const [list, showList] = useState<boolean>();
    const [page, setPage] = useState<number>();
    const cell = data.currentCell;
    const isCurrent = (row: ResultRow, column: string) => cell?.row === row.id && cell.column === column || undefined;
    const length = data.rows.length;
    const size = 50;
    const currentPage = cell ? Math.floor(data.rows.findIndex(r => r.id === cell.row) / size) : 0;
    const start = Math.min(page ?? currentPage, Math.max(0, Math.ceil(length / size) - 1)) * size;
    const rows = data.rows.slice(start, start + size);
    const narrative = keyValue || rest.some(c => c.kind === 'text' && data.rows.some(r => (r.cells[c.id]?.length ?? 0) > 42));
    const asList = list ?? narrative;
    const bars = compare && rest.every(c => c.format === 'percent2') &&
        data.rows.every(r => rest.every(c => r.cells[c.id] == null || (Number(r.cells[c.id]) >= 0 && Number(r.cells[c.id]) <= 1)));
    function value(row: ResultRow, id: string, formatted: string) {
        const content = isCurrent(row, id) ? <><span className="sr-only">当前基准格 </span>{formatted}</> : formatted;
        if (!inspect || row.cells[id] == null && !row.evidence?.[id]) return content;
        return <button type="button" className="result-cell"
            title={row.evidence?.[id] ? '查看依据或引用' : '查看或引用'}
            onClick={() => inspect({dataset: name, row: row.id, column: id})}>{content}</button>;
    }
    if (!data.rows.length) return <p className="result-meta">此范围没有可用数据。</p>;
    const navigation = (narrative || columns.length > 3 || length > size) &&
        <div className="result-page">
            {(narrative || columns.length > 3) && <button type="button" className="result-link" onClick={() => showList(!asList)}>
                {asList ? '切换为表格' : '逐项阅读'}
            </button>}
            {length > size && <>
                <span role="status" className="result-meta">{start + 1}–{start + rows.length} / {length}</span>
                <button type="button" aria-label="上一页" disabled={!start} onClick={() => setPage(start / size - 1)}>‹</button>
                <button type="button" aria-label="下一页" disabled={start + size >= length} onClick={() => setPage(start / size + 1)}>›</button>
            </>}
        </div>;
    if (asList) return <div>{navigation}
        <dl className="result-list" aria-label={columnLabel(first)}>
            {rows.map(row => <div key={row.id}>
                <dt aria-current={isCurrent(row, first.id)}>{value(row, first.id, formatCell(row, first))}</dt>
                {rest.map(c => <dd key={c.id} aria-current={isCurrent(row, c.id)}>
                    <span>{columnLabel(c)}</span>
                    <div className={row.cells[c.id] == null ? 'result-missing' : undefined}>
                        {value(row, c.id, formatCell(row, c))}
                    </div>
                </dd>)}
            </div>)}
        </dl>
    </div>;
    return <div>{navigation}
        <div className="result-table" key={start} tabIndex={0} role="region" aria-label={columnLabel(first) + '数据表'}>
            <table>
                <thead><tr><th scope="col">{columnLabel(first)}</th>
                    {rest.map(c => <th key={c.id} scope="col">{columnLabel(c)}</th>)}</tr></thead>
                <tbody>{rows.map(row => <tr key={row.id}>
                    <th scope="row" aria-current={isCurrent(row, first.id)}>{value(row, first.id, formatCell(row, first))}</th>
                    {rest.map(c => <td key={c.id} aria-current={isCurrent(row, c.id)} className={row.cells[c.id] == null ? 'result-missing' :
                        c.kind === 'text' ? 'result-text' : undefined}>
                        <div className="result-measure">
                            {bars && row.cells[c.id] != null && <span className="result-bar" aria-hidden="true">
                                <i style={{width: Number(row.cells[c.id]) * 100 + '%'}}/>
                            </span>}
                            {value(row, c.id, formatCell(row, c))}
                        </div>
                    </td>)}
                </tr>)}</tbody>
            </table>
        </div>
    </div>;
}

export function ResultDialog({title, close, children}: {title: string; close: () => void; children: ReactNode}) {
    const ref = useRef<HTMLDialogElement>(null);
    const id = useId();
    useLayoutEffect(() => {
        const dialog = ref.current!;
        dialog.showModal();
        return () => dialog.close();
    }, []);
    return <dialog className="result-dialog" ref={ref} aria-labelledby={id} data-protected-result=""
        onCancel={e => {e.preventDefault(); close();}} onClick={e => {if (e.target === ref.current) close();}}>
        <div>
            <header><strong id={id}>{title}</strong>
                <button type="button" className="icon-button" aria-label="关闭" onClick={close}><Icon name="close"/></button>
            </header>
            {children}
        </div>
    </dialog>;
}

function validDetail(detail: ResultDetail, id: string) {
    if (!detail || detail.id !== id || typeof detail.text !== 'string' || !detail.text.trim() || detail.text.length > 16384) return false;
    if (!detail.breakdown) return true;
    const {title, rows} = detail.breakdown;
    const field = (s: string) => typeof s === 'string' && s.length <= 512 && !!s.trim();
    if (!field(title) || !Array.isArray(rows) || !rows.length || rows.length > 32) return false;
    let length = detail.text.length + title.length;
    for (const row of rows) {
        if (!row || !field(row.label) || !field(row.text)) return false;
        length += row.label.length + row.text.length;
    }
    return length <= 16384;
}

export function Evidence({loaded, canSelect, onSelect, target, close}: Pick<ViewProps, 'loaded' | 'canSelect' | 'onSelect'> &
    {target: Cell | string; close: () => void}) {
    const {projection: p, signal, current, stop} = loaded;
    const [body, setBody] = useState<ResultDetail>();
    const [failure, setFailure] = useState('');
    const [retry, increment] = useState(0);
    const cell = typeof target === 'string' ? undefined : target;
    const data = cell && p.datasets[cell.dataset];
    const row = cell && data?.rows.find(r => r.id === cell.row);
    const column = cell && data?.columns.find(c => c.id === cell.column);
    const id = typeof target === 'string' ? target : row?.evidence?.[target.column];
    const evidence = p.evidence.find(e => e.id === id);
    const detail = body?.id === id ? body : undefined;
    const breakdown = !p.hidden && detail?.breakdown;
    useEffect(() => {
        if (!id || !evidence || !current()) return;
        const local = new AbortController();
        const input = AbortSignal.any([signal, local.signal]);
        setBody(undefined);
        setFailure('');
        void resultApi.evidence(p.link, id, input).then(detail => {
            if (input.aborted || !current()) return;
            if (validDetail(detail, id)) setBody(detail);
            else setFailure('此处没有可核对的原文。');
        }).catch(error => {
            if (input.aborted) return;
            if (denied(error)) stop(resultProblem(error));
            else setFailure(resultProblem(error));
        });
        return () => local.abort();
    }, [id, retry, signal]);
    return <ResultDialog title={column ? columnLabel(column) : evidence?.label || '资料依据'} close={close}>
        {row && column && <p className="result-value">{formatCell(row, column)}</p>}
        {row && column && !p.hidden && !evidence && data?.columns[0].kind === 'date' &&
            <dl className="result-list">{data.columns.filter(c => c.id !== column.id).map(c =>
                <div key={c.id}><dt>{columnLabel(c)}</dt><dd className="result-sibling">{formatCell(row, c)}</dd></div>
            )}</dl>}
        {row && column?.kind === 'decimal' && column.format === 'percent2' && !p.hidden &&
            <p className="result-meta">原值 {row.cells[column.id]}</p>}
        {column && evidence && <strong>{evidence.label}</strong>}
        {evidence && (failure ? <p role="status">{failure} <button type="button" onClick={() => increment(n => n + 1)}>重试</button></p>
            : <p className="result-detail">{detail?.text || '正在核对依据…'}</p>)}
        {evidence && !failure && breakdown && <details className="result-breakdown" key={id}>
            <summary>{breakdown.title}</summary>
            <dl className="result-list">
                {breakdown.rows.map((entry, i) => <div key={i}>
                    <dt>{entry.label}</dt><dd>{entry.text}</dd>
                </div>)}
            </dl>
        </details>}
        {cell && canSelect && row?.cells[cell.column] != null && <button type="button" className="result-primary" onClick={() => {
            if (!current()) return;
            close();
            onSelect({resultId: p.link.resultId, rev: p.link.rev, cellId: cell});
        }}>在对话中引用此项</button>}
    </ResultDialog>;
}
