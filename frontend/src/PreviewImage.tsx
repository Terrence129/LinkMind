import {useLayoutEffect, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import {Icon} from './WorkspaceControls';
import './preview-image.css';

type Picture = {src:string; original?:string; alt:string; download?:string | false; name?:string};

export function PreviewImage({src,original,alt,download=src,name,label,className='',imageClass,onError}: Picture & {
    label?:string; className?:string; imageClass?:string; onError?:()=>void;
}) {
    const [opened,setOpened] = useState<string>();
    const [failed,setFailed] = useState<string>();
    if (failed===src) return <>
        <button type="button" className="image-retry" onClick={() => setFailed(undefined)}>图片暂不可用，点击重试</button>
        {download && download!==src && <a href={download} download={name || true}>下载附件</a>}
    </>;
    return <>
        <button type="button" className={'image-trigger '+className} aria-label={label || '预览'+alt}
            onClick={() => setOpened(src)}>
            <img src={src} alt={alt} className={imageClass} loading="lazy" decoding="async"
                onError={() => onError ? onError() : setFailed(src)}/>
        </button>
        {opened===src && createPortal(<ImageViewer src={original || src} alt={alt} download={download} name={name}
            close={() => setOpened(undefined)}/>,document.body)}
    </>;
}

function ImageViewer({src, alt, download, name, close}: Picture & {close:()=>void}) {
    const dialog = useRef<HTMLDialogElement>(null);
    const stage = useRef<HTMLDivElement>(null);
    const [width,setWidth] = useState<number>();
    const [failed,setFailed] = useState(false);
    const [zoom,setZoom] = useState(1);
    useLayoutEffect(() => {
        const box = stage.current;
        if (box) box.scrollTo((box.scrollWidth-box.clientWidth)/2, (box.scrollHeight-box.clientHeight)/2);
    }, [zoom]);
    useLayoutEffect(() => { dialog.current?.showModal(); }, []);
    return <dialog className="image-viewer" ref={dialog} aria-label="图片预览" onCancel={event => event.stopPropagation()}
        onClose={event => {event.stopPropagation(); close();}}>
        <div ref={stage} className="image-viewer-stage" onClick={e => { if (e.target===e.currentTarget) dialog.current?.close(); }}>
            {failed ? <span role="status">图片暂不可用</span> :
                <img src={src} alt={alt} onError={() => setFailed(true)}
                    onLoad={event => setWidth(event.currentTarget.naturalWidth)}
                    style={{maxWidth:zoom*100+'%',maxHeight:zoom*100+'%',width:width && width*zoom}}
                    onDoubleClick={() => setZoom(zoom===1 ? 2 : 1)}/>}
        </div>
        <div className="image-viewer-controls">
            <button type="button" aria-label="缩小" disabled={failed || zoom<=1} onClick={() => setZoom(zoom-.5)}>−</button>
            <button type="button" disabled={failed} onClick={() => setZoom(1)}>适应窗口</button>
            <button type="button" aria-label="放大" disabled={failed || zoom>=4} onClick={() => setZoom(zoom+.5)}>+</button>
            {download && <a href={download} download={name || true}>下载</a>}
            <button type="button" aria-label="关闭预览" onClick={() => dialog.current?.close()}><Icon name="close"/></button>
        </div>
    </dialog>;
}
