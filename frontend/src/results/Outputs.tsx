import {useEffect, useRef, useState} from 'react';
import {resultApi, type ResultOutput, type ResultRecipient} from '../api';
import {ActionMenu, Icon} from '../WorkspaceControls';
import {ResultDialog} from './Data';
import type {ViewProps} from './MessageResult';
import {uuid} from './schema';

function validRecipients(rows: ResultRecipient[]) {
    return Array.isArray(rows) && rows.every(row => row && Object.keys(row).length === 3 && uuid(row.id)
        && (row.kind === 'direct' || row.kind === 'group') && typeof row.title === 'string'
        && row.title.trim() && row.title.length <= 16384 && !/[\x00-\x09\x0b-\x1f\x7f-\x9f]/.test(row.title))
        && new Set(rows.map(row => row.id.toLowerCase())).size === rows.length;
}

export function Outputs({loaded}: Pick<ViewProps, 'loaded'>) {
    const {projection: p, current, signal} = loaded;
    const [message, setMessage] = useState('');
    const [sharing, share] = useState(false);
    const [retry, reread] = useState(0);
    const [targets, setTargets] = useState<ResultRecipient[]>();
    const [target, choose] = useState<ResultRecipient>();
    const [preview, setPreview] = useState('');
    const [working, setWorking] = useState(false);
    const request = useRef<AbortController | null>(null);
    const voice = useRef<SpeechSynthesisUtterance | null>(null);

    useEffect(() => () => {
        request.current?.abort();
        if (voice.current) speechSynthesis.cancel();
    }, []);

    function forgetRecipients(note: string) {
        request.current?.abort();
        setWorking(false); setMessage(note); setPreview(''); choose(undefined); setTargets(undefined);
    }

    useEffect(() => {
        if (!sharing) return;
        const controller = new AbortController();
        const input = AbortSignal.any([controller.signal, signal]);
        // A display lease renewal does not renew a separate audience grant.
        const start = performance.now();
        let expiry: number | undefined;
        setMessage('');
        void resultApi.recipients(p.link, input).then(rows => {
            if (input.aborted || !current()) return;
            if (!validRecipients(rows)) throw new Error();
            setTargets(rows);
            if (rows.length) expiry = window.setTimeout(() => {
                if (!input.aborted) forgetRecipients('请重新核对收件人权限。');
            }, 15000 - (performance.now() - start));
        }).catch(() => {
            if (!input.aborted && current()) setMessage('暂时无法核对获准的收件人。');
        });
        return () => {controller.abort(); window.clearTimeout(expiry);};
    }, [sharing, loaded, retry]);

    function speak(text: string) {
        const local = window.speechSynthesis?.getVoices().find(v => v.localService && v.lang.startsWith('zh'));
        if (!local) {
            setMessage('本机没有可用的中文离线语音。');
            return;
        }
        if (voice.current) speechSynthesis.cancel();
        const utterance = voice.current = new SpeechSynthesisUtterance(text);
        utterance.voice = local;
        utterance.lang = local.lang;
        utterance.onend = () => {if (voice.current === utterance) voice.current = null;};
        utterance.onerror = () => {if (voice.current === utterance) setMessage('本机朗读未完成。');};
        speechSynthesis.speak(utterance);
    }

    async function output(purpose: ResultOutput['purpose']) {
        if (!current() || working) return;
        if (purpose === 'sharePreview') {
            if (!target || !targets?.includes(target)) return;
            setPreview('');
        }
        setMessage('');
        setWorking(true);
        const controller = request.current = new AbortController();
        const input = AbortSignal.any([controller.signal, signal]);
        try {
            const {copyText} = await resultApi.output(p.link, {
                purpose, format: purpose === 'export' ? 'markdown' : 'text',
                revision: p.link.rev, privacyEpoch: p.link.privacyEpoch,
                destinationRef: purpose === 'sharePreview' ? target?.id : undefined,
            }, input);
            if (input.aborted || !current()) return;
            if (!copyText || typeof copyText !== 'string' || copyText.length > 524288) throw new Error();
            switch (purpose) {
                case 'copy':
                    await navigator.clipboard.writeText(copyText);
                    if (!input.aborted) setMessage('已复制');
                    break;
                case 'speech': speak(copyText); break;
                case 'export': {
                    const file = document.createElement('a');
                    file.href = URL.createObjectURL(new Blob([copyText], {type: 'text/markdown;charset=utf-8'}));
                    file.download = 'LinkMind.md';
                    try {file.click();} finally {URL.revokeObjectURL(file.href);}
                    break;
                }
                case 'print': {
                    const doc = document.createElement('pre');
                    doc.className = 'result-print';
                    doc.textContent = copyText;
                    document.body.append(doc);
                    try {window.print();} finally {doc.remove();}
                    break;
                }
                case 'sharePreview': setPreview(copyText); break;
            }
        } catch {
            if (input.aborted || !current()) return;
            if (purpose === 'sharePreview') {
                forgetRecipients('无法为该收件人生成获准预览。未发送。');
            } else setMessage('本次操作未完成，请检查用途权限或连接。');
        } finally {
            if (!input.aborted) setWorking(false);
        }
    }

    return <>
        <button type="button" className="icon-button" aria-label="复制结果" title="复制结果"
            disabled={working} onClick={() => void output('copy')}><Icon name="copy"/></button>
        <ActionMenu label="结果操作" actions={[
            {label: '本机朗读', icon: 'assistant', run: () => void output('speech')},
            {label: '打印结果', icon: 'book', run: () => void output('print')},
            {label: '导出 Markdown', icon: 'down', run: () => void output('export')},
            {label: '分享预览', icon: 'forward', run: () => {if (!working && current()) {setMessage(''); share(true);}}},
        ]}/>
        {!sharing && <span role="status">{working ? '正在核验用途…' : message}</span>}
        {sharing && <ResultDialog title="分享预览" close={() => {
            forgetRecipients('');
            share(false);
        }}>
            <p>仅按所选受众核对可见内容，不会发送。</p>
            {targets?.length ? <>
                <label>收件人
                    <select value={target ? targets.indexOf(target) : ''} disabled={working} onChange={e => {
                        setPreview(''); setMessage('');
                        choose(e.target.value ? targets[Number(e.target.value)] : undefined);
                    }}>
                        <option value="">请选择</option>
                        {targets.map((t, i) => <option key={t.id} value={i}>{t.title} · {t.kind === 'group' ? '群聊' : '私聊'}</option>)}
                    </select>
                </label>
                <button type="button" className="result-primary" disabled={!target || working}
                    onClick={() => void output('sharePreview')}>生成预览</button>
            </> : !message && <p role="status">{targets ? '没有可用的收件人。' : '正在核对收件人…'}</p>}
            <div role="status">{working ? '正在核验权限…' : preview ?
                <p className="result-detail">{preview}</p> : message}</div>
            {!targets && message && <button type="button" onClick={() => reread(n => n + 1)}>重新核对收件人</button>}
        </ResultDialog>}
    </>;
}
