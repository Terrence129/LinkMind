import {useEffect, useLayoutEffect, useRef, useState, type FormEvent} from 'react';
import {api, ApiError, errorMessage} from '../api';
import {Player, Recorder, useAudioUrl} from '../Voice';
import {useAnchoredPopup} from '../WorkspaceControls';
import {Failure, Glyph, Modal, Tool} from './Controls';
import {friends, roomPath, summary, write, type Content, type Media, type Message, type Room, type Person, type Session} from './data';

type Pending = {id:string; room:string; membershipVersion:number; epoch:number; content:Content; file?:File; reduce?:boolean; error?:string; upload?:boolean; uncertain?:boolean};

const storageKey=(owner:string)=>'linkmind.pending.'+owner+'.im.';
const draftKey=(owner:string,room:Room)=>storageKey(owner)+'draft.'+room.id+'.'+room.membershipVersion;
function stored<T>(key:string):T|undefined {
    try {return JSON.parse(sessionStorage.getItem(key) ?? 'null') ?? undefined;}
    catch {return undefined;}
}
function remember(key:string,data?:unknown) {
    try {if (data) sessionStorage.setItem(key,JSON.stringify(data)); else sessionStorage.removeItem(key);}
    catch { /* Restricted storage still permits in-memory retries. */ }
}

async function smallerImage(file:File) {
    const image=await createImageBitmap(file);
    try {
        const scale=Math.min(1,1600/Math.max(image.width,image.height));
        const canvas=document.createElement('canvas');
        canvas.width=Math.max(1,Math.round(image.width*scale));
        canvas.height=Math.max(1,Math.round(image.height*scale));
        canvas.getContext('2d')!.drawImage(image,0,0,canvas.width,canvas.height);
        const data=await new Promise<Blob|null>(done=>canvas.toBlob(done,file.type,.83));
        if(!data)throw new ApiError(400,'无法处理图片，请重新选择原图');
        return new File([data],file.name,{type:data.type});
    } finally {image.close();}
}

// Submit only on a user action. Reopening the tab can check an uncertain receipt, never dispatch it.
export function useOutbox(owner:string,refresh:()=>void,rooms?:Room[]) {
    const key=storageKey(owner)+'receipts';
    const [queued,update]=useState<Pending[]>(()=>stored<Pending[]>(key) || []);
    const pending=useRef(new Map<string,AbortController>());
    const restored=useRef(false);
    const current=new Map(rooms?.map(r=>[r.id,r.membershipVersion]));
    const items=queued.filter(i=>current.has(i.room) && current.get(i.room)===i.membershipVersion);
    function forget(id:string) {
        pending.current.get(id)?.abort();
        update(items=>items.filter(item=>item.id!==id));
    }
    useEffect(()=>{
        if(!rooms)return;
        for (const item of queued) {
            if (!items.includes(item)) forget(item.id);
            else if (!restored.current && item.uncertain) void check(item);
        }
        restored.current=true;
    },[rooms]);
    // A room ID may remain present throughout a leave/rejoin on a second device.
    useEffect(()=>{
        if (!rooms) return;
        const valid=new Set(rooms.map(r=>draftKey(owner,r)));
        try {
            for (const k of Object.keys(sessionStorage))
                if (k.startsWith(storageKey(owner)+'draft.') && !valid.has(k)) remember(k);
        } catch { /* Saving and restoring in-memory drafts still works. */ }
    },[owner,rooms?.map(r=>r.id+'.'+r.membershipVersion).join()]);
    useEffect(()=>{
        const receipts=queued.filter(i=>!i.upload).map(({id,room,membershipVersion,epoch,content})=>({id,room,membershipVersion,epoch,content,uncertain:true,error:'发送结果待核对'}));
        remember(key,receipts.length ? receipts:undefined);
    },[queued,key]);
    useEffect(()=>()=>pending.current.forEach(controller=>controller.abort()),[]);
    async function check(item:Pending) {
        if (pending.current.has(item.id)) return;
        const controller=new AbortController();
        pending.current.set(item.id,controller);
        try {
            const sent=await api<Message[]>(roomPath(item.room)+'/sent/'+encodeURIComponent(item.id),{signal:controller.signal});
            if(sent.length) forget(item.id);
            else update(prev=>prev.map(i=>i.id===item.id?{...i,uncertain:false,error:'暂未查到回执'}:i));
        } catch(e) {
            if(e instanceof ApiError && [403,404].includes(e.status)) forget(item.id);
        } finally {
            pending.current.delete(item.id);
            refresh();
        }
    }
    async function send(item:Pending) {
        if (pending.current.has(item.id)) return;
        const controller=new AbortController();
        pending.current.set(item.id,controller);
        const {signal}=controller;
        const content={...item.content};
        let submitted=false;
        update(prev=>[...prev.filter(i=>i.id!==item.id), {...item,error:undefined,upload:!!item.file && !content.attachmentId}]);
        try {
            if (item.file && !content.attachmentId) {
                const body=new FormData();
                body.set('file',item.reduce ? await smallerImage(item.file):item.file);
                const media=await api<Media>('/im/media',{method:'POST',body,signal},180000);
                content.attachmentId=media.id;
                update(prev=>prev.map(i=>i.id===item.id?{...i,content,upload:false}:i));
            }
            if (signal.aborted) return;
            submitted=true;
            await api<Message>(roomPath(item.room)+'/messages',{method:'POST',signal,
                headers:{'Content-Type':'application/json'},body:JSON.stringify({...content,epoch:item.epoch,clientId:item.id})});
            forget(item.id);
        } catch (failure) {
            const uncertain=submitted && (!(failure instanceof ApiError) || failure.status>=500);
            if (!signal.aborted) update(prev=>prev.map(i=>i.id===item.id ? {...i,content,uncertain,
                error:uncertain?'发送结果待核对':errorMessage(failure)} : i));
        } finally {
            pending.current.delete(item.id);
            refresh();
        }
    }
    return {items,forget,send,check};
}

// Serialize draft writes. A different device may have advanced the version while this tab was offline.
function useDraft(room:Room,owner:string,refresh:()=>void) {
    const key=draftKey(owner,room);
    const [resume]=useState(()=>stored<{text:string;version:number;epoch:number}>(key));
    const [text,show]=useState(resume?.text ?? room.draft);
    const [problem,warn]=useState('');
    const local=useRef({text,saved:room.draft,version:resume?.version ?? room.draftVersion,saving:false,conflict:false});
    const timer=useRef<number>(undefined);
    async function flush() {
        const d=local.current;
        if (d.saving || d.conflict || d.saved===d.text) return;
        const submitted=d.text;
        d.saving=true;
        try {
            const result=await write<{draftVersion:number}>(roomPath(room.id),{draft:submitted,draftVersion:d.version,membershipVersion:room.membershipVersion},'PATCH');
            d.version=result.draftVersion;
            d.saved=submitted;
            if(stored<{text:string}>(key)?.text===submitted)remember(key);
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
        if(resume)save();
        window.addEventListener('pagehide',save);
        return ()=>{clearTimeout(timer.current);window.removeEventListener('pagehide',save);save();};
    },[]);
    function edit(value:string) {
        local.current.text=value;
        remember(key,!local.current.saving && value===local.current.saved?undefined:
            {text:value,version:local.current.version,epoch:room.epoch});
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
        if (!keep) {remember(key);d.text=room.draft;show(d.text);}
        warn('');
        void flush();
    }
    return {text,edit,epoch:resume?.epoch ?? room.epoch,issue:problem && <div className="im-error" role="alert">{problem}
        {local.current.conflict ? <><button onClick={()=>adopt(false)}>使用云端草稿</button>
            <button onClick={()=>adopt(true)}>保留本机草稿</button></> : <button onClick={flush}>重试</button>}
    </div>};
}

type Extra='CARD'|'LINK'|'LOCATION';
function ExtraContent({kind,session,send,close}:{kind:Extra; session:Session; send:(content:Content)=>boolean; close:()=>void}) {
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
        let content:Content;
        if (kind==='LINK') {
            const url=new URL(String(fields.get('url')));
            if (!['https:','http:'].includes(url.protocol) || url.username || url.password) return warn('请使用不含账号信息的 http 或 https 链接。');
            content={kind,url:url.href,text};
        } else if (kind==='LOCATION') content={kind,text,latitude:Number(latitude),longitude:Number(longitude)};
        else content={kind,cardOwner:String(fields.get('owner')),cardKind:fields.get('kind')==='AGENT'?'AGENT':'HUMAN'};
        if (send(content)) close();
        else warn('会话成员或助手授权已变化，请返回消息页重新核对。');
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
    session:Session; room:Room; agents:(Person & {media:boolean;version:number})[]; reply?:Message; dismiss:()=>void; outbox:ReturnType<typeof useOutbox>; sent:()=>void;
}) {
    const [target,address]=useState<Person & {version:number}>();
    const draft=useDraft(room,session.me.owner,session.refresh);
    const [epoch,review]=useState(draft.epoch);
    const editor=useRef<HTMLTextAreaElement>(null);
    const picker=useRef<HTMLInputElement>(null);
    const [file,attach]=useState<File>();
    const [original,setOriginal]=useState(true);
    const [recording,record]=useState(false);
    const [extra,show]=useState<Extra>();
    const [audio,voice]=useState(false);
    const [error,warn]=useState('');
    const [drag,hover]=useState(false);
    const link=useAudioUrl(file);
    const more=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const faces=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const type=audio?'VOICE':file?.type.startsWith('image/')?'IMAGE':file?.type.startsWith('video/')?'VIDEO':'FILE';
    const recipient=target?.owner ?? (reply?.senderKind==='AGENT'?reply.owner:undefined);
    const permission=agents.find(p=>p.owner===recipient);
    const restriction=target && target.version!==permission?.version?'助手授权已变化，请取消提及后重新选择。':
        recipient && file && !permission?.media?'该 Agent 未获附件权限，请移除附件或取消提及和引用。':'';
    const pending=outbox.items.filter(i=>i.room===room.id);
    const composing=!!(draft.text || target || file || recording || extra || reply);
    const changed=composing && epoch!==room.epoch;
    useEffect(()=>{if (!composing) review(room.epoch);},[composing,room.epoch]);
    useLayoutEffect(()=>{
        const area=editor.current;
        if (area) {area.style.height='auto';area.style.height=area.scrollHeight+'px';}
    },[draft.text,recording]);
    useEffect(()=>{if(reply) editor.current?.focus();},[reply?.id]);
    function choose(files:FileList | null) {
        if (!files?.length) return;
        if (files.length!==1) return warn('请每次选择一个附件。');
        attach(files[0]);voice(false);setOriginal(true);warn('');
    }
    function dispatch(content:Content,attachment?:File) {
        if (restriction || changed) return false;
        void outbox.send({id:crypto.randomUUID(),room:room.id,membershipVersion:room.membershipVersion,epoch:room.epoch,
            content:{...content,replyId:reply?.id,agentOwner:target?.owner,agentGrantVersion:target?.version},file:attachment,reduce:type==='IMAGE' && !original});
        address(undefined);dismiss();sent();
        return true;
    }
    function send() {
        if (restriction || (!draft.text.trim() && !file)) return;
        const text=draft.text;
        if (!dispatch({kind:file ? type : emoji.includes(text)?'EMOJI':'TEXT',text},file)) return;
        attach(undefined);voice(false);draft.edit('');warn('');
        editor.current?.focus();
    }
    if (!room.canSend) return <p className="im-note">当前无法发送消息，可在聊天信息中查看联系人。</p>;
    return <div className="im-foot">
        <div className="im-queue">
            {pending.map(item=><div key={item.id} className="im-line">
                <small className="im-grow">{item.file?.name || item.content.text || item.content.url || '消息'}</small>
                {item.error ? <><span role="alert">{item.error}</span>{item.uncertain ? <button onClick={()=>outbox.check(item)}>核对回执</button> :
                    item.epoch!==room.epoch || (item.content.agentOwner && item.content.agentGrantVersion!==agents.find(g=>g.owner===item.content.agentOwner)?.version)
                        ? <span>成员或授权已变化，请重新发送。</span> : <button onClick={()=>outbox.send(item)}>重试发送</button>}
                    <Tool name="close" label="移除失败消息" onClick={()=>outbox.forget(item.id)}/></> : item.upload ? <><span role="status">正在上传…</span>
                    <button onClick={()=>outbox.forget(item.id)}>取消上传</button></> : <span role="status">正在发送…</span>}
            </div>)}
        </div>
        {draft.issue}
        {changed && <div role="alert" className="im-error">会话成员已变化，请核对接收人。
            <button onClick={()=>review(room.epoch)}>确认发给当前 {room.memberCount} 人</button></div>}
        <Failure error={restriction || error}/>
        <div className="im-compose"  data-drag={drag || undefined} onDragOver={e=>{e.preventDefault();hover(true);}}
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
                    {['image/png','image/jpeg'].includes(file.type) && typeof createImageBitmap!=='undefined' &&
                        <label className="im-original"><input type="checkbox" checked={original} onChange={e=>setOriginal(e.target.checked)}/>原图</label>}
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
                            <Glyph name="agent"/>@{p.agent.name} · Agent 属于 @{p.username}{p.media?' · 可读附件':''}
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
                    <Tool name="send" label="发送消息" className="icon-button im-send" disabled={changed || !!restriction || (!draft.text.trim() && !file)} onClick={send}/>
                </div>
                {extra && <ExtraContent session={session} kind={extra} send={dispatch} close={()=>show(undefined)}/>}
            </>}
        </div>
    </div>;
}
