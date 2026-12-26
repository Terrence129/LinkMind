import {PreviewImage} from './PreviewImage';
import {lazy, Suspense, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {api, errorMessage} from './api';
import {Icon, useAnchoredPopup} from './WorkspaceControls';
import {usePollingVisible} from './usePolling';
import type {LocalRef} from './results/PrivateInput';

const PrivateInput = lazy(() => import('./results/PrivateInput'));

type Asset = {id:string; name:string; messageId:string; turnId:string; kind:string; generated:boolean};
type Upload = {file:File; id?:string; error?:string};
const accept = '.jpg,.jpeg,.png,.webp,.gif,.pdf,.docx,.xlsx,.pptx,.txt,.md,.csv,.mp3,.wav,.m4a,.mp4,.mov,.webm';

const images = new Set(['jpg','jpeg','png','webp','gif']);

function DraftImage({file}: {file:File}) {
    const [src,setSrc] = useState('');
    useEffect(() => {
        const url=URL.createObjectURL(file);
        setSrc(url);
        return () => URL.revokeObjectURL(url);
    },[file]);
    return src ? <PreviewImage src={src} alt={file.name} name={file.name}/> : null;
}

export function useMedia(conversation:string, revision:string | null, locked:boolean, report:(value:string)=>void,
                         onRevoked:()=>void, focusComposer:()=>void) {
    const path = '/conversations/'+conversation+'/media';
    const privatePath = '/conversations/' + conversation + '/private-inputs';
    const visible = usePollingVisible();
    const menu = useAnchoredPopup({preferAbove: true});
    const [local, setLocal] = useState<LocalRef[]>([]);
    const [privateOpen, open] = useState(false);
    const returnToDraft = useRef(false);
    const [dropped, choose] = useState<File[]>([]);
    const [revoking, revoke] = useState(false);
    const [removing, confirmRemoval] = useState<string>();
    const [saved,setSaved] = useState<Asset[]>([]);
    const [draft,setDraft] = useState<Upload[]>([]);
    const input = useRef<HTMLInputElement>(null);
    useLayoutEffect(()=>{
        if (!visible || revision === null) { setSaved([]); return; }
        const controller = new AbortController();
        void api<Asset[]>(path,{signal:controller.signal}).then(items=>{
            if (!controller.signal.aborted) setSaved(items);
        }).catch(()=>{
            if (controller.signal.aborted) return;
            setSaved([]);
            report('附件列表暂不可用');
        });
        return ()=>controller.abort();
    },[path,revision,visible]);
    useEffect(() => {
        const clear = () => {returnToDraft.current = false; choose([]); open(false); confirmRemoval(undefined); menu.close();};
        if (!visible) clear();
        window.addEventListener('pagehide', clear);
        window.addEventListener('offline', clear);
        window.addEventListener('linkmind-session-expired', clear);
        return () => {
            window.removeEventListener('pagehide', clear);
            window.removeEventListener('offline', clear);
            window.removeEventListener('linkmind-session-expired', clear);
        };
    }, [visible]);
    // Only a user dismissal should restore focus, after the modal releases the composer.
    useLayoutEffect(() => {
        if (privateOpen || !returnToDraft.current) return;
        returnToDraft.current = false;
        if (visible && !locked) focusComposer();
    }, [privateOpen, visible, locked, focusComposer]);
    useEffect(() => {
        if (!local.length || !visible) return;
        const expires = Math.min(...local.map(i => i.expires));
        const timer = window.setTimeout(() => {
            setLocal(items => items.filter(i => i.expires > Date.now()));
            if (expires <= Date.now()) report('有本机材料已过期，请重新提供。');
        }, Math.min(2147483647, expires - Date.now()));
        return () => window.clearTimeout(timer);
    }, [local, visible]);
    async function remove(ref: string) {
        if (revoking || locked) return false;
        revoke(true);
        try {
            const receipt = await api<{privateInputRef: string; state: string}>(privatePath + '/' + encodeURIComponent(ref), {method: 'DELETE'});
            if (receipt.privateInputRef !== ref || receipt.state !== 'revoked') throw new Error();
            setLocal(items => items.filter(i => i.ref !== ref));
            confirmRemoval(undefined);
            onRevoked();
            return true;
        } catch {
            if (!privateOpen) report('未确认撤销，请核对权限后重试。');
            return false;
        } finally {revoke(false);}
    }
    async function upload(file:File) {
        const body = new FormData();
        body.append('file',file);
        const update = (change:Partial<Upload>)=>setDraft(old=>old.map(u=>u.file===file?{file,...change}:u));
        update({});
        try {
            const item = await api<Asset>(path,{method:'POST',body});
            update({id:item.id});
        } catch (error) {update({error:errorMessage(error)});}
    }
    function add(list: FileList) {
        if (locked || privateOpen || !list.length) return;
        choose(Array.from(list));
    }
    function ordinary(files: File[]) {
        if (locked || !files.length) return;
        if (local.length) {
            report('请先发送或撤销本机材料，再添加普通附件。');
            return;
        }
        choose([]);
        if (files.length+draft.length>6 || files.some(file=>file.size>25*1024*1024)) {
            report('最多选择 6 个附件，每个不超过 25 MB');
            return;
        }
        setDraft(old=>[...old,...files.map(file=>({file}))]);
        // Keep user order even when processing times differ.
        void (async()=>{for (const file of files) await upload(file);})();
    }
    const uploads = <>
        {!!dropped.length && !privateOpen && <div className="media-files" role="group" aria-label="选择附件用途">
            <span>{dropped.length} 份待处理</span>
            <button type="button" disabled={!!local.length} onClick={() => ordinary(dropped)}>作为普通附件上传</button>
            {dropped.length === 1 && <button type="button" disabled={!!draft.length || local.length >= 12} onClick={() => open(true)}>仅在本机处理</button>}
            <button type="button" onClick={() => choose([])}>取消</button>
        </div>}
        {!!local.length && <div className="media-files" aria-live="polite">{local.map(item =>
            <div key={item.ref} className="media-file">
                <span>本机 · {item.label}{item.observe && ' · 已授权观察'} · {new Date(item.expires).toLocaleString()} 到期</span>
                {item.observe && removing !== item.ref ?
                    <button type="button" onClick={() => confirmRemoval(item.ref)} disabled={locked || revoking}>撤销授权</button> : <>
                        {item.observe && <button type="button" onClick={() => confirmRemoval(undefined)} disabled={revoking}>保留</button>}
                        <button type="button" onClick={() => void remove(item.ref)} disabled={locked || revoking}>
                            {item.observe ? '确认撤销并删除' : '撤销'}
                        </button>
                    </>}
            </div>)}</div>}
        {privateOpen && visible && <Suspense fallback={<span role="status">正在打开本机处理…</span>}>
            <PrivateInput path={privatePath} dropped={dropped[0]} remove={remove} attach={item => setLocal(items => [...items, item])}
                close={() => {returnToDraft.current = true; choose([]); open(false);}}/>
        </Suspense>}
        {draft.length>0 && <div className="media-files" aria-live="polite">{draft.map(({file,id,error},i)=>
        <div className="media-file" key={i}>
            {images.has(file.name.slice(file.name.lastIndexOf('.')+1).toLowerCase()) && <DraftImage file={file}/>}
            <span title={file.name}>{file.name}</span>
            {error ? <button type="button" title={error} onClick={()=>void upload(file)}>重试 · {error}</button> : !id && '处理中…'}
            <button className="icon-button" type="button" disabled={locked} aria-label={'移除 '+file.name}
                onClick={()=>setDraft(old=>old.filter(u=>u.file!==file))}><Icon name="close"/></button>
        </div>)}</div>}
    </>;
    const picker = <><input hidden type="file" ref={input} multiple accept={accept} onChange={e=>{
        if (e.target.files) ordinary(Array.from(e.target.files));
        e.target.value='';
    }}/><button className="icon-button" type="button" title="添加图片、文件、录音或视频" aria-label="添加附件"
        ref={menu.anchor} disabled={locked || privateOpen || !!dropped.length} aria-expanded={menu.open} aria-controls={menu.id}
        onClick={() => menu.open ? menu.close() : menu.show(menu.popup.current?.querySelector('button:enabled'))}><Icon name="plus"/></button>
        <div id={menu.id} ref={menu.popup} popover="auto" className="anchored-popup action-menu" onToggle={menu.sync}
            onKeyDown={e => {
                if (!['ArrowUp', 'ArrowDown', 'Home', 'End'].includes(e.key)) return;
                e.preventDefault();
                const buttons = Array.from(e.currentTarget.querySelectorAll<HTMLButtonElement>('button:enabled'));
                const last = e.key === 'End' || (e.key !== 'Home' && e.target === buttons[0]);
                buttons[last ? buttons.length - 1 : 0]?.focus();
            }}>
            <button type="button" disabled={locked || !!local.length} onClick={() => {menu.close(true); input.current?.click();}}>
                <Icon name="plus"/>添加普通附件</button>
            <button type="button" disabled={locked || !!draft.length || local.length >= 12} onClick={() => {menu.close(true); open(true);}}>
                <Icon name="eyeOff"/>仅在本机处理</button>
        </div></>;
    function render(message:string,finalTurn?:string) {
        if (!visible || revision === null) return null;
        const items=saved.filter(f=>f.messageId===message || (f.turnId===finalTurn && f.generated));
        if (!items.length) return null;
        return <div className="media-files">{items.map(f=>{
            const url='/api'+path+'/'+f.id;
            if (images.has(f.kind)) return <div className="media-file" key={f.id}>
                <PreviewImage src={url+'?preview=true'} alt={f.name} download={url} name={f.name}/>
                <span title={f.name}>{f.name}</span>
                <a href={url} download={f.name} aria-label={'下载'+f.name}><Icon name="down"/></a>
            </div>;
            return <a className="media-file" key={f.id} href={url} download={f.name}>
                <span>{f.name}</span><Icon name="down"/>
            </a>;
        })}</div>;
    }
    return {picker, uploads, render, add, has: draft.length > 0 || local.length > 0,
        blocked: privateOpen || !!dropped.length || revoking || draft.some(u => !u.id) || local.some(i => i.expires <= Date.now()),
        privateRefs: local.length ? local.map(i => i.ref) : undefined,
        ids: draft.length ? draft.map(u => u.id!) : undefined, clear: () => {setDraft([]); setLocal([]); confirmRemoval(undefined);}};
}
