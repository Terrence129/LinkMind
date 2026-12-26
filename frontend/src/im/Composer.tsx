import {useEffect, useLayoutEffect, useRef, useState, type FormEvent} from 'react';
import {api, ApiError, errorMessage} from '../api';
import {Player, Recorder, useAudioUrl} from '../Voice';
import {useAnchoredPopup} from '../WorkspaceControls';
import {Failure, Glyph, Modal, Tool} from './Controls';
import {friends, roomPath, summary, write, type Content, type Media, type Message, type Room, type Person, type Session} from './data';

type Pending = {id:string; room:string; content:Content; file?:File; error?:string};

// Retain the same client ID and destination from submit through retry, even across room changes.
export function useOutbox(refresh:()=>void) {
    const [items,update]=useState<Pending[]>([]);
    const pending=useRef(new Map<string,AbortController>());
    useEffect(()=>()=>pending.current.forEach(controller=>controller.abort()),[]);
    function forget(id:string) {
        pending.current.get(id)?.abort();
        update(items=>items.filter(item=>item.id!==id));
    }
    async function send(item:Pending) {
        if (pending.current.has(item.id)) return;
        const controller=new AbortController();
        pending.current.set(item.id,controller);
        const {signal}=controller;
        const content={...item.content};
        update(prev=>[...prev.filter(i=>i.id!==item.id), {...item,error:undefined}]);
        try {
            if (item.file && !content.attachmentId) {
                const body=new FormData();
                body.set('file',item.file);
                const media=await api<Media>('/im/media',{method:'POST',body,signal},180000);
                content.attachmentId=media.id;
            }
            if (signal.aborted) return;
            await api<Message>(roomPath(item.room)+'/messages',{method:'POST',signal,
                headers:{'Content-Type':'application/json'},body:JSON.stringify({...content,clientId:item.id})});
            forget(item.id);
        } catch (failure) {
            if (!signal.aborted) update(prev=>prev.map(i=>i.id===item.id ? {...i,content,error:errorMessage(failure)} : i));
        } finally {
            pending.current.delete(item.id);
            refresh();
        }
    }
    return {items,forget,send};
}

// Serialize draft writes. A different device may have advanced the version while this tab was offline.
function useDraft(room:Room,refresh:()=>void) {
    const [text,show]=useState(room.draft);
    const [problem,warn]=useState('');
    const local=useRef({text:room.draft,saved:room.draft,version:room.draftVersion,saving:false,conflict:false});
    const timer=useRef<number>(undefined);
    async function flush() {
        const d=local.current;
        if (d.saving || d.conflict || d.saved===d.text) return;
        const submitted=d.text;
        d.saving=true;
        try {
            const result=await write<{draftVersion:number}>(roomPath(room.id),{draft:submitted,draftVersion:d.version},'PATCH');
            d.version=result.draftVersion;
            d.saved=submitted;
            warn('');
            refresh();
        } catch (e) {
            d.conflict=e instanceof ApiError && e.status===409;
            warn(d.conflict?'另一台设备更新了草稿。':'草稿尚未同步。');
            refresh();
        } finally {
            d.saving=false;
            if (submitted!==d.text) void flush();
        }
    }
    useEffect(()=>{
        const d=local.current;
        if (room.draftVersion<=d.version || d.saving) return;
        if (d.text!==d.saved && d.text!==room.draft) {
            d.conflict=true;
            warn('另一台设备更新了草稿。');
            return;
        }
        adopt(false);
    },[room.draftVersion]);
    useEffect(()=>{
        const save=()=>void flush();
        window.addEventListener('pagehide',save);
        return ()=>{clearTimeout(timer.current);window.removeEventListener('pagehide',save);save();};
    },[]);
    function edit(value:string) {
        local.current.text=value;
        show(value);
        clearTimeout(timer.current);
        if (!value) void flush();
        else timer.current=window.setTimeout(flush,650);
    }
    function adopt(keep:boolean) {
        const d=local.current;
        d.version=room.draftVersion;
        d.saved=room.draft;
        d.conflict=false;
        if (!keep) {d.text=room.draft;show(d.text);}
        warn('');
        void flush();
    }
    return {text,edit,issue:problem && <div className="im-error" role="alert">{problem}
        {local.current.conflict ? <><button onClick={()=>adopt(false)}>使用云端草稿</button>
            <button onClick={()=>adopt(true)}>保留本机草稿</button></> : <button onClick={flush}>重试</button>}
    </div>};
}

type Extra='CARD'|'LINK'|'LOCATION';
function ExtraContent({kind,session,send,close}:{kind:Extra; session:Session; send:(content:Content)=>void; close:()=>void}) {
    const [problem,warn]=useState('');
    const [locating,wait]=useState(false);
    const [latitude,lat]=useState('');
    const [longitude,lon]=useState('');
    function position() {
        wait(true);
        navigator.geolocation.getCurrentPosition(p=>{
            lat(String(p.coords.latitude));lon(String(p.coords.longitude));wait(false);warn('');
        },()=>{warn('无法获取定位，可以手动填写坐标。');wait(false);},{timeout:8000});
    }
    function submit(e:FormEvent<HTMLFormElement>) {
        e.preventDefault();
        const fields=new FormData(e.currentTarget);
        const text=String(fields.get('text') || '');
        if (kind==='LINK') {
            const url=new URL(String(fields.get('url')));
            if (!['https:','http:'].includes(url.protocol) || url.username || url.password) return warn('请使用不含账号信息的 http 或 https 链接。');
            send({kind,url:url.href,text});
        } else if (kind==='LOCATION') send({kind,text,latitude:Number(latitude),longitude:Number(longitude)});
        else send({kind,cardOwner:String(fields.get('owner')),cardKind:fields.get('kind')==='AGENT'?'AGENT':'HUMAN'});
        close();
    }
    return <Modal title={'发送'+{CARD:'名片',LOCATION:'位置',LINK:'链接'}[kind]} close={close}>
        <form className="im-stack" onSubmit={submit}>
            {kind==='LINK' && <>
                <label>网址<input data-focus name="url" required type="url" placeholder="https://"/></label>
                <label>标题<input name="text" maxLength={200}/></label>
            </>}
            {kind==='LOCATION' && <>
                <label>地点名称<input data-focus name="text" maxLength={200} required/></label>
                <div className="im-line">
                    <label>纬度<input required type="number" min={-90} max={90} step="any" value={latitude} onChange={e=>lat(e.target.value)}/></label>
                    <label>经度<input required type="number" min={-180} max={180} step="any" value={longitude} onChange={e=>lon(e.target.value)}/></label>
                </div>
                {navigator.geolocation && <button type="button" disabled={locating} onClick={position}>{locating?'定位中…':'填入我的位置'}</button>}
            </>}
            {kind==='CARD' && <>
                <label>联系人<select data-focus name="owner">{[session.me,...friends(session).map(c=>c.peer)].map(p=>
                    <option key={p.owner} value={p.owner}>{p.human.name} · @{p.username}</option>)}</select></label>
                <label>名片身份<select name="kind"><option value="HUMAN">个人</option><option value="AGENT">私人 Agent</option></select></label>
            </>}
            <Failure error={problem}/>
            <button className="im-primary" disabled={locating}>发送</button>
        </form>
    </Modal>;
}

const emoji='😀 😄 🥹 😅 😂 🤣 😊 🥰 😘 🤓 😎 🤩 🥳 🙂 🤔 🤫 😴 😪 😭 😤 🤯 😱 🫡 🙈 👍 👏 💪 🤝 🙌 🫶 🙏 👌 👋 ✌️ 🫰 🤞 ❤️ 💚 💙 💜 ✨ 🌻 🌈 ☀️ 🌙 ⭐ 🎉 🎁 💡 📍 🔥 🚀 🎂 ☕ 🍵 🍰 🐶 🐱 🐼 🌱'.split(' ');

export function Composer({session,room,agents,reply,dismiss,outbox,sent}:{
    session:Session; room:Room; agents:Person[]; reply?:Message; dismiss:()=>void; outbox:ReturnType<typeof useOutbox>; sent:()=>void;
}) {
    const [target,address]=useState<Person>();
    const draft=useDraft(room,session.refresh);
    const editor=useRef<HTMLTextAreaElement>(null);
    const picker=useRef<HTMLInputElement>(null);
    const [file,attach]=useState<File>();
    const [recording,record]=useState(false);
    const [extra,show]=useState<Extra>();
    const [audio,voice]=useState(false);
    const [error,warn]=useState('');
    const [drag,hover]=useState(false);
    const link=useAudioUrl(file);
    const more=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const faces=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const type=audio?'VOICE':file?.type.startsWith('image/')?'IMAGE':file?.type.startsWith('video/')?'VIDEO':'FILE';
    const pending=outbox.items.filter(i=>i.room===room.id);
    useLayoutEffect(()=>{
        const area=editor.current;
        if (area) {area.style.height='auto';area.style.height=area.scrollHeight+'px';}
    },[draft.text,recording]);
    useEffect(()=>{if(reply) editor.current?.focus();},[reply?.id]);
    function choose(files:FileList | null) {
        if (!files?.length) return;
        if (files.length!==1) return warn('请每次选择一个附件。');
        attach(files[0]);voice(false);warn('');
    }
    function dispatch(content:Content,attachment?:File) {
        void outbox.send({id:crypto.randomUUID(),room:room.id,content:{...content,replyId:reply?.id,agentOwner:target?.owner},file:attachment});
        address(undefined);dismiss();sent();
    }
    function send() {
        if (!draft.text.trim() && !file) return;
        const text=draft.text.trim();
        dispatch({kind:file ? type : emoji.includes(text)?'EMOJI':'TEXT',text},file);
        attach(undefined);voice(false);draft.edit('');warn('');
        editor.current?.focus();
    }
    if (!room.canSend) return <p className="im-note">当前无法发送消息，可在聊天信息中查看联系人。</p>;
    return <div className="im-foot">
        <div className="im-queue">
            {pending.map(item=><div key={item.id} className="im-line">
                <small className="im-grow">{item.file?.name || item.content.text || item.content.url || '消息'}</small>
                {item.error ? <><span role="alert">{item.error}</span><button onClick={()=>outbox.send(item)}>重试发送</button>
                    <Tool name="close" label="移除失败消息" onClick={()=>outbox.forget(item.id)}/></> : <span role="status">正在发送…</span>}
            </div>)}
        </div>
        {draft.issue}
        <Failure error={error}/>
        <div className="im-compose" data-drag={drag || undefined} onDragOver={e=>{e.preventDefault();hover(true);}}
            onDragLeave={()=>hover(false)} onDrop={e=>{e.preventDefault();hover(false);choose(e.dataTransfer.files);}}>
            {target && <div className="im-line"><small className="im-grow">@{target.agent.name} · Agent 属于 @{target.username}</small>
                <Tool name="close" label="取消提及" onClick={()=>address(undefined)}/></div>}
            {reply && <div className="im-line"><small className="im-grow">{reply.sender.name} · {summary(reply)}</small>
                <Tool name="close" label="取消引用" onClick={dismiss}/></div>}
            {recording ? <Recorder limit={120} title="正在录音" cancel={()=>record(false)} done={blob=>{
                record(false);voice(true);attach(new File([blob],'语音.wav',{type:blob.type}));
            }}/> : <>
                {file && <div className="im-line">
                    {type==='IMAGE' && link && <img alt="待发送图片" src={link}/>}
                    {audio && link ? <Player src={link} label="录音"/> : <small className="im-grow">{file.name} · {Math.ceil(file.size/1024)} KB</small>}
                    <Tool name="close" label="移除附件" onClick={()=>{attach(undefined);voice(false);}}/>
                </div>}
                <textarea rows={1} ref={editor} aria-label="输入消息" placeholder={file?'添加说明…':'输入消息…'} maxLength={10000} value={draft.text}
                    onChange={e=>draft.edit(e.target.value)} onPaste={e=>{if(e.clipboardData.files.length){e.preventDefault();choose(e.clipboardData.files);}}}
                    onKeyDown={e=>{if(e.key==='Enter' && !e.shiftKey && !e.nativeEvent.isComposing && e.keyCode!==229){e.preventDefault();send();}}}/>
                <div className="im-tools">
                    <input ref={picker} type="file" hidden onChange={e=>{choose(e.target.files);e.target.value='';}}/>
                    <button type="button" ref={more.anchor} className="icon-button" aria-label="更多发送方式" title="更多发送方式"
                        aria-expanded={more.open} onClick={()=>more.open?more.close():more.show()}><Glyph name="plus"/></button>
                    <div ref={more.popup} popover="auto" className="anchored-popup im-options" onToggle={more.sync}>
                        {agents.map(p=><button key={p.owner} onClick={()=>{more.close();address(p);editor.current?.focus();}}>
                            <Glyph name="agent"/>@{p.agent.name} · Agent 属于 @{p.username}
                        </button>)}
                        <button onClick={()=>{more.close();picker.current!.accept='';picker.current!.click();}}><Glyph name="file"/>文件</button>
                        {(['LINK','LOCATION','CARD'] as const).map(k=><button key={k} onClick={()=>{more.close();show(k);}}>
                            <Glyph name={k==='LINK'?'link':k==='LOCATION'?'location':'person'}/>{{LINK:'链接',LOCATION:'位置',CARD:'名片'}[k]}</button>)}
                    </div>
                    <button type="button" ref={faces.anchor} className="icon-button" aria-label="选择表情" title="选择表情"
                        aria-expanded={faces.open} onClick={()=>faces.open?faces.close():faces.show()}><Glyph name="smile"/></button>
                    <div ref={faces.popup} popover="auto" className="anchored-popup im-emojis" onToggle={faces.sync}>
                        {emoji.map(face=><button key={face} onClick={()=>{
                            const field=editor.current!;
                            field.setRangeText(face,field.selectionStart,field.selectionEnd,'end');
                            draft.edit(field.value.slice(0,10000));
                            faces.close();field.focus();
                        }}>{face}</button>)}
                    </div>
                    <Tool name="image" label="图片和视频" onClick={()=>{picker.current!.accept='image/*,video/*';picker.current!.click();}}/>
                    {typeof MediaRecorder!=='undefined' && <Tool name="mic" label="录制语音" disabled={!!file} onClick={()=>record(true)}/>}
                    <Tool name="send" label="发送消息" className="icon-button im-send" disabled={!draft.text.trim() && !file} onClick={send}/>
                </div>
                {extra && <ExtraContent session={session} kind={extra} send={dispatch} close={()=>show(undefined)}/>}
            </>}
        </div>
    </div>;
}
