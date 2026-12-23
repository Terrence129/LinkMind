import type {Projection, ResultColumn, ResultControl, ResultDataset, ResultLink, ResultNode, ResultPlan} from '../api';
import {decimal, numberDomain} from './values';

export const uuid = (value: unknown): value is string =>
    typeof value === 'string' && /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(value);
const id = (value: unknown): value is string => typeof value === 'string' &&
    /^[a-zA-Z][a-zA-Z0-9_-]{0,63}$/.test(value) && !(value in Object.prototype) && value !== 'prototype';
const instant = (value: string) => typeof value === 'string' && /T.*(?:Z|[+-]\d\d:\d\d)$/.test(value) && Number.isFinite(Date.parse(value));
const text = (s: unknown, max = 512) => typeof s === 'string' && s.length > 0 && s.length <= max;
const plain = (o: object) => !!o && Object.getPrototypeOf(o) === Object.prototype;
const only = (o: object, keys: string[]) => plain(o) && Object.keys(o).every(k => keys.includes(k));
const unique = (ids: string[]) => ids.every(id) && new Set(ids).size === ids.length;
const size = (data: unknown) => new TextEncoder().encode(JSON.stringify(data)).length;
const actions = ['apply', 'end', 'hide', 'reveal', 'refresh', 'save', 'deleteResearch'];

export function validLink(link: ResultLink) {
    return !!link && uuid(link.resultId) && uuid(link.turnId) && uuid(link.messageId) && text(link.messageRevision, 64) && /^[a-f\d]{64}$/.test(link.messageRevision)
        && [link.boundRev, link.rev, link.headRev, link.privacyEpoch].every(Number.isSafeInteger)
        && link.boundRev > 0 && link.rev >= link.boundRev && link.headRev >= link.rev && link.privacyEpoch >= 0
        && typeof link.active === 'boolean' && (!link.active || link.headRev === link.rev)
        && ['base', 'scenario', 'ended', 'expired'].includes(link.status) && text(link.rightsEpoch, 128)
        && instant(link.validUntil) && instant(link.expiresAt);
}

export function sameLink(a: ResultLink, b: ResultLink) {
    return a.resultId === b.resultId && a.turnId === b.turnId && a.messageId === b.messageId
        && a.messageRevision === b.messageRevision && a.boundRev === b.boundRev && a.rev === b.rev
        && a.headRev === b.headRev && a.active === b.active && a.status === b.status
        && a.privacyEpoch === b.privacyEpoch && a.rightsEpoch === b.rightsEpoch;
}

function validColumn(c: ResultColumn) {
    if (!only(c, ['id', 'kind', 'label', 'format', 'unit', 'basis']) ||
        [c.label, c.unit, c.basis].some(v => v != null && !text(v, 128))) return false;
    return c.kind === 'decimal' ? ['percent2', 'decimal'].includes(c.format)
        : (c.kind === 'text' || c.kind === 'date') && c.format === c.kind;
}

function validControl(c: ResultControl) {
    if (!only(c, ['id', 'kind', 'enabled', 'label', 'unit', 'value', 'min', 'max', 'step', 'choices', 'reason']) ||
        typeof c.enabled !== 'boolean' || [c.label, c.unit, c.value, c.min, c.max, c.step, c.reason].some(v => v != null && !text(v))) return false;
    if (c.kind === 'action') return actions.includes(c.id) &&
        [c.value, c.min, c.max, c.step, c.choices].every(v => v == null);
    if (!['number', 'range', 'select', 'dateWindow'].includes(c.kind) || actions.includes(c.id)) return false;
    if (c.kind === 'number' || c.kind === 'range') {
        return !!c.unit && c.choices == null && (!c.enabled || !!numberDomain(c));
    }
    if (c.min != null || c.max != null || c.step != null) return false;
    if (!c.enabled && !c.choices) return true;
    return Array.isArray(c.choices) && !!c.choices.length && c.choices.every(s => text(s)) &&
        new Set(c.choices).size === c.choices.length && (c.value == null || c.choices.includes(c.value));
}

function validCurrentCell({currentCell: cell, rows, columns}: ResultDataset) {
    if (cell === undefined) return true;
    return only(cell, ['row', 'column']) && id(cell.row) && id(cell.column)
        && columns.some(c => c.id === cell.column)
        && rows.some(r => r.id === cell.row && r.cells[cell.column] != null);
}

// Data is validated independently. A bad presentation proposal must not take away
// the trusted summary, tables, or the host's way to end a scenario.
export function validProjection(p: Projection, link: ResultLink) {
    if (!p || !Number.isSafeInteger(p.schemaVersion) || !validLink(p.link) || !sameLink(p.link, link) || !uuid(p.baseRef) || !instant(p.asOf) ||
        typeof p.hidden !== 'boolean' || !text(p.summaryMarkdown, 65536) || !text(p.freshness) ||
        !Array.isArray(p.sourceLabels) || !p.sourceLabels.every(label => text(label))
        || !Array.isArray(p.controls) || !unique(p.controls.map(c => c.id))
        || !Array.isArray(p.evidence) || !unique(p.evidence.map(e => e.id)) || !p.evidence.every(e => text(e.label))
        || !plain(p.datasets) || size(p) > 256 * 1024) return false;
    if (p.hidden && p.controls.some(c => ['number', 'range'].includes(c.kind) &&
        (c.unit !== 'ratio' || [c.min, c.max, c.step, c.value].some(v => v != null &&
            (!decimal(v) || (v.split('.')[1]?.length ?? 0) > 4))))) return false;
    const evidence = new Set(p.evidence.map(e => e.id));
    return Object.entries(p.datasets).every(([key, d]) => id(key) && only(d, ['columns', 'rows', 'currentCell'])
        && Array.isArray(d.columns) && d.columns.length > 0 && unique(d.columns.map(c => c.id)) && d.columns.every(validColumn)
        && d.columns.every(c => c.kind !== 'decimal' || (!!c.unit && (!p.hidden || c.format === 'percent2' && c.unit === 'ratio')))
        && Array.isArray(d.rows) && unique(d.rows.map(r => r.id)) && d.rows.every(r => {
            if (!only(r, ['id', 'cells', 'missing', 'evidence']) || !plain(r.cells)) return false;
            const columns = d.columns.map(c => c.id);
            if (![r.cells, r.missing, r.evidence].every(m => m == null || only(m, columns))) return false;
            return d.columns.every(c => {
                const v = r.cells[c.id], reason = r.missing?.[c.id], source = r.evidence?.[c.id];
                if (source != null && !evidence.has(source)) return false;
                if (v == null) return text(reason, 16384);
                if (reason != null || !text(v, 16384)) return false;
                if (c.kind === 'date') return /^\d{4}-\d\d-\d\d$/.test(v) && Number.isFinite(Date.parse(v))
                    && new Date(v).toISOString().slice(0, 10) === v;
                return c.kind !== 'decimal' || (decimal(v) && (!p.hidden || (v.split('.')[1]?.length ?? 0) <= 4));
            });
        }) && validCurrentCell(d));
}

export function controlsOf(p: Projection) {
    return p.controls.filter(validControl);
}

function validMark(n: Extract<ResultNode, {kind: 'chart'}>, data: Projection['datasets'][string]) {
    if (!['line', 'bar', 'dot', 'band', 'rule'].includes(n.mark) || !data.rows.length || data.rows.length > 2000) return false;
    const column = (key?: string) => data.columns.find(c => c.id === key);
    const y = column(n.y), y2 = column(n.y2);
    if (!column(n.x) || y?.kind !== 'decimal' || n.x === n.y || (n.mark === 'band') !== (n.y2 !== undefined)) return false;
    if (n.y2 !== undefined && (!y2 || n.x === n.y2 || n.y === n.y2 || y2.kind !== 'decimal' || y2.unit !== y.unit || y2.format !== y.format || y2.basis !== y.basis)) return false;
    for (const field of [n.group, n.boundary]) {
        if (field !== undefined && (column(field)?.kind !== 'text' || data.rows.some(r => r.cells[field] == null))) return false;
    }
    if (n.boundary && new Set(data.rows.map(r => r.cells[n.boundary!])).size > 2) return false;
    if (n.y2 && data.rows.some(r => r.cells[n.y] != null && r.cells[n.y2!] != null && Number(r.cells[n.y]) > Number(r.cells[n.y2!]))) return false;
    return data.rows.every(r => r.cells[n.x] != null)
        && data.rows.some(r => r.cells[n.y] != null && (!n.y2 || r.cells[n.y2] != null));
}

export function checkedPlan(p: Projection): ResultPlan | undefined {
    const plan = p.plan;
    if (p.schemaVersion !== 1 || !plan || plan.version !== 1 || plan.rev !== p.link.rev || plan.resultId !== p.link.resultId
        || !only(plan, ['version', 'resultId', 'rev', 'root', 'nodes']) || !Array.isArray(plan.nodes)
        || !plan.nodes.length || plan.nodes.length > 40 || size(plan) > 32768
        || !plan.nodes.every(n => n && plain(n)) || !unique(plan.nodes.map(n => n.id))) return;
    const nodes = new Map(plan.nodes.map(n => [n.id, n]));
    const enabled = (kind: string, name: string) => p.link.active &&
        p.controls.some(c => c.kind === kind && c.id === name && c.enabled && validControl(c));
    let points = 0, series = 0;
    const content = plan.nodes.some(n => ['summary', 'evidence', 'table', 'compare', 'chart', 'keyValue'].includes(n.kind));
    if (!content) return;
    const seen = new Set<string>();
    const used = new Set<string>();
    function visit(key: string, depth: number): boolean {
        const n = nodes.get(key);
        if (!n || depth > 6 || seen.has(key)) return false;
        seen.add(key);
        const shape = (...keys: string[]) => only(n, ['id', 'kind', ...keys]);
        switch (n.kind) {
            case 'row': case 'stack': case 'disclosure':
                return shape('children') && Array.isArray(n.children) && !!n.children.length
                    && n.children.every(child => visit(child, depth + 1));
            case 'summary': return shape('bind') && n.bind === 'impact';
            case 'evidence': return shape('bind') && p.evidence.some(e => e.id === n.bind);
            case 'action':
                if (used.has(n.action)) return false;
                used.add(n.action);
                return shape('action') && ['apply', 'end'].includes(n.action) && enabled('action', n.action);
            case 'number': case 'range': case 'select': case 'dateWindow':
                if (!shape('onInput', 'onCommit', 'param') || n.onInput !== 'preview' || n.onCommit !== 'apply'
                    || used.has(n.param)) return false;
                used.add(n.param);
                return enabled(n.kind, n.param) && enabled('action', 'apply');
            case 'chart': {
                if (!shape('dataset', 'mark', 'x', 'y', 'group', 'y2', 'boundary') || !id(n.dataset)) return false;
                const data = p.datasets[n.dataset];
                if (!data || !validMark(n, data)) return false;
                points += data.rows.length;
                series += n.group ? new Set(data.rows.map(r => r.cells[n.group!])).size : 1;
                return points <= 2000 && series <= 6;
            }
            case 'table': case 'compare': case 'keyValue':
                return shape('dataset', 'label', 'columns') && id(n.dataset) && !!p.datasets[n.dataset]?.rows.length
                    && Array.isArray(n.columns) && !!n.columns.length && unique([n.label, ...n.columns])
                    && [n.label, ...n.columns].every(col => p.datasets[n.dataset].columns.some(c => c.id === col));
            default: return false;
        }
    }
    if (visit(plan.root, 1) && seen.size === nodes.size && (!used.size || Object.values(p.datasets).some(d => d.rows.length))) return plan;
}
