import {useState} from 'react';
import {post} from '../api';
import {formatDateTime} from '../dateTime';
import {Avatar, Failure, Glyph, Modal} from './Controls';
import {roomPath, summary, useAction, useRead, write, type Message, type Room, type Session} from './data';

export function History({session,room,favorites,close,initial=''}:{
    session:Session;room?:Room;favorites?:boolean;close:()=>void;initial?:string;
}) {
    const [text,edit]=useState(initial);
    const [query,search]=useState(initial);
    const [cursors,pages]=useState<string[]>([]);
    const before=cursors.at(-1);
    const path=room ? roomPath(room.id)+'/messages' : favorites ? '/im/favorites' : '/im/search';
    const params=new URLSearchParams({limit:'30',q:query,...(before?{before}:{})});
    const {data,error,refresh}=useRead<Message[]>(query || favorites ? path+'?'+params:undefined,session.revision);
    const action=useAction(session.refresh);
    // A delayed global search or favorites response must respect the current join boundary, too.
    const rows=room ? data?.slice().reverse() : data?.filter(m=>session.rooms.some(r=>r.id===m.roomId && m.seq>=r.membershipVersion));
    return <Modal title={favorites?'我的收藏':room?'查找聊天记录':'搜索所有聊天记录'} close={close} wide>
        <form className="im-line" onSubmit={e=>{e.preventDefault();pages([]);search(text.trim());}}>
            <input data-focus aria-label="搜索内容" className="im-grow" type="search" value={text} maxLength={100} placeholder="输入关键词"
                onChange={e=>{edit(e.target.value);if(!e.target.value){search('');pages([]);}}}/>
            <button disabled={!favorites && !text.trim()}>搜索</button>
        </form>
        <Failure error={error} retry={refresh}/><Failure error={action.error}/>
        {rows ? <div>{!rows.length && <p className="im-note">{favorites && !query && !before?'还没有收藏':'没有更多结果'}</p>}
            {rows.map(m=><div key={m.id} className="im-line">
                <button className="im-row" onClick={()=>{close();session.visit(m.roomId,m.seq);}}>
                    <Avatar identity={m.owner} card={m.sender} agent={m.senderKind==='AGENT'}/>
                    <span className="im-summary"><small>{!room && session.rooms.find(r=>r.id===m.roomId)?.title+' · '}
                        {m.sender.name}{m.senderKind==='AGENT'?' · Agent':''} · {formatDateTime(m.createdAt)}</small>
                        <strong>{summary(m)}</strong></span>
                </button>
                {favorites && <button disabled={action.busy} onClick={()=>action.run(()=>write('/im/messages/'+m.id+'/favorite',{favorite:false},'PUT'))}>移除</button>}
            </div>)}
        </div> : (query || favorites) && !error && <small role="status">正在查找…</small>}
        <div className="im-actions">
            {before && <button onClick={()=>pages(cursors.slice(0,-1))}>上一页</button>}
            {rows?.length===30 && <button onClick={()=>pages([...cursors,room?String(rows.at(-1)!.seq):rows.at(-1)!.id])}>下一页</button>}
        </div>
    </Modal>;
}

export function Forward({session,messages,close,done}:{
    session:Session; messages:Message[]; close:()=>void; done:()=>void;
}) {
    const [destination,choose]=useState<Pick<Room,'id'|'epoch'>>();
    const mergeable=!messages.some(m=>m.kind==='BUNDLE');
    const [merged,merge]=useState(messages.length>1 && mergeable);
    const [q,search]=useState('');
    const [id]=useState(()=>crypto.randomUUID());
    const [attempted,lock]=useState(false);
    const {busy,error,run}=useAction(session.refresh);
    const target=session.rooms.find(r=>r.id===destination?.id && r.canSend);
    const stale=destination && destination.epoch!==target?.epoch;
    const valid=messages.length>0 && messages.every(m=>!m.recalledAt);
    const rooms=session.rooms.filter(r=>r.canSend && [r.title,r.peer?.human.name,r.peer?.username].some(s=>s?.toLowerCase().includes(q.trim().toLowerCase())));
    function send() {
        if (!target || !valid || stale) return;
        lock(true);
        void run(async ()=>{
            await post(roomPath(target.id)+'/forward',{clientId:id,epoch:target.epoch,messageIds:messages.map(m=>m.id),merged});
            done();
        });
    }
    return <Modal title="转发消息" close={close}>
        <div className="im-switch" role="group" aria-label="转发方式">
            <button aria-pressed={!merged} disabled={attempted} onClick={()=>merge(false)}>逐条转发</button>
            <button aria-pressed={merged} disabled={attempted || !mergeable} onClick={()=>merge(true)}>合并转发</button>
        </div>
        <div className="im-review">{messages.map(m=><small key={m.id}>{m.sender.name}{m.senderKind==='AGENT'?' · Agent':''} · {summary(m)}</small>)}</div>
        {!attempted && <>
            <input type="search" data-focus aria-label="搜索转发目标" placeholder="选择目标会话" value={q} onChange={e=>search(e.target.value)}/>
            <div className="im-choices">
                {!rooms.length && <small>没有可发送的会话</small>}
                {rooms.map(r=><button key={r.id} className="im-row" aria-pressed={!stale && r.id===destination?.id} onClick={()=>choose({id:r.id,epoch:r.epoch})}>
                    <Avatar identity={r.peer?.owner || r.id} group={r.peer?undefined:r.title} card={r.peer?.human}/>
                    <span className="im-summary"><strong>{r.title}</strong><small>{r.peer?'@'+r.peer.username:'群聊 · '+r.memberCount+' 人 · '+r.id.slice(0,8)}</small></span>
                    {!stale && r.id===destination?.id && <Glyph name="check"/>}
                </button>)}
            </div>
        </>}
        <Failure error={!valid?'原消息已不可用，请重新选择。':stale?'目标会话的成员已变化，请重新选择转发对象。':error}/>
        {target && !stale && <small>会将所选内容发送给「{target.title}」{target.peer?' @'+target.peer.username:' 的 '+target.memberCount+' 位成员'}。独立副本不会随原消息撤回。</small>}
        <button className="im-primary" disabled={!valid || stale || !target || busy} onClick={send}>{error?'重试转发':'确认转发'} · {messages.length} 条</button>
    </Modal>;
}
