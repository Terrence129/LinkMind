import {useEffect, useLayoutEffect, useRef, useState, type FormEvent, type ReactNode} from 'react';
import {api, ApiError, errorMessage} from '../api';
import {Player, Recorder, useAudioUrl} from '../Voice';
import {useAnchoredPopup} from '../WorkspaceControls';
import {Avatar, Failure, Glyph, Modal, Tool} from './Controls';
import {friends, roomPath, summary, type AgentAddress, type Content, type Media, type Message, type Room, type Person, type Session} from './data';
import {draftKey, remember, storageKey, stored, useDraft} from './draft';

type Pending = {id:string; room:string; membershipVersion:number; epoch:number; content:Content; file?:File; reselect?:string; reduce?:boolean; error?:string; upload?:boolean; uncertain?:boolean};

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
    const membership=rooms?.map(r=>r.id+'.'+r.membershipVersion).join();
    const items=queued.filter(i=>current.has(i.room) && current.get(i.room)===i.membershipVersion);
    function forget(id:string) {
        pending.current.get(id)?.abort();
        update(items=>items.filter(item=>item.id!==id));
    }
    useLayoutEffect(()=>{
        if(!rooms)return;
        for (const item of queued) {
            if (!items.includes(item)) forget(item.id);
            else if (!restored.current && item.uncertain) void check(item);
        }
        restored.current=true;
    },[rooms]);
    // A room ID may remain present throughout a leave/rejoin on a second device.
    useLayoutEffect(()=>{
        if (!rooms) return;
        const valid=new Set(rooms.map(r=>draftKey(owner,r)));
        try {
            for (const k of Object.keys(sessionStorage))
                if (k.startsWith(storageKey(owner)+'draft.') && !valid.has(k)) remember(k);
        } catch { /* Saving and restoring in-memory drafts still works. */ }
    },[owner,membership]);
    useLayoutEffect(()=>{
        if (!rooms) return;
        // Keep the caption and the original recipient evidence. A File cannot survive a reload.
        const receipts=items.map(({id,room,membershipVersion,epoch,content,file,reselect,reduce})=>{
            const receipt={id,room,membershipVersion,epoch,content};
            if (!content.attachmentId && (file || reselect))
                return {...receipt,reselect:file?.name || reselect,reduce,error:'请重新选择附件'};
            return {...receipt,uncertain:true,error:'发送结果待核对'};
        });
        remember(key,receipts.length ? receipts:undefined);
    },[queued,key,membership]);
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
        if (pending.current.has(item.id) || item.reselect) return;
        const controller=new AbortController();
        pending.current.set(item.id,controller);
        const {signal}=controller;
        const content={...item.content};
        let submitted=false;
        update(prev=>[...prev.filter(i=>i.id!==item.id), {...item,error:undefined,upload:!!item.file && !content.attachmentId}]);
        try {
            if (item.file && !content.attachmentId) {
                const body=new FormData();
                body.set('roomId',item.room);
                body.set('epoch',String(item.epoch));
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

function ResumeUpload({item,room,roster,ready,agent,close,send}:{
    item:Pending;room:Room;roster:ReactNode;ready:boolean;agent?:AgentAddress;close:()=>void;send:(item:Pending)=>void;
}) {
    const [epoch]=useState(room.epoch);
    const [file,select]=useState<File>();
    const [approved,confirm]=useState(item.epoch===epoch);
    const [ordinary,skip]=useState(false);
    const stale=room.epoch!==epoch;
    const address=!!item.content.agentOwner && !ordinary;
    const disabled=stale || !file || !approved || !ready || (address && !agent?.media);
    function resume() {
        if (disabled || !file) return;
        const content={...item.content,kind:fileKind(file)};
        if (ordinary) {
            delete content.agentOwner;
            delete content.agentGrantVersion;
            delete content.agentAudienceRevision;
        }
        send({...item,file,content,epoch,reselect:undefined,reduce:item.reduce && content.kind==='IMAGE'});
        close();
    }
    return <Modal title="继续上传" close={close}>
        {stale?<Failure error="会话范围再次变化，请关闭后重新核对。"/>:<>
            <section className="im-review"><small>{room.title} · 原附件 {item.reselect}</small>
                <p>{item.content.text || '未填写说明'}</p>
            </section>
            {item.epoch!==epoch && <>
                {roster}
                <label className="im-toggle">已核对当前 {room.memberCount} 人
                    <input type="checkbox" checked={approved} onChange={e=>confirm(e.target.checked)}/>
                </label>
            </>}
            {address && agent?.media && <small>同时通知 {agent.agent.name} · Agent 属于 @{agent.username}</small>}
            {item.content.agentOwner && !agent?.media && <label className="im-toggle">助手授权已变化，改为只发给会话成员
                <input type="checkbox" checked={ordinary} onChange={e=>skip(e.target.checked)}/>
            </label>}
            <label className="im-replace">
                <input type="file" aria-label="重新选择附件" onChange={e=>select(e.target.files?.[0])}/>
                <span className="im-line"><Glyph name="file"/>
                    <span className="im-grow">{file?.name || '重新选择附件'}</span>
                    <strong>{file?'更换':'选择文件'}</strong>
                </span>
            </label>
            <button className="im-primary" disabled={disabled} onClick={resume}>发送附件</button>
        </>}
    </Modal>;
}

function fileKind(file?:File):Content['kind'] {
    return file?.type.startsWith('image/')?'IMAGE':file?.type.startsWith('video/')?'VIDEO':'FILE';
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

export function Composer({session,room,members,agents,reply,replyAgent,dismiss,outbox,sent}:{
    session:Session; room:Room; members:{people:Person[];error?:string;retry:()=>void};
    agents:AgentAddress[]; reply?:Message; replyAgent?:AgentAddress;
    dismiss:()=>void; outbox:ReturnType<typeof useOutbox>; sent:()=>void;
}) {
    const [target,address]=useState<AgentAddress>();
    const {draft:{text,epoch},...draft}=useDraft(room,session.me.owner,session.refresh);
    const [localEpoch,review]=useState(room.epoch);
    const [reviewing,inspect]=useState<{epoch:number;text:string}>();
    const editor=useRef<HTMLTextAreaElement>(null);
    const picker=useRef<HTMLInputElement>(null);
    const pickerEpoch=useRef(room.epoch);
    const [file,attach]=useState<File>();
    const [original,setOriginal]=useState(true);
    const [recording,record]=useState(false);
    const [interrupted,restore]=useState<string>();
    const [extra,show]=useState<Extra>();
    const [audio,voice]=useState(false);
    const [error,warn]=useState('');
    const [drag,hover]=useState(false);
    const link=useAudioUrl(file);
    const more=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const faces=useAnchoredPopup({preferAbove:true,alignment:'center'});
    const type=audio?'VOICE':fileKind(file);
    const recipient=target ?? replyAgent;
    const valid=(owner?:string,version?:number,revision?:number)=>agents.find(p=>
        p.owner===owner && p.version===version && p.audienceRevision===revision);
    const restriction=target && !valid(target.owner,target.version,target.audienceRevision)?'助手授权已变化，请取消提及后重新选择。':
        replyAgent && !valid(replyAgent.owner,replyAgent.version,replyAgent.audienceRevision)?'助手授权已变化，请取消引用后重新选择。':
        recipient && file && !recipient.media?'该 Agent 未获附件权限，请移除附件或取消提及和引用。':'';
    const pending=outbox.items.filter(i=>i.room===room.id);
    const interruptedItem=pending.find(i=>i.id===interrupted && i.reselect);
    // A different device can only update the text draft, never a local attachment or selection.
    const extras=!!(target || file || recording || extra || reply);
    const oldCloud=!!draft.saved.text && draft.saved.epoch!==room.epoch;
    const changed=(!!text && (epoch!==room.epoch || oldCloud)) || (extras && localEpoch!==room.epoch);
    const blocked=changed || !!reviewing || draft.conflict || (!text && oldCloud) || !!restriction;
    const stale=reviewing && (reviewing.epoch!==room.epoch || reviewing.text!==text || draft.conflict);
    useLayoutEffect(()=>{if (!extras) review(room.epoch);},[extras,room.epoch]);
    async function confirmAudience() {
        if (!reviewing || stale || draft.saving || !ready) return;
        if (!text || (!oldCloud && epoch===reviewing.epoch) || await draft.flush(reviewing.epoch)) review(reviewing.epoch);
        inspect(undefined);
        editor.current?.focus();
    }
    useLayoutEffect(()=>{
        const area=editor.current;
        if (area) {area.style.height='auto';area.style.height=area.scrollHeight+'px';}
    },[text,recording]);
    useEffect(()=>{if(reply) editor.current?.focus();},[reply?.id]);
    function choose(files:FileList | null,selectedAt=room.epoch) {
        if (!files?.length) return;
        if (files.length!==1) return warn('请每次选择一个附件。');
        if (!extras) review(selectedAt);
        attach(files[0]);voice(false);setOriginal(true);warn('');
    }
    function dispatch(content:Content,attachment?:File) {
        if (blocked) return false;
        void outbox.send({id:crypto.randomUUID(),room:room.id,membershipVersion:room.membershipVersion,epoch:room.epoch,
            content:{...content,replyId:reply?.id,agentOwner:recipient?.owner,agentGrantVersion:recipient?.version,
                agentAudienceRevision:recipient?.audienceRevision},file:attachment,reduce:type==='IMAGE' && !original});
        address(undefined);dismiss();sent();
        return true;
    }
    function send() {
        if (!text.trim() && !file) return;
        if (!dispatch({kind:file ? type : emoji.includes(text)?'EMOJI':'TEXT',text},file)) return;
        attach(undefined);voice(false);draft.edit('');warn('');
        editor.current?.focus();
    }
    if (!room.canSend) return <p className="im-note">当前无法发送消息，可在聊天信息中查看联系人。</p>;
    const ready=!members.error && members.people.length===room.memberCount;
    const roster=(reviewing || interruptedItem) && <>
        <section className="im-roster">
            <h3>{room.title}</h3><small>当前 {room.memberCount} 人，含你本人</small>
        </section>
        <Failure error={members.error} retry={members.retry}/>
        {!members.error && members.people.length!==room.memberCount && <p role="status">正在核对成员…</p>}
        <div className="im-choices" role="list" aria-label="当前成员">
            {members.people.map(p=><div key={p.owner} className="im-row" role="listitem">
                <Avatar card={p.human} identity={p.owner}/>
                <span className="im-summary">
                    <strong>{p.human.name}{p.owner===session.me.owner?'（你）':''}</strong>
                    <small>@{p.username}</small>
                </span>
            </div>)}
        </div>
    </>;
    return <div className="im-foot">
        <div className="im-queue">
            {pending.map(item=>item.reselect?<div key={item.id} className="im-line">
                <small className="im-grow">上传中断 · {item.reselect}</small>
                <button disabled={blocked} onClick={()=>restore(item.id)}>重选附件</button>
                <Tool name="close" label="移除中断的上传" onClick={()=>outbox.forget(item.id)}/>
            </div>:<div key={item.id} className="im-line">
                <small className="im-grow">{item.file?.name || item.content.text || item.content.url || '消息'}</small>
                {item.error ? <><span role="alert">{item.error}</span>{item.uncertain ? <button onClick={()=>outbox.check(item)}>核对回执</button> :
                    item.epoch!==room.epoch || (item.content.agentOwner && !valid(item.content.agentOwner,item.content.agentGrantVersion,item.content.agentAudienceRevision))
                        ? <span>成员或授权已变化，请重新发送。</span> : <button disabled={blocked} onClick={()=>outbox.send(item)}>重试发送</button>}
                    <Tool name="close" label="移除失败消息" onClick={()=>outbox.forget(item.id)}/></> : item.upload ? <><span role="status">正在上传…</span>
                    <button onClick={()=>outbox.forget(item.id)}>取消上传</button></> : <span role="status">正在发送…</span>}
            </div>)}
        </div>
        {interruptedItem && <ResumeUpload item={interruptedItem} room={room} roster={roster} ready={ready && !blocked}
            agent={valid(interruptedItem.content.agentOwner,interruptedItem.content.agentGrantVersion,interruptedItem.content.agentAudienceRevision)}
            close={()=>restore(undefined)} send={item=>{void outbox.send(item);sent();}}/>}
        {draft.conflict ? <div className="im-conflict" role="alert">
            <strong>另一台设备更新了草稿</strong>
            <p>云端 · {room.draft || '已清空'}</p>
            <div className="im-actions">
                <button onClick={()=>draft.resolve(false)}>使用云端草稿</button>
                <button onClick={()=>draft.resolve(true)}>保留本机草稿</button>
            </div>
        </div> : !reviewing && <>
            {draft.error==='review' && <Failure error="收件人未更新，请重新核对。"/>}
            {draft.error==='save' && <Failure error="草稿尚未同步。" retry={()=>void draft.flush()}/>}
        </>}
        {changed && !draft.conflict && <div role="alert" className="im-line im-audience">
            <Glyph name={room.peer?'person':'group'}/><span className="im-grow">{text && epoch===null?'收件人待确认':'会话范围已变化'}</span>
            <button className="im-link" onClick={()=>inspect({epoch:room.epoch,text})}>核对收件人<Glyph name="chevron"/></button>
        </div>}
        {reviewing && <Modal title="核对收件人" close={()=>inspect(undefined)}>
            {stale ? <Failure error="成员或草稿再次变化，请关闭后重新核对。"/> : <>
                {roster}
                {recipient && <small>同时通知 {recipient.agent.name} · Agent 属于 @{recipient.username}</small>}
                <small>确认后仅更新收件人，仍需手动发送。</small>
                <button className="im-primary" disabled={draft.saving || !ready}
                    onClick={confirmAudience}>{draft.saving?'正在保存…':'确认发给当前 '+room.memberCount+' 人'}</button>
            </>}
        </Modal>}
        <Failure error={restriction || error}/>
        <div className="im-compose"  data-drag={drag || undefined} onDragOver={e=>{e.preventDefault();hover(true);}}
            onDragLeave={()=>hover(false)} onDrop={e=>{e.preventDefault();hover(false);choose(e.dataTransfer.files);}}>
            {target && <div className="im-line"><small className="im-grow">@{target.agent.name} · Agent 属于 @{target.username}</small>
                <Tool name="close" label="取消提及" onClick={()=>address(undefined)}/></div>}
            {reply && <div className="im-line"><small className="im-grow">{reply.sender.name}{reply.senderKind==='AGENT' && (recipient===replyAgent && replyAgent?' · 将通知助手':' · 仅引用')} · {summary(reply)}</small>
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
                <textarea rows={1} ref={editor} aria-label="输入消息" placeholder={file?'添加说明…':'输入消息…'} maxLength={10000} value={text}
                    onChange={e=>draft.edit(e.target.value)} onPaste={e=>{if(e.clipboardData.files.length){e.preventDefault();choose(e.clipboardData.files);}}}
                    onKeyDown={e=>{if(e.key==='Enter' && !e.shiftKey && !e.nativeEvent.isComposing && e.keyCode!==229){e.preventDefault();send();}}}/>
                <div className="im-tools">
                    <input ref={picker} type="file" hidden onClick={()=>{pickerEpoch.current=room.epoch;}}
                        onChange={e=>{choose(e.target.files,pickerEpoch.current);e.target.value='';}}/>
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
                    <Tool name="send" label="发送消息" className="icon-button im-send" disabled={blocked || (!text.trim() && !file)} onClick={send}/>
                </div>
                {extra && <ExtraContent session={session} kind={extra} send={dispatch} close={()=>show(undefined)}/>}
            </>}
        </div>
    </div>;
}
