import {useEffect, useRef, useState} from 'react';
import {api, ApiError, post} from '../api';
import {ResultDialog} from './Data';
import {uuid} from './schema';
import {resultProblem} from './session';
import './results.css';

// The private input controller accepts a JSON envelope, never a multipart attachment.
const kinds = {portfolio: '组合快照', quote: '报价快照', fx: '汇率', action: '公司行动', filing: '财报原件'};
const fields = {
    portfolio: 'baseCurrency 为基准币种，positions 逐项提供 positionId、kind 和 currency。现金与负债填 cash。证券填 market、instrument、quantity 和 corporateActionBasis。',
    quote: 'quotes 逐项提供 instrument、currency、price、multiplier、corporateActionBasis 和 tick。',
    fx: 'fx 逐项提供 from、to、rate 和 tick。rate 表示每一单位来源币种可兑换的目标币数量。',
    action: 'actions 逐项提供 instrument、effectiveAt、splitRatio、cashPerShare、currency 和 tick。',
};
type Kind = keyof typeof kinds;
type Input = {
    privateInputRef: string; inputRev: number; kind: Kind; state: 'pending' | 'confirmed' | 'revoked';
    checks: string[]; expiresAt: string;
};

function valid(input: Input, state: Input['state']) {
    return uuid(input.privateInputRef) && Number.isSafeInteger(input.inputRev) && input.inputRev > 0
        && Object.hasOwn(kinds, input.kind) && input.state === state && Date.parse(input.expiresAt) > Date.now()
        && Array.isArray(input.checks) && input.checks.every(line => typeof line === 'string' && line.length <= 512);
}

async function dataFor(file: File, kind: Kind) {
    if (!file.size || file.size > 16 * 1024 * 1024) throw new RangeError();
    if (kind === 'filing') {
        const ext = file.name.split('.').at(-1)?.toLowerCase();
        const format = ext === 'pdf' || ext === 'json' ? ext : ['xhtml', 'html', 'ixbrl'].includes(ext ?? '') ? 'ixbrl' : null;
        if (!format) throw new SyntaxError();
        const bytes = new Uint8Array(await file.arrayBuffer());
        const blocks: string[] = [];
        for (let n = 0; n < bytes.length; n += 24576) blocks.push(btoa(String.fromCharCode(...bytes.subarray(n, n + 24576))));
        return JSON.stringify({format, contentBase64: blocks.join('')});
    }
    const text = new TextDecoder('utf-8', {fatal: true}).decode(await file.arrayBuffer());
    const object = JSON.parse(text);
    if (!object || Object.getPrototypeOf(object) !== Object.prototype) throw new SyntaxError();
    // Retain original numeric tokens and duplicate keys for the strict server parser.
    return text;
}

export type LocalRef = {ref: string; label: string; expires: number};
export default function PrivateInput({path, dropped, attach, close}: {
    path: string; dropped?: File; attach: (item: LocalRef) => void; close: () => void;
}) {
    const [kind, choose] = useState<Kind>('portfolio');
    const [saved, persist] = useState(false);
    const [allowExport, allow] = useState(false);
    const [selected, setFile] = useState(dropped);
    const [pending, setPending] = useState<Input>();
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const operation = useRef<string | undefined>(undefined);
    const controller = useRef<AbortController | null>(null);
    const input = useRef<HTMLInputElement>(null);
    useEffect(() => () => controller.current?.abort(), []);

    function reset() {
        operation.current = undefined;
        setError('');
    }

    async function submit(cancel = false) {
        if (working) return;
        if (cancel && !pending) {close(); return;}
        const request = controller.current = new AbortController();
        const signal = request.signal;
        const operationId = operation.current ??= crypto.randomUUID();
        setWorking(true); setError('');
        try {
            if (pending) {
                const endpoint = path + '/' + pending.privateInputRef;
                if (cancel) {
                    await api(endpoint, {method: 'DELETE', signal});
                    close();
                    return;
                }
                // Recover a lost confirmation response without creating a replacement import.
                const current = await api<Input>(endpoint, {signal});
                if (signal.aborted) return;
                if (current.kind !== pending.kind || current.privateInputRef !== pending.privateInputRef ||
                    current.inputRev !== pending.inputRev || !(valid(current, 'pending') || valid(current, 'confirmed'))) {
                    throw new Error();
                }
                const entry = current.state === 'confirmed' ? current :
                    await post<Input>(endpoint + '/confirm', {operationId, expectedRev: pending.inputRev}, signal);
                if (!signal.aborted && valid(entry, 'confirmed') && entry.privateInputRef === pending.privateInputRef && entry.kind === kind) {
                    attach({ref: entry.privateInputRef, label: kinds[kind], expires: Date.parse(entry.expiresAt)});
                    close();
                    return;
                }
                throw new Error();
            }
            if (!selected) return;
            const purposes = ['display', 'calculate'];
            if (allowExport) purposes.push('export');
            const envelope = JSON.stringify({operationId, kind, retention: saved ? 'saved' : 'memory', purposes});
            const body = envelope.slice(0, -1) + ',"data":' + await dataFor(selected, kind) + '}';
            if (signal.aborted) return;
            if (new TextEncoder().encode(body).length > 16 * 1024 * 1024) throw new RangeError();
            const entry = await api<Input>(path, {method: 'POST', headers: {'Content-Type': 'application/json'}, body, signal}, 30000);
            if (!valid(entry, 'pending') || entry.kind !== kind) throw new Error();
            if (signal.aborted) return;
            setFile(undefined);
            setPending(entry);
            reset();
        } catch (e) {
            if (signal.aborted) return;
            if (cancel && e instanceof ApiError && [404, 410].includes(e.status)) {close(); return;}
            if (e instanceof SyntaxError) setError('文件格式不符，请核对材料类型。');
            else if (e instanceof RangeError || e instanceof ApiError && e.status === 413) setError('材料为空或编码后超过 16 MB。');
            else if (e instanceof ApiError && e.status === 422) setError('材料未通过校验。请核对格式、重复行、单位、时点及使用许可。');
            else setError(resultProblem(e));
        } finally {
            if (!signal.aborted) setWorking(false);
        }
    }

    return <ResultDialog title="仅在本机处理" close={() => void submit(true)}>
        {!pending ? <>
            <p>仅发送给本机 LinkMind 服务，用于本人查看和计算。文件名、原件和内容不会作为聊天附件发给模型。</p>
            <p>待确认材料保留 20 分钟。确认后默认仅当前登录可用，最长 4 小时，重启后失效。</p>
            <label>材料类型<select disabled={working} value={kind} onChange={e => {
                choose(e.target.value as Kind); reset();
            }}>
                {Object.entries(kinds).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
            </select></label>
            <p className="result-meta">{kind === 'filing' ? 'PDF、iXBRL 或 JSON' :
                'UTF-8 JSON 对象，金额和数量用十进制字符串，asOf 带时区。'} 编码后不超过 16 MB。</p>
            {kind !== 'filing' && <details>
                <summary>查看文件字段</summary>
                <p>{fields[kind]}</p>
                <p>标识使用 UUID，时间带时区。行情记录 tick 包含 source、observedAt、receivedAt、zone、session 和 delayStatus。</p>
            </details>}
            <label><input type="checkbox" disabled={working} checked={saved} onChange={e => {persist(e.target.checked); reset();}}/>
                允许在本机保存，最长 30 天</label>
            <label><input type="checkbox" disabled={working} checked={allowExport} onChange={e => {allow(e.target.checked); reset();}}/>
                允许本人导出获准结果</label>
            <input hidden ref={input} type="file" accept={kind === 'filing' ? '.pdf,.ixbrl,.html,.xhtml,.json' : '.json'}
                onChange={e => {setFile(e.target.files?.[0]); e.target.value = ''; reset();}}/>
            <button type="button" disabled={working} onClick={() => input.current?.click()}>
                {selected ? '已选 1 份 · 重新选择' : '选择本机文件'}</button>
        </> : <>
            <strong>{kinds[kind]} · 待确认</strong>
            {pending.checks.map((line, i) => <p key={i}>{line}</p>)}
            <p>请于 {new Date(pending.expiresAt).toLocaleString()} 前确认。{saved ? '确认后最多保存 30 天。' : '仅当前登录可用。'}</p>
        </>}
        {error && <p role="alert" className="result-error">{error}</p>}
        <div className="result-actions">
            <button type="button" disabled={working} onClick={() => void submit(true)}>取消</button>
            <button type="button" className="result-primary" disabled={working || !(selected || pending)} onClick={() => void submit()}>
                {working ? '正在核对…' : pending ? '确认并带入' : '在本机校验'}</button>
        </div>
    </ResultDialog>;
}
