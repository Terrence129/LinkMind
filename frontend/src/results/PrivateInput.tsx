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

type Series = Pick<Input, 'privateInputRef' | 'inputRev' | 'kind' | 'state' | 'expiresAt'> & {
    groupRef: string; confirmedAt: string;
};

function filingFormat(file?: File) {
    const ext = file?.name.split('.').at(-1)?.toLowerCase();
    return ext === 'pdf' || ext === 'json' ? ext : ['xhtml', 'html', 'ixbrl'].includes(ext ?? '') ? 'ixbrl' : null;
}

async function dataFor(file: File, kind: Kind, seriesRef?: string) {
    if (!file.size || file.size > 16 * 1024 * 1024) throw new RangeError();
    if (kind === 'filing') {
        const format = filingFormat(file);
        if (!format || seriesRef && format !== 'json') throw new SyntaxError();
        if (file.size > 12 * 1024 * 1024) throw new RangeError();
        const bytes = new Uint8Array(await file.arrayBuffer());
        const blocks: string[] = [];
        for (let n = 0; n < bytes.length; n += 24576) blocks.push(btoa(String.fromCharCode(...bytes.subarray(n, n + 24576))));
        return JSON.stringify({format, contentBase64: blocks.join(''), seriesRef});
    }
    const text = new TextDecoder('utf-8', {fatal: true}).decode(await file.arrayBuffer());
    const object = JSON.parse(text);
    if (!object || Object.getPrototypeOf(object) !== Object.prototype) throw new SyntaxError();
    // Retain original numeric tokens and duplicate keys for the strict server parser.
    return text;
}

export type LocalRef = {ref: string; label: string; expires: number; observe: boolean};
export default function PrivateInput({path, dropped, attach, close, remove}: {
    path: string; dropped?: File; attach: (item: LocalRef) => void; close: () => void;
    remove: (ref: string) => Promise<boolean>;
}) {
    const [kind, choose] = useState<Kind>('portfolio');
    const [saved, persist] = useState(false);
    const [allowExport, allow] = useState(false);
    const [selected, setFile] = useState(dropped);
    const [observe, permit] = useState(false);
    const [manage, managing] = useState(false);
    const [sources, list] = useState<Series[]>();
    const [previous, link] = useState<Series>();
    const [withdrawal, withdraw] = useState<Series>();
    const [pending, setPending] = useState<Input>();
    const [working, setWorking] = useState(false);
    const [error, setError] = useState('');
    const operation = useRef<string | undefined>(undefined);
    const controller = useRef<AbortController | null>(null);
    const input = useRef<HTMLInputElement>(null);
    useEffect(() => () => controller.current?.abort(), []);

    const format = kind === 'filing' ? filingFormat(selected) : null;
    const licensed = format === 'pdf' || format === 'ixbrl';
    const loadSources = manage || observe && !pending;

    useEffect(() => {
        if (!loadSources) return;
        const request = new AbortController();
        void api<Series[]>(path, {signal: request.signal}).then(rows => {
            if (request.signal.aborted) return;
            if (!Array.isArray(rows) || rows.some(row => !uuid(row.privateInputRef) || !uuid(row.groupRef)
                || row.kind !== 'filing' || row.state !== 'confirmed' || !Number.isSafeInteger(row.inputRev) || row.inputRev <= 0
                || !(Date.parse(row.confirmedAt) < Date.parse(row.expiresAt)))
                || new Set(rows.map(row => row.privateInputRef)).size !== rows.length) throw new Error();
            list(rows.filter(row => Date.parse(row.expiresAt) > Date.now()));
        }).catch(() => {
            if (!request.signal.aborted) setError('无法核对已授权的表格，请重新打开。');
        });
        return () => {request.abort(); list(undefined);};
    }, [path, loadSources]);

    const groups = [...new Set(sources?.map(row => row.groupRef))];
    function sourceName(row: Series) {
        return '第 ' + (groups.indexOf(row.groupRef) + 1) + ' 组 · ' + new Date(row.confirmedAt).toLocaleString('zh-CN');
    }
    function resetGrants() {
        persist(false); allow(false); permit(false); link(undefined);
        reset();
    }
    async function revoke(row: Series) {
        if (working) return;
        setWorking(true);
        setError('');
        if (await remove(row.privateInputRef)) {
            withdraw(undefined);
            list(old => old?.filter(item => item !== row));
        } else setError('还未确认撤销，请重新核对。');
        setWorking(false);
    }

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
                    const receipt = await api<Input>(endpoint, {method: 'DELETE', signal});
                    if (signal.aborted) return;
                    if (receipt.privateInputRef !== pending.privateInputRef || receipt.state !== 'revoked') throw new Error();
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
                    attach({ref: entry.privateInputRef, label: kinds[kind], observe, expires: Date.parse(entry.expiresAt)});
                    close();
                    return;
                }
                throw new Error();
            }
            if (!selected) return;
            if (observe && (!saved || format !== 'json')) throw new SyntaxError();
            if (previous && (!observe || !sources?.includes(previous) || Date.parse(previous.expiresAt) <= Date.now())) {
                setError('先前的表格已失效，请重新选择。');
                return;
            }
            const purposes = ['display', 'calculate'];
            if (allowExport) purposes.push('export');
            if (observe) purposes.push('observe');
            const envelope = JSON.stringify({operationId, kind, retention: saved ? 'saved' : 'memory', purposes});
            const body = envelope.slice(0, -1) + ',"data":' + await dataFor(selected, kind, previous?.privateInputRef) + '}';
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
            else if (e instanceof ApiError && [404, 409, 410].includes(e.status)) setError('本机材料或授权已变化，请取消后重新核对。');
            else setError(resultProblem(e));
        } finally {
            if (!signal.aborted) setWorking(false);
        }
    }

    if (manage) return <ResultDialog title="已授权的观察表格" close={() => {if (!working) close();}}>
        <p>这里只列出本对话中允许本机观察的自制表格。撤销会删除所选表格，其他已授权的表格仍然保留。</p>
        {sources?.length ? <ul className="result-sources">
            {sources.map(item => <li key={item.privateInputRef}>
                <strong>{sourceName(item)} 确认</strong>
                <div className="result-meta">{new Date(item.expiresAt).toLocaleString('zh-CN')} 到期</div>
                {withdrawal === item ? <div className="result-actions">
                    <button type="button" disabled={working} onClick={() => withdraw(undefined)}>保留</button>
                    <button type="button" disabled={working} onClick={() => void revoke(item)}>确认撤销并删除</button>
                </div> : <button type="button" disabled={working} onClick={() => withdraw(item)}>撤销授权</button>}
            </li>)}
        </ul> : !error && <p role="status">{sources ? '当前没有已授权的观察表格。' : '正在核对授权…'}</p>}
        {error && <p role="alert" className="result-error">{error}</p>}
        <button type="button" disabled={working} onClick={() => {withdraw(undefined); managing(false); reset();}}>返回导入</button>
    </ResultDialog>;

    return <ResultDialog title="仅在本机处理" close={() => void submit(true)}>
        {!pending ? <>
            <p>仅发送给本机 LinkMind 服务，{licensed ? '用于核对许可和提取候选。' : '用于本人查看和计算。'}文件名、原件和内容不会作为聊天附件发给模型。</p>
            <p>待确认材料保留 20 分钟。确认后默认仅当前登录可用，最长 4 小时，重启后失效。</p>
            <label>材料类型<select disabled={working} value={kind} onChange={e => {
                choose(e.target.value as Kind); resetGrants();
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
            <input hidden ref={input} type="file" accept={kind === 'filing' ? '.pdf,.ixbrl,.html,.xhtml,.json' : '.json'}
                onChange={e => {setFile(e.target.files?.[0]); e.target.value = ''; resetGrants();}}/>
            <button type="button" disabled={working} onClick={() => input.current?.click()}>
                {selected ? '已选 1 份 · 重新选择' : '选择本机文件'}</button>
            {selected && (kind !== 'filing' || format ? <>
                <label><input type="checkbox" disabled={working} checked={saved} onChange={e => {
                    persist(e.target.checked); permit(false); link(undefined); reset();
                }}/>{licensed ? '允许在许可期内保存提取的候选和摘录' : '允许在本机保存，最长 30 天'}</label>
                <label><input type="checkbox" disabled={working} checked={allowExport} onChange={e => {allow(e.target.checked); reset();}}/>
                    {licensed ? '允许本人导出获准的候选结果' : '允许本人导出获准结果'}</label>
                {licensed && <p className="result-meta">按原件许可逐项核对，最长保存 30 天。不保存原件或整页文本，候选未经核实，不能用于计算或观察。</p>}
                {format === 'json' && <>
                    <label><input type="checkbox" disabled={working || !saved} checked={observe} onChange={e => {
                        permit(e.target.checked); link(undefined); reset();
                    }}/>允许本机在保存期内观察这份自制表格</label>
                    <p className="result-meta">仅限本人制作的 JSON 表格。请先选择本机保存，跟进任务需要另行确认。</p>
                    {observe && <label>与先前的表格关联
                        <select value={previous && sources ? sources.indexOf(previous) : ''}
                            disabled={working || !sources?.length} onChange={e => {
                                link(e.target.value ? sources?.[Number(e.target.value)] : undefined); reset();
                            }}>
                            <option value="">新建一组</option>
                            {sources?.map((row, i) =>
                                <option key={row.privateInputRef} value={i}>{sourceName(row)}</option>)}
                        </select>
                    </label>}
                </>}
            </> : <p className="result-meta">请选择 PDF、iXBRL 或本人制作的 JSON 表格。</p>)}
            {!selected && <button type="button" className="result-link" disabled={working}
                onClick={() => {managing(true); reset();}}>管理已授权的观察表格</button>}
        </> : <>
            <strong>{kinds[kind]} · 待确认</strong>
            {observe && <p>确认后允许本机观察本表。{previous ?
                '将与 ' + new Date(previous.confirmedAt).toLocaleString('zh-CN') + ' 确认的表格关联。' : '将新建一组。'}</p>}
            {allowExport && <p>你已选择允许本人导出获准结果。</p>}
            {pending.checks.map((line, i) => <p key={i}>{line}</p>)}
            <p>请于 {new Date(pending.expiresAt).toLocaleString()} 前确认。{saved ? '确认后按授权期限保存，最长 30 天。' : '仅当前登录可用。'}</p>
        </>}
        {error && <p role="alert" className="result-error">{error}</p>}
        <div className="result-actions">
            <button type="button" disabled={working} onClick={() => void submit(true)}>取消</button>
            <button type="button" className="result-primary" disabled={working || !pending && (!selected || kind === 'filing' && !format)} onClick={() => void submit()}>
                {working ? '正在核对…' : pending ? '确认并带入' : '在本机校验'}</button>
        </div>
    </ResultDialog>;
}
