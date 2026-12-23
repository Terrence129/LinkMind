import * as Plot from '@observablehq/plot';
import {useLayoutEffect, useMemo, useRef, useState, type KeyboardEvent} from 'react';
import type {ResultNode} from '../api';
import type {DataProps} from './Data';
import {columnLabel, formatCell} from './values';
import notices from './NOTICE.txt?url';

type ChartNode = Extract<ResultNode, {kind: 'chart'}>;
const colors = ['var(--ink)', 'var(--result-accent)', 'var(--amber)', 'var(--ok)', 'var(--red)', 'var(--result-violet)'];
const symbols = ['circle', 'square', 'triangle', 'diamond', 'star', 'cross'] as const;
const legend = ['●', '■', '▲', '◆', '★', '✚'];

function seriesOf(node: ChartNode, {columns, rows}: DataProps['data']) {
    const {x, y, y2, group, boundary} = node;
    const dimension = columns.find(c => c.id === x)!;
    const metric = columns.find(c => c.id === y)!;
    const upper = columns.find(c => c.id === y2);
    const groups = group ? [...new Set(rows.map(r => r.cells[group]!))] : [metric.label || metric.id];
    const byDimension = new Map(rows.map(row => [row.cells[x]!, row]));
    const keys = [...byDimension.keys()];
    const numeric = dimension.kind === 'date' ? Date.parse : dimension.kind === 'decimal' ? Number : undefined;
    if (numeric) keys.sort((a, b) => numeric(a) - numeric(b));
    const positions = keys.map((key, i) => numeric ? numeric(key) : i);
    const extent = positions.at(-1)! - positions[0] || 1;
    const coordinates = positions.map(v => (v - positions[0]) / extent * Math.max(1, keys.length - 1));
    const labels = dimension.kind === 'decimal' ? keys.map(key => formatCell(byDimension.get(key)!, dimension)) : keys;
    const phases = boundary ? [...new Set(rows.map(r => r.cells[boundary]!))] : [''];
    const lines = groups.map((label, groupIndex) => {
        const subset = group ? rows.filter(row => row.cells[group] === label) : rows;
        const byKey = new Map(subset.map(r => [r.cells[x], r]));
        if (byKey.size !== subset.length) throw new Error('Ambiguous chart dimension');
        const points = keys.map((key, i) => {
            const row = byKey.get(key);
            const value = row?.cells[y];
            const high = upper && row?.cells[upper.id];
            const available = value != null && (!upper || high != null);
            const phase = boundary && row ? phases.indexOf(row.cells[boundary]!) : 0;
            const reading = row && available ?
                formatCell(row, metric) + (upper ? ' – ' + formatCell(row, upper) : '') : row?.missing?.[y] || (upper && row?.missing?.[upper.id]) || '未披露';
            return {row, key, x: coordinates[i], phase, reading,
                y: available ? Number(value) : NaN, high: available && high != null ? Number(high) : NaN};
        });
        return {label, points, color: colors[groupIndex], symbol: symbols[groupIndex]};
    });
    return {keys: labels, coordinates, metric, dimension, lines, phases, upper};
}

function draw(model: ReturnType<typeof seriesOf>, mark: ChartNode['mark'], width: number, height: number, fontSize: number) {
    const {keys, coordinates, metric, lines, phases} = model;
    const percent = metric.format === 'percent2';
    const format = new Intl.NumberFormat('zh-CN', {style: percent ? 'percent' : 'decimal', maximumSignificantDigits: 4,
        notation: 'compact'});
    const marginLeft = Math.min(width / 3, Math.round(fontSize * 5.5));
    const marginRight = 16;
    const length = Math.max(1, width - marginLeft - marginRight);
    const start = -0.5, end = keys.length - 0.5;
    const pixel = coordinates.map(x => marginLeft + (x - start) / (end - start) * length);
    const ticks: number[] = [];
    const gap = Math.max(56, Math.min(12, Math.max(...keys.map(k => k.length))) * fontSize * 0.7);
    let last = -Infinity;
    for (let i = keys.length - 1; i >= 0; i--) {
        if (i !== keys.length - 1 && last - pixel[i] < gap) continue;
        ticks.push(coordinates[i]);
        last = pixel[i];
    }
    const marks: Plot.Markish[] = [Plot.ruleY([0], {stroke: 'var(--muted)', strokeWidth: 1})];
    const span = Math.min(1, ...coordinates.slice(1).map((x, i) => x - coordinates[i]));
    if (span <= 0) throw new Error('Insufficient coordinate precision');
    for (const [index, line] of lines.entries()) {
        const {points, color, symbol} = line;
        for (let phase = 0; phase < phases.length; phase++) {
            const data = points.map(p => p.phase === phase ? p : {...p, y: NaN, high: NaN});
            const style = {stroke: color, strokeWidth: 2, strokeDasharray: phase ? '5 4' : undefined};
            const fill = {fill: color, fillOpacity: phase ? 0.45 : 0.9};
            if (mark === 'bar') {
                const bar = span * 0.76 / lines.length;
                const bars = data.map(p => ({...p, a: p.x - span * 0.38 + index * bar, b: p.x - span * 0.38 + (index + 1) * bar}));
                const inset = Math.min(1, bar * length / keys.length * 0.1);
                marks.push(Plot.rect(bars, {x1: 'a', x2: 'b', y1: 0, y2: 'y', insetLeft: inset, insetRight: inset,
                    stroke: phase ? color : 'none', strokeWidth: 1, ...fill}));
            } else if (mark === 'rule') {
                marks.push(Plot.ruleY(data.map(p => ({...p, a: p.x - span * 0.39, b: p.x + span * 0.39})),
                    {x1: 'a', x2: 'b', y: 'y', ...style}));
            } else {
                if (mark !== 'dot') {
                    const joined = phase === 0 ? data : data.map((point, i) =>
                        point.phase !== phase && points[i + 1]?.phase === phase ? points[i] : point);
                    if (mark === 'band') marks.push(
                        Plot.area(joined, {x1: 'x', y1: 'y', y2: 'high', fill: color, fillOpacity: 0.13, curve: 'linear'}),
                        Plot.line(joined, {x: 'x', y: 'high', ...style}));
                    marks.push(Plot.line(joined, {x: 'x', y: 'y', curve: 'linear', ...style}));
                }
                if (mark === 'dot' || points.length < 70) marks.push(Plot.dot(data, {x: 'x', y: 'y', r: 3.5,
                    symbol, stroke: color, strokeWidth: 1.5, fill: phase ? 'var(--bg)' : color}));
            }
        }
    }
    if (phases.length > 1) {
        const boundaries = new Set(lines.flatMap(l => l.points.filter((p, i, all) => p.row && i && all[i-1].phase !== p.phase).map(p => p.x)));
        marks.push(Plot.ruleX([...boundaries], {stroke: 'var(--muted)', strokeDasharray: '3 4'}));
    }
    const plot = Plot.plot({width, height, marginLeft, marginRight, marginBottom: 36, marginTop: 16,
        style: {background: 'transparent', color: 'var(--soft)', fontSize: fontSize + 'px', fontFamily: 'inherit'},
        x: {type: 'linear', label: null, domain: [start, end], ticks: ticks.reverse(), tickSize: 0,
            tickFormat: (x: number) => {
                const label = keys[coordinates.indexOf(x)] || '';
                return label.length > 12 ? label.slice(0, 11) + '…' : label;
            }},
        y: {type: 'linear', grid: true, zero: true, nice: true, label: null, ticks: 5, tickSize: 0,
            tickFormat: (y: number) => format.format(y)}, marks});
    return {plot, pixel};
}

export default function Chart({node, data, name, inspect}: DataProps & {node: ChartNode}) {
    const model = useMemo(() => seriesOf(node, data), [node, data]);
    const {keys, lines, metric, phases, upper} = model;
    const figure = useRef<HTMLElement>(null);
    const body = useRef<HTMLDivElement>(null);
    const [positions, setPositions] = useState<number[]>([]);
    const [index, setIndex] = useState<number>();
    const [pinned, pin] = useState(false);
    const [failed, setFailed] = useState(false);
    const selected = Math.min(index ?? keys.length - 1, keys.length - 1);

    useLayoutEffect(() => {
        const element = body.current!;
        let previous = '';
        function render() {
            const width = element.clientWidth, height = element.clientHeight;
            const font = Math.max(12, parseFloat(getComputedStyle(element).fontSize) * 0.84);
            const dimensions = width + '/' + height + '/' + font;
            if (!width || !height || previous === dimensions) return;
            previous = dimensions;
            try {
                const {plot, pixel} = draw(model, node.mark, width, height, font);
                element.replaceChildren(plot);
                setPositions(pixel);
            } catch {
                element.replaceChildren();
                setFailed(true);
            }
        }
        render();
        const observer = new ResizeObserver(render);
        observer.observe(element);
        observer.observe(figure.current!);
        return () => {observer.disconnect(); element.replaceChildren();};
    }, [model, node.mark]);
    function nearest(clientX: number) {
        const x = clientX - body.current!.getBoundingClientRect().left;
        return positions.reduce((best, px, i) => Math.abs(px - x) < Math.abs(positions[best] - x) ? i : best, 0);
    }
    function keydown(event: KeyboardEvent) {
        const actions: Record<string, number> = {ArrowLeft: selected - 1, ArrowDown: selected - 1, ArrowRight: selected + 1,
            ArrowUp: selected + 1, Home: 0, End: keys.length - 1};
        if (event.key === 'Escape') {setIndex(undefined); pin(false);}
        else if (event.key === 'Enter') {
            const point = lines[0].points[selected];
            if (inspect && point.row && Number.isFinite(point.y)) inspect({dataset: name, column: metric.id, row: point.row.id});
        } else if (Object.hasOwn(actions, event.key)) {
            setIndex(Math.max(0, Math.min(actions[event.key], keys.length - 1)));
            pin(true);
        } else return;
        event.preventDefault();
        event.stopPropagation();
    }
    if (failed) return <p role="status">无法绘图，请查看数据表。</p>;
    return <figure ref={figure} className="result-chart">
        <figcaption>{columnLabel(metric)}{upper && ' – ' + columnLabel(upper)}
            {model.dimension.kind === 'decimal' && <span>横轴 {columnLabel(model.dimension)}</span>}
            {phases.length === 2 && <span>{node.mark === 'bar' || node.mark === 'dot' ? <>实心 {phases[0]} · 浅色 {phases[1]}</> : <>实线 {phases[0]} · 虚线 {phases[1]}</>}</span>}
        </figcaption>
        <div role="slider" tabIndex={0} aria-label={columnLabel(model.dimension) + '读数'}
            aria-valuemin={1} aria-valuemax={keys.length} aria-valuenow={selected + 1}
            aria-valuetext={keys[selected] + '，' + lines.map(l => l.label + ' ' + l.points[selected].reading).join('，')}
            onKeyDown={keydown} onPointerMove={e => {if (!pinned && e.pointerType === 'mouse') setIndex(nearest(e.clientX));}}
            onPointerLeave={() => {if (!pinned) setIndex(undefined);}}
            onClick={e => {
                const i = nearest(e.clientX);
                const reset = pinned && i === index;
                pin(!reset);
                setIndex(reset ? undefined : i);
            }}>
            <div className="result-plot" ref={body} aria-hidden="true"/>
            {index != null && <i aria-hidden="true" style={{left: positions[selected]}}/>}
        </div>
        <div className="result-readings">
            <strong>{keys[selected]}</strong>
            {lines.map(({label, points, color}, i) => {
                const point = points[selected];
                return <button type="button" className="result-link" key={i}
                    disabled={!point.row || !Number.isFinite(point.y) || !inspect}
                    onClick={() => point.row && inspect?.({dataset: name, row: point.row.id, column: metric.id})}>
                    <i aria-hidden="true" style={{color}}>{node.mark === 'bar' ? '■' : node.mark === 'rule' ? '━' : legend[i]}</i>
                    {label} {point.reading}
                </button>;
            })}
        </div>
        <a className="sr-only result-licence" href={notices} download="LinkMind-chart-licenses.txt">图形库许可</a>
    </figure>;
}
