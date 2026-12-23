import {useEffect, useId, useLayoutEffect, useRef, useState, type ReactNode} from 'react';
import {resultApi, type Projection, type ResultRow, type ResultSelection} from '../api';
import {Icon} from '../WorkspaceControls';
import {denied, resultProblem} from './session';
import {columnLabel, formatCell} from './values';
import type {ViewProps} from './MessageResult';

export type Cell = NonNullable<ResultSelection['cellId']>;
export type DataProps = {name: string; data: Projection['datasets'][string]; inspect?: (cell: Cell) => void};

export function DataTable({name, data, inspect, columns = data.columns.map(c => c.id), compare}: DataProps & {
    columns?: string[]; compare?: boolean;
}) {
    const [first, ...rest] = columns.map(id => data.columns.find(c => c.id === id)!);
    const bars = compare && rest.every(c => c.format === 'percent2') &&
        data.rows.every(r => rest.every(c => r.cells[c.id] == null || (Number(r.cells[c.id]) >= 0 && Number(r.cells[c.id]) <= 1)));
    function value(row: ResultRow, id: string, formatted: string) {
        if (!inspect || row.cells[id] == null && !row.evidence?.[id]) return formatted;
        return <button type="button" className="result-cell"
            title={row.evidence?.[id] ? '查看依据或引用' : '查看或引用'}
            onClick={() => inspect({dataset: name, row: row.id, column: id})}>{formatted}</button>;
    }
    if (!data.rows.length) return <p className="result-meta">此范围没有可用数据。</p>;
    return <div className="result-table" tabIndex={0} role="region" aria-label={columnLabel(first) + '数据表'}>
        <table>
            <thead><tr><th scope="col">{columnLabel(first)}</th>
                {rest.map(c => <th key={c.id} scope="col">{columnLabel(c)}</th>)}</tr></thead>
            <tbody>{data.rows.map(row => <tr key={row.id}>
                <th scope="row">{value(row, first.id, formatCell(row, first))}</th>
                {rest.map(c => <td key={c.id} className={row.cells[c.id] == null ? 'result-missing' : undefined}>
                    <div className="result-measure">
                        {bars && row.cells[c.id] != null && <span className="result-bar" aria-hidden="true">
                            <i style={{width: Number(row.cells[c.id]) * 100 + '%'}}/>
                        </span>}
                        {value(row, c.id, formatCell(row, c))}
                    </div>
                </td>)}
            </tr>)}</tbody>
        </table>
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

export function Evidence({loaded, canSelect, onSelect, target, close}: Pick<ViewProps, 'loaded' | 'canSelect' | 'onSelect'> &
    {target: Cell | string; close: () => void}) {
    const {projection: p, signal, current, stop} = loaded;
    const [body, setBody] = useState('');
    const [failure, setFailure] = useState('');
    const [retry, increment] = useState(0);
    const cell = typeof target === 'string' ? undefined : target;
    const data = cell && p.datasets[cell.dataset];
    const row = cell && data?.rows.find(r => r.id === cell.row);
    const column = cell && data?.columns.find(c => c.id === cell.column);
    const id = typeof target === 'string' ? target : row?.evidence?.[target.column];
    const evidence = p.evidence.find(e => e.id === id);
    useEffect(() => {
        if (!id || !evidence || !current()) return;
        const local = new AbortController();
        const input = AbortSignal.any([signal, local.signal]);
        setFailure('');
        void resultApi.evidence(p.link, id, input).then(detail => {
            if (input.aborted || !current()) return;
            if (detail.id !== id || typeof detail.text !== 'string' || !detail.text || detail.text.length > 65536) {
                setFailure('此处没有可核对的原文。');
            } else setBody(detail.text);
        }).catch(error => {
            if (input.aborted) return;
            if (denied(error)) stop(resultProblem(error));
            else setFailure(resultProblem(error));
        });
        return () => local.abort();
    }, [id, retry, signal]);
    return <ResultDialog title={column ? columnLabel(column) : evidence?.label || '资料依据'} close={close}>
        {row && column && <p className="result-value">{formatCell(row, column)}</p>}
        {row && column?.kind === 'decimal' && column.format === 'percent2' && !p.hidden &&
            <p className="result-meta">原值 {row.cells[column.id]}</p>}
        {column && evidence && <strong>{evidence.label}</strong>}
        {evidence && (failure ? <p role="status">{failure} <button type="button" onClick={() => increment(n => n + 1)}>重试</button></p>
            : <p className="result-detail">{body || '正在核对依据…'}</p>)}
        {cell && canSelect && row?.cells[cell.column] != null && <button type="button" className="result-primary" onClick={() => {
            if (!current()) return;
            close();
            onSelect({resultId: p.link.resultId, rev: p.link.rev, cellId: cell});
        }}>在对话中引用此项</button>}
    </ResultDialog>;
}
