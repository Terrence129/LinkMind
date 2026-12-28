import {useEffect, useState} from 'react';
import {accountFetch} from './api';
import {PreviewImage} from './PreviewImage';
import {Failure, Glyph, Modal} from './im/Controls';
import './im/im.css';

export type Attachment = {type:'image'|'video'|'audio'|'text'|'pdf'|'file'; name:string};
type Source = Attachment & {preview:string; download:string; thumbnail?:string; bytes?:number};

function TextPreview({file,close}:{file:Source;close:()=>void}) {
    const [text,show]=useState<string>();
    const [error,warn]=useState('');
    const [partial,truncate]=useState(false);
    useEffect(()=>{
        const controller=new AbortController();
        void accountFetch(file.preview.slice('/api'.length),{signal:controller.signal,headers:{Range:'bytes=0-'+(Math.min(file.bytes ?? 131072,131072)-1)}})
            .then(async response=>{
                if (!response.ok || !response.headers.get('Content-Type')?.startsWith('text/plain')) throw new Error();
                const count=Number(response.headers.get('Content-Range')?.split('/')[1] ?? file.bytes);
                truncate(count>131072);
                return response.text();
            }).then(show).catch(()=>{if(!controller.signal.aborted) warn('无法预览该文件');});
        return ()=>controller.abort();
    },[file.preview,file.bytes]);
    return <Modal wide title={file.name} close={close}>
        <Failure error={error}/>
        {!error && <pre>{text ?? '正在读取…'}</pre>}
        {partial && <small>仅预览前 128 KB</small>}
        <a href={file.download} download={file.name}>下载文件</a>
    </Modal>;
}

export function MessageAttachment({file,channel=false}:{file:Source;channel?:boolean}) {
    const [show,open]=useState(false);
    const [failed,fail]=useState(false);
    const {name,preview,download,bytes,type}=file;
    if(type==='image') return <PreviewImage className={channel?'channel-thumbnail':''} src={file.thumbnail ?? preview}
        original={preview} alt={name} download={download} name={name} label={channel?'查看大图':'查看原图 '+name}/>;
    const size=bytes && (bytes>=1048576 ? (bytes/1048576).toFixed(1)+' MB' : Math.ceil(bytes/1024)+' KB');
    return <>
        {type==='video' && <video controls playsInline preload="none" aria-label={name} src={preview} onError={()=>fail(true)}/>}
        {type==='audio' && <audio controls preload="none" aria-label={name} src={preview} onError={()=>fail(true)}/>}
        {failed && <small role="status">无法在此浏览器播放，请下载查看</small>}
        <div className="im-file">
            <Glyph name="file"/><span className="im-summary"><strong title={name} dir="auto">{name}</strong>{size && <small>{size}</small>}</span>
            {type==='text' && <button type="button" onClick={()=>open(true)}>预览</button>}
            {type==='pdf' && <a href={preview} target="_blank" rel="noopener noreferrer">查看 PDF</a>}
            <a href={download} download={name} aria-label={'下载 '+name}><Glyph name="download"/></a>
        </div>
        {show && <TextPreview file={file} close={()=>open(false)}/>}
    </>;
}
