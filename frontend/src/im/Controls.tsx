import {useLayoutEffect, useRef, type ComponentProps, type ReactNode} from 'react';
import {Icon} from '../WorkspaceControls';
import {formatDateTime} from '../dateTime';
import type {Card} from './data';

const shapes = {
    pin:'M7 3h10M8 3v7l-3 4v1h14v-1l-3-4V3M12 15v6',
    mute:'M4 3l16 18M6 8c-.6 2-.3 6-2 8v1h12M18 13c0-5-1-9-6-9l-2 .4M10 20q2 2 4 0',
    smile:'M3 12a9 9 0 1 1 18 0 9 9 0 1 1-18 0M8 14q4 5 8 0M9 9v.7M15 9v.7',
    image:'M5 4h14a1.5 1.5 0 0 1 1.5 1.5v13A1.5 1.5 0 0 1 19 20H5a1.5 1.5 0 0 1-1.5-1.5v-13A1.5 1.5 0 0 1 5 4ZM4 17l5-5 4 4 3-3 4 4M14 8a1 1 0 1 0 2 0 1 1 0 1 0-2 0',
    file:'M13 3H6v18h12V8l-5-5v6h5M9 13h6M9 17h4',
    mic:'M9 6a3 3 0 1 1 6 0v6a3 3 0 1 1-6 0ZM5 11a7 7 0 0 0 14 0M12 18v3',
    link:'M12 7l2-2a4 4 0 0 1 6 6l-3 3a4 4 0 0 1-6 0M12 17l-2 2a4 4 0 0 1-6-6l3-3a4 4 0 0 1 6 0',
    location:'M12 21C3 13 3 9 6 5a8 8 0 0 1 12 0c3 4 3 8-6 16Zm-2-12a2 2 0 1 1 4 0 2 2 0 0 1-4 0',
    agent:'M11 3c1.2 6.5 2.5 7.8 9 9-6.5 1.2-7.8 2.5-9 9-1.2-6.5-2.5-7.8-9-9 6.5-1.2 7.8-2.5 9-9ZM19 2v5m-2.5-2.5h5',
    download:'M12 3v12m-5-5 5 5 5-5M4 15v5h16v-5',
    chat:'M21 11.5a8.5 8.5 0 0 1-8.5 8.5H11l-6 1 1-4A8.5 8.5 0 0 1 12 3h.5A8.5 8.5 0 0 1 21 11.5ZM8 10h8m-8 4h5',
};
type SymbolName = keyof typeof shapes | ComponentProps<typeof Icon>['name'];
export function Glyph({name}:{name:SymbolName}) {
    if (!(name in shapes)) return <Icon name={name as ComponentProps<typeof Icon>['name']}/>;
    return <svg aria-hidden="true" className="workspace-icon" viewBox="0 0 24 24"><path d={shapes[name as keyof typeof shapes]}/></svg>;
}

export function Tool({name,label,...rest}:{name:SymbolName; label:string} & ComponentProps<'button'>) {
    return <button type="button" className="icon-button" title={label} aria-label={label} {...rest}><Glyph name={name}/></button>;
}

export function Avatar({card,group,agent,identity}:{card?:Card; group?:string; agent?:boolean;identity?:string}) {
    const name = card?.name || group || '';
    const color = Array.from(identity || name).reduce((seed,ch)=>(seed*31+ch.codePointAt(0)!)%360,0);
    return <span aria-hidden="true" className="im-avatar" style={{'--im-hue':color} as React.CSSProperties} data-agent={agent || undefined}>
        {group ? <Glyph name="group"/> : card?.avatar || (agent ? <Glyph name="agent"/> : Array.from(name)[0])}
    </span>;
}

export function Modal({title,close,children,wide=false}:{title:string; close:()=>void; children:ReactNode; wide?:boolean}) {
    const ref = useRef<HTMLDialogElement>(null);
    useLayoutEffect(() => {
        const dialog=ref.current!;
        dialog.showModal();
        dialog.querySelector<HTMLElement>('[data-focus]')?.focus();
        return () => dialog.close();
    },[]);
    return <dialog ref={ref} aria-label={title} className={'im-modal'+(wide?' im-wide':'')}
        onCancel={e=>{e.stopPropagation();e.preventDefault();close();}}
        onClick={e=>{e.stopPropagation();if(e.target===ref.current) close();}}>
        <div className="im-sheet">
            <header><h2>{title}</h2><Tool name="close" label="关闭" onClick={close}/></header>
            <div className="im-body">{children}</div>
        </div>
    </dialog>;
}
export function Failure({error,retry}:{error?:string; retry?:()=>void}) {
    return error ? <div className="im-error" role="alert">{error} {retry && <button type="button" onClick={retry}>重试</button>}</div> : null;
}
export function Stamp({iso}:{iso:string}) {
    const date = new Date(iso);
    const today = date.toDateString() === new Date().toDateString();
    return <time dateTime={iso} title={formatDateTime(iso)}>{today ? date.toLocaleTimeString('zh-CN',{hour:'2-digit',minute:'2-digit'})
        : date.toLocaleDateString('zh-CN',{month:'numeric',day:'numeric'})}</time>;
}
