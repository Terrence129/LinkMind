import {PreviewImage} from './PreviewImage';
import {useEffect, useRef, useState} from 'react';
import {api, errorMessage} from './api';
import {Icon} from './WorkspaceControls';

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

export function useMedia(conversation:string, revision:string, locked:boolean, report:(value:string)=>void) {
    const path = '/conversations/'+conversation+'/media';
    const [saved,setSaved] = useState<Asset[]>([]);
    const [draft,setDraft] = useState<Upload[]>([]);
    const input = useRef<HTMLInputElement>(null);
    useEffect(()=>{
        const controller = new AbortController();
        void api<Asset[]>(path,{signal:controller.signal}).then(setSaved).catch(()=>{
            if (!controller.signal.aborted) report('附件列表暂不可用');
        });
        return ()=>controller.abort();
    },[path,revision]);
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
    function add(list:FileList) {
        if (locked || !list.length) return;
        const files=Array.from(list);
        if (files.length+draft.length>6 || files.some(file=>file.size>25*1024*1024)) {
            report('最多选择 6 个附件，每个不超过 25 MB');
            return;
        }
        setDraft(old=>[...old,...files.map(file=>({file}))]);
        // Keep user order even when processing times differ.
        void (async()=>{for (const file of files) await upload(file);})();
    }
    const uploads = draft.length>0 && <div className="media-files" aria-live="polite">{draft.map(({file,id,error},i)=>
        <div className="media-file" key={i}>
            {images.has(file.name.slice(file.name.lastIndexOf('.')+1).toLowerCase()) && <DraftImage file={file}/>}
            <span title={file.name}>{file.name}</span>
            {error ? <button type="button" title={error} onClick={()=>void upload(file)}>重试 · {error}</button> : !id && '处理中…'}
            <button className="icon-button" type="button" disabled={locked} aria-label={'移除 '+file.name}
                onClick={()=>setDraft(old=>old.filter(u=>u.file!==file))}><Icon name="close"/></button>
        </div>)}</div>;
    const picker = <><input hidden type="file" ref={input} multiple accept={accept} onChange={e=>{
        if (e.target.files) add(e.target.files);
        e.target.value='';
    }}/><button className="icon-button" type="button" title="添加图片、文件、录音或视频" aria-label="添加附件"
        disabled={locked} onClick={()=>input.current?.click()}><Icon name="plus"/></button></>;
    function render(message:string,finalTurn?:string) {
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
    return {picker,uploads,render,add,has:draft.length>0,blocked:draft.some(u=>!u.id),
        ids:draft.length?draft.map(u=>u.id!):undefined,clear:()=>setDraft([])};
}
