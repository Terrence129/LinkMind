import {useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode} from 'react';
import {ChannelTabs, type ChannelLocation} from '../ChannelView';
import {Avatar, Failure, Glyph, Stamp, Tool} from './Controls';
import {AddMembers, Directory, Profile} from './People';
import {History} from './History';
import {useOutbox} from './Composer';
import {RoomView} from './RoomView';
import {friends, summary, useLive, useRead, type Room, type Session, type State} from './data';
import './im.css';

type Props={owner:string; selection:ChannelLocation; open:(next:ChannelLocation,replace?:boolean)=>void; sidebarButton:ReactNode};

export default function Messenger({owner,selection,open,sidebarButton}:Props) {
    const {revision,refresh,disconnected}=useLive();
    const apps=useRead<{id:string;label:string}[]>('/channel/apps');
    const snapshot=useRead<State>('/im/state',revision);
    const attention=useRead<string[]>('/im/agents/attention',revision);
    const outbox=useOutbox(owner,refresh,snapshot.data?.rooms);
    const [panel,show]=useState<'profile'|'group'|'contacts'|'favorites'|'history'>();
    const [filter,change]=useState<'all'|'unread'|'group'>('all');
    const [q,search]=useState('');
    const [jump,locate]=useState<{id:string; seq:number; membershipVersion:number}>();
    const [compact,resize]=useState<boolean>();
    const root=useRef<HTMLElement>(null);
    const previous=useRef<string>(undefined);
    const state=useMemo(()=>{
        const data=snapshot.data;
        if(!data || data.me.owner!==owner)return;
        const aliases=new Map(friends(data).filter(c=>c.note).map(c=>[c.peer.owner,c.note]));
        if (!aliases.size) return data;
        // Only the viewer's direct room labels change. Shared cards and message authors stay intact.
        return {...data,rooms:data.rooms.map(r=>{
            const title=r.peer && aliases.get(r.peer.owner);
            return title?{...r,title}:r;
        })};
    },[snapshot.data,owner]);
    const room=state?.rooms.find(r=>r.id===selection.thread);
    const contacts=state?.contacts.filter(c=>c.status==='INCOMING').length ?? 0;
    const unread=state?.rooms.reduce((n,r)=>n+(r.muted?0:r.unread),0) ?? 0;
    const close=()=>show(undefined);
    function visit(id:string,seq?:number) {
        close();
        const destination=state?.rooms.find(r=>r.id===id);
        locate(seq && destination ? {id,seq,membershipVersion:destination.membershipVersion}:undefined);
        open({app:'im',thread:id});
    }
    const back=()=>{locate(undefined);open({app:'im'},true);};
    const session:Session|undefined=state && {...state,refresh,revision,visit};

    useLayoutEffect(()=>{
        const node=root.current!;
        const measure=()=>resize(node.clientWidth<700 || node.clientHeight<500);
        const observer=new ResizeObserver(measure);
        observer.observe(node);
        measure();
        return ()=>observer.disconnect();
    },[]);
    useLayoutEffect(()=>{
        if (compact && room) document.getElementById('im-room-title')?.focus({preventScroll:true});
        if (!selection.thread && previous.current) {
            const row=root.current?.querySelector<HTMLElement>('[data-room="'+CSS.escape(previous.current)+'"]');
            (row || document.getElementById('channel-title'))?.focus();
        }
        previous.current=selection.thread;
    },[room?.id,room?.membershipVersion,selection.thread,compact]);
    useEffect(()=>{
        if (state && (!selection.thread || room)) {
            try {sessionStorage.setItem('linkmind.channel.'+owner,JSON.stringify({app:'im',thread:room?.id}));}
            catch { /* URL navigation remains available. */ }
        }
    },[owner,room?.id,selection.thread,!!state]);
    const list=state?.rooms.filter(r=>(filter==='all' || (filter==='group'?r.kind==='GROUP':r.unread>0)) &&
        [r.title,r.peer?.username,r.peer?.human.name].some(s=>s?.toLowerCase().includes(q.trim().toLowerCase()))) ?? [];
    const short=compact && !!room;
    return <section ref={root} className="channel-view im" data-compact={compact || undefined} aria-label="LinkMind 消息">
        {!short && <>
            <header className="activity-heading">
                {sidebarButton}<h1 id="channel-title" tabIndex={-1}>Channel</h1>
                {state && <button type="button" className="im-me" onClick={()=>show('profile')} aria-label="我的名片">
                    <Avatar identity={state.me.owner} card={state.me.human}/><span>{state.me.human.name}</span><Glyph name="chevron"/>
                </button>}
            </header>
            <div className="channel-bar">
                <ChannelTabs apps={apps.data} current="im" open={open}/>
                {apps.error && <button onClick={()=>open({})}>返回渠道</button>}
                {state && <Tool name="favorite" label="我的收藏" onClick={()=>show('favorites')}/>}
            </div>
        </>}
        <Failure error={snapshot.error} retry={snapshot.refresh}/>
        {disconnected && !snapshot.error && <small className="im-network" role="status">实时连接中断，正在重新连接…</small>}
        {!snapshot.error && !state && <p className="im-note" role="status">正在同步消息…</p>}
        {session && <div className="im-split">
            <section className="im-index" aria-label="LinkMind 会话" hidden={short}>
                <div className="im-line im-index-tools">
                    <div className="im-search">
                        <Glyph name="search"/>
                        <input type="search" aria-label="搜索会话" placeholder="搜索会话或聊天记录" value={q} onChange={e=>search(e.target.value)}
                            onKeyDown={e=>{if(e.key==='Enter' && !e.nativeEvent.isComposing)show('history');}}/>
                    </div>
                    <Tool label="发起群聊" name="plus" onClick={()=>show('group')}/>
                </div>
                <div className="im-filter">
                    <button aria-pressed={filter==='all'} onClick={()=>change('all')}>全部</button>
                    <button aria-pressed={filter==='unread'} onClick={()=>change('unread')}>未读{unread?' '+unread:''}</button>
                    <button aria-pressed={filter==='group'} onClick={()=>change('group')}>群聊</button>
                    <button onClick={()=>show('contacts')}><Glyph name="group"/>通讯录{contacts>0 && <b>{contacts}</b>}</button>
                </div>
                <div className="im-rows">
                    {q.trim() && <button className="im-row im-link" onClick={()=>show('history')}><Glyph name="search"/>搜索全部聊天记录</button>}
                    {list.map(r=><Row key={r.id} room={r} active={room?.id===r.id} visit={()=>visit(r.id)}
                        failed={outbox.items.some(i=>i.room===r.id && i.error)} attention={!!attention.data?.includes(r.id)}/>)}
                    {!list.length && (session.rooms.length || filter!=='all' || q ? <p className="im-note">{filter==='unread'?'暂无未读消息':'暂无匹配的会话'}</p> :
                        <div className="im-welcome">
                            <Glyph name="chat"/><h2>{friends(session).length?'开始一段聊天':'和朋友在这里见面'}</h2>
                            <p>{friends(session).length?'在通讯录中选择好友，或邀请大家一起群聊。':'用对方的 LinkMind 用户名添加好友，直接发送消息。'}</p>
                            <button className="im-primary" onClick={()=>show('contacts')}>{friends(session).length?'选择好友':'添加好友'}</button>
                        </div>)}
                </div>
            </section>
            {room ? <RoomView key={room.id+':'+room.membershipVersion} room={room} session={session} compact={!!compact} back={back}
                jump={jump?.id===room.id && jump.membershipVersion===room.membershipVersion?jump:undefined} outbox={outbox}/> :
                (!compact || !!selection.thread) && <div className="im-empty">
                    {selection.thread ? <><p>此会话暂不可用</p><button onClick={back}>返回列表</button></> :
                        <><div className="im-mark"><Glyph name="chat"/></div>
                            <h2>LinkMind 消息</h2>
                            <p>{session.rooms.length?'选择会话查看消息':'和好友私聊、分享文件，也可以邀请私人 Agent 一起协作。'}</p>
                            <button className="im-link" onClick={()=>show('history')}><Glyph name="search"/>查找聊天记录</button></>}
                </div>}
        </div>}
        {session && panel==='contacts' && <Directory session={session} close={close}/>}
        {session && panel==='group' && <AddMembers session={session} close={close}/>}
        {session && panel==='profile' && <Profile session={session} person={session.me} close={close}/>}
        {session && (panel==='favorites' || panel==='history') &&
            <History session={session} favorites={panel==='favorites'} initial={panel==='history'?q.trim():''} close={close}/>}
    </section>;
}

function Row({room:r,active,visit,failed,attention}:{room:Room;active:boolean;visit:()=>void;failed:boolean;attention:boolean}) {
    const message=r.last;
    const draft=!active && r.draft;
    const prefix=message?.senderKind==='AGENT'?message.sender.name+' (Agent) · ':r.kind==='GROUP' && message && message.kind!=='SYSTEM'?message.sender.name+' · ':'';
    return <button type="button" className="im-row" data-room={r.id} aria-current={active?'true':undefined} onClick={visit}>
        <Avatar identity={r.peer?.owner || r.id} card={r.peer?.human} group={r.kind==='GROUP'?r.title:undefined}/>
        <span className="im-summary">
            <span><strong>{r.title}</strong>{r.pinned && <span title="已置顶"><Glyph name="pin"/></span>}
                {r.muted && <span title="消息免打扰"><Glyph name="mute"/></span>}<Stamp iso={r.updatedAt}/></span>
            <span>{attention && <em>协作</em>}<small>{failed?<em>发送待核对</em>:draft?<><em>草稿</em> {draft}</>:
                message ? prefix+summary(message) : r.peer?'@'+r.peer.username:'群聊'}</small>
                {r.unread>0 && <b data-muted={r.muted} aria-label={'本人未读 '+r.unread+' 条'}>{r.unread>99?'99+':r.unread}</b>}</span>
        </span>
    </button>;
}
