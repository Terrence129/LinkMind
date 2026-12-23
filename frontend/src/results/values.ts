import type {ResultColumn, ResultControl, ResultRow} from '../api';

export function decimal(value: unknown): value is string {
    return typeof value === 'string' && /^-?(?:0|[1-9]\d{0,37})(?:\.\d{1,18})?$/.test(value);
}

// Only change display units. A slider index counts approved steps, never an economic value.
function places(value: string) {
    return value.split('.')[1]?.length ?? 0;
}

function scaled(value: string, precision: number) {
    return BigInt(value.replace('.', '') + '0'.repeat(precision - places(value)));
}

function display(integer: bigint, precision: number, fixed = false) {
    const sign = integer < 0n ? '-' : '';
    const digits = (integer < 0n ? -integer : integer).toString().padStart(precision + 1, '0');
    if (!precision) return sign + digits;
    const tail = digits.slice(-precision);
    const fraction = fixed ? tail : tail.replace(/0+$/, '');
    return sign + digits.slice(0, -precision) + (fraction ? '.' + fraction : '');
}

function percent(value: string) {
    const precision = Math.max(4, places(value));
    const absolute = scaled(value.replace(/^-/, ''), precision);
    const divisor = 10n ** BigInt(precision - 4);
    const units = absolute / divisor;
    const twice = (absolute % divisor) * 2n;
    const rounded = twice > divisor || (twice === divisor && units % 2n) ? units + 1n : units;
    return display(value.startsWith('-') ? -rounded : rounded, 2, true) + '%';
}

export function formatCell(row: ResultRow, column: ResultColumn) {
    const value = row.cells[column.id];
    if (value == null) return row.missing?.[column.id] || '未披露';
    if (column.format === 'percent2') return percent(value);
    if (column.kind !== 'decimal') return value;
    const [whole, fraction] = value.split('.');
    return whole.replace(/\B(?=(\d{3})+(?!\d))/g, ',') + (fraction ? '.' + fraction : '');
}

export function columnLabel(column: ResultColumn) {
    const unit = column.format !== 'percent2' && column.unit;
    return (column.label || column.id) + (unit ? '（' + unit + '）' : '');
}

export function numberDomain({value, min, max, step, unit}: ResultControl) {
    if (value != null && !decimal(value) || !decimal(min) || !decimal(max) || !decimal(step)) return;
    const precision = Math.max(places(min), places(max), places(step), places(value ?? ''));
    const low = scaled(min, precision), high = scaled(max, precision), by = scaled(step, precision);
    if (by <= 0n || high <= low || (high - low) / by > BigInt(Number.MAX_SAFE_INTEGER)) return;
    const shift = unit === 'ratio' || unit === 'percent' || unit === '%' ? 2 : unit === 'bp' ? 4 : 0;
    const count = Number((high - low) / by);
    const format = (input: string) => display(scaled(input, precision) * 10n ** BigInt(shift), precision);
    function read(text: string) {
        const input = text.trim().replace(/^\+/, '').replace(/^(-?)\./, '$10.');
        if (!decimal(input)) return;
        const digits = Math.max(precision, places(input) + shift);
        const factor = 10n ** BigInt(digits - precision);
        const n = scaled(input, digits - shift);
        if (n % factor || n / factor < low || n / factor > high || (n / factor - low) % by) return;
        return {index: Number((n / factor - low) / by), value: display(n / factor, precision, true)};
    }
    const initial = value == null ? '' : format(value);
    if (initial && !read(initial)) return;
    const basisPoints = shift === 2 && by * 100n < 10n ** BigInt(precision) ? display(by * 10000n, precision) : undefined;
    return {count, initial, read, basisPoints, unit: shift === 2 ? '%' : unit || '', min: format(min), max: format(max), step: format(step),
        at: (i: number) => format(display(low + by * BigInt(Math.max(0, Math.min(i, count))), precision))};
}
