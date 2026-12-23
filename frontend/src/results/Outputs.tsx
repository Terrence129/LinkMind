import {useEffect, useRef, useState} from 'react';
import {api, resultApi, type ResultOutput} from '../api';
import type {ChannelThread} from '../Channel';
import {ActionMenu, Icon} from '../WorkspaceControls';
import {ResultDialog} from './Data';
import type {ViewProps} from './MessageResult';
import {uuid} from './schema';

type Recipient = Pick<ChannelThread, 'id' | 'title' | 'kind'>;

export function Outputs({loaded}: Pick<ViewProps, 'loaded'>) {
    const {projection: p, current, signal} = loaded;
    const [message, setMessage] = useState('');
    const [sharing, share] = useState(false);
    const [targets, setTargets] = useState<Recipient[]>();
    const [target, choose] = useState('');
    const [preview, setPreview] = useState('');
    const [working, setWorking] = useState(false);
    const request = useRef<AbortController | null>(null);
    const voice = useRef<SpeechSynthesisUtterance | null>(null);

    useEffect(() => () => {
        request.current?.abort();
        if (voice.current) speechSynthesis.cancel();
    }, []);

    useEffect(() => {
        if (!sharing) return;
        const controller = new AbortController();
        const input = AbortSignal.any([controller.signal, signal]);
        void api<{threads: Recipient[]}>('/channel/inbox', {signal: input}).then(inbox => {
            if (!input.aborted && current()) {
                setTargets(inbox.threads.filter(t => uuid(t.id)).map(({id, kind, title}) => ({id, kind, title})));
            }
        }).catch(() => {
            if (!input.aborted) setMessage('收件人目录暂不可用。');
        });
        return () => controller.abort();
    }, [sharing, signal]);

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
        setMessage('');
        setWorking(true);
        const controller = request.current = new AbortController();
        const input = AbortSignal.any([controller.signal, signal]);
        try {
            const {copyText} = await resultApi.output(p.link, {
                purpose, format: purpose === 'export' ? 'markdown' : 'text',
                revision: p.link.rev, privacyEpoch: p.link.privacyEpoch,
                destinationRef: purpose === 'sharePreview' ? target : undefined,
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
            if (!input.aborted) setMessage(purpose === 'sharePreview' ? '无法为该收件人生成获准预览。未发送。'
                : '本次操作未完成，请检查用途权限或连接。');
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
            {label: '分享预览', icon: 'forward', run: () => {setMessage(''); share(true);}},
        ]}/>
        {!sharing && <span role="status">{working ? '正在核验用途…' : message}</span>}
        {sharing && <ResultDialog title="分享预览" close={() => {
            request.current?.abort();
            setWorking(false); setMessage(''); setPreview(''); choose(''); setTargets(undefined); share(false);
        }}>
            <p>仅按所选受众核对可见内容，不会发送。</p>
            {targets?.length ? <>
                <label>收件人
                    <select value={target} disabled={working} onChange={e => {setPreview(''); setMessage(''); choose(e.target.value);}}>
                        <option value="">请选择</option>
                        {targets.map(t => <option key={t.id} value={t.id}>{t.title} · {t.kind === 'group' ? '群聊' : '私聊'}</option>)}
                    </select>
                </label>
                <button type="button" disabled={!target || working} onClick={() => void output('sharePreview')}>生成预览</button>
                {preview && <p className="result-detail">{preview}</p>}
            </> : <p>{targets ? '没有可用的收件人。' : !message && '正在核对收件人…'}</p>}
            <p role="status">{working ? '正在核验权限…' : message}</p>
        </ResultDialog>}
    </>;
}
