import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {post} from '../api';
import {ActionMenu, type MenuAction} from '../WorkspaceControls';
import {usePollingVisible} from '../usePolling';
import {formatDateTime} from '../dateTime';
import {Avatar, Failure, Glyph, Tool} from './Controls';
import {Details, Profile} from './People';
import {Composer, type useOutbox} from './Composer';
import {Body, localTranslation, Translate} from './Content';
import {Forward, History} from './History';
import {AgentPanel, taskState, type Snapshot} from './Agents';
import {roomPath, summary, useAction, useRead, write, type AgentAddress, type Member, type Message, type Person, type Room, type Session} from './data';

type Cursor={before?:number;after?:number;focus?:number};
const pageSize=50;
const delivery={QUEUED:'等待助手处理',RUNNING:'助手处理中',SENT:'助手已回复',FAILED:'消息已送达，助手处理失败',
    CANCELED:'消息已送达，助手处理已取消',UNAVAILABLE:'消息已送达，助手暂不可用'};
const clock=new Intl.DateTimeFormat('zh-CN',{hour:'2-digit',minute:'2-digit'});
const date=new Intl.DateTimeFormat('zh-CN',{month:'long',day:'numeric',weekday:'short'});

export function RoomView({session,room,compact,back,jump,outbox}:{
    session:Session;room:Room;compact:boolean;back:()=>void;jump?:{seq:number};outbox:ReturnType<typeof useOutbox>;
}) {
    const [panel,show]=useState<'info'|'history'|'agents'|'forward'>();
    const [profile,inspect]=useState<{person:Person;agent:boolean}>();
    const [reply,quote]=useState<{id:string;agent?:AgentAddress}>();
    const [translation,translate]=useState<string>();
    const [selected,select]=useState<string[]>([]);
    const [notice,report]=useState('');
    const [cursor,page]=useState<Cursor>(()=>room.unread && room.latestSeq-room.readSeq>pageSize
        ? {after:room.readSeq} : {});
    const [atEnd,follow]=useState(true);
    const [focused,setFocus]=useState(document.hasFocus());
    const visible=usePollingVisible();
    const scroll=useRef<HTMLDivElement>(null);
    const end=useRef(true);
    const lastPage=useRef<Cursor>(undefined);
    const frozen=useRef<number>(undefined);
    const path=roomPath(room.id);
    const query=cursor.before?'&before='+cursor.before:cursor.after!==undefined?'&after='+cursor.after:'';
    const feed=useRead<Message[]>(path+'/messages?limit='+pageSize+query,session.revision);
    const rows=feed.data || [];
    const members=useRead<Member[]>(path+'/members',0,room.epoch);
    const names=new Map(members.data?.map(m=>[m.person.owner,m.person]));
    const memory=useRead<string[]>(path+'/memory',session.revision);
    const translations=useRead<{available:boolean}>('/im/translation');
    const agents=useRead<Snapshot>(room.canSend?path+'/agents':undefined,session.revision);
    const addressed=useRead<{messageId:string;state:keyof typeof delivery}[]>(
        rows.some(m=>m.agentOwner || m.reply?.senderKind==='AGENT')?path+'/addresses':undefined,session.revision);
    const statuses=new Map(addressed.data?.map(a=>[a.messageId,a.state]));
    const grants=agents.data?.epoch===room.epoch?agents.data.grants.filter(g=>g.mode==='ACTIVE'):[];
    const allowed=grants.filter(g=>g.canAddress).flatMap(g=>{
        const person=names.get(g.owner);
        return person?[{...person,media:g.media,version:g.version,audienceRevision:g.audienceRevision}]:[];
    });
    const task=agents.data?.tasks[0];
    const needsAction=agents.data?.pending.length || agents.data?.grants.some(g=>g.owner===session.me.owner && g.mode==='REQUESTED');
    const action=useAction(session.refresh);
    const first=rows[0]?.seq;
    const last=rows.at(-1)?.seq;
    const older=first>room.membershipVersion && (rows.length===pageSize || cursor.after!==undefined);
    const newer=last!==undefined && last<room.latestSeq;
    const dialog=!!panel || !!profile || !!translation || selected.length>0;
    const close=()=>show(undefined);
    const go=(seq:number)=>{frozen.current=undefined;page({after:Math.max(0,seq-10),focus:seq});};
    const latest=()=>{frozen.current=undefined;page({});end.current=true;follow(true);};
    const chosen=rows.filter(m=>selected.includes(m.id) && !m.recalledAt);
    const translated=rows.find(m=>m.id===translation && !m.recalledAt);
    const replyTarget=rows.find(m=>m.id===reply?.id && !m.recalledAt);
    const firstUnread=useRef(room.unread?room.readSeq+1:undefined);
    useEffect(()=>{
        if(!feed.data || !reply || replyTarget)return;
        quote(undefined);
        report('引用消息已不可见，请重新选择');
    },[feed.data,reply,replyTarget]);
    function trackEnd() {
        const box=scroll.current!;
        end.current=box.scrollHeight-box.clientHeight-box.scrollTop<24;
        follow(end.current);
        if (!end.current && frozen.current===undefined && !query && last && rows.length===pageSize) {
            // Freeze the top boundary while the reader is above the live edge.
            frozen.current=box.scrollTop;
            page({before:last+1});
        }
    }
    useEffect(()=>{
        const check=()=>setFocus(document.hasFocus());
        window.addEventListener('focus',check);
        window.addEventListener('blur',check);
        return ()=>{window.removeEventListener('focus',check);window.removeEventListener('blur',check);};
    },[]);
    useEffect(()=>{if(jump)go(jump.seq);},[jump]);
    useEffect(()=>{
        if(!notice)return;
        const id=setTimeout(()=>report(''),2500);
        return ()=>clearTimeout(id);
    },[notice]);
    useLayoutEffect(()=>{
        const box=scroll.current!;
        if(!feed.data)return;
        if(lastPage.current!==cursor) {
            lastPage.current=cursor;
            if(frozen.current!==undefined && last && cursor.before===last+1) {
                box.scrollTop=frozen.current;
                frozen.current=undefined;
            }
            else if(cursor.focus) {
                const target=box.querySelector<HTMLElement>('[data-seq="'+cursor.focus+'"]');
                if(target){target.scrollIntoView({block:'center'});target.focus({preventScroll:true});}
                else report('原消息已不可见');
            } else box.scrollTop=cursor.after!==undefined?0:box.scrollHeight;
        } else if(end.current && cursor.after===undefined) box.scrollTop=box.scrollHeight;
        trackEnd();
    },[feed.data,cursor]);
    useEffect(()=>{
        if (!scroll.current) return;
        const box=scroll.current;
        const resize=new ResizeObserver(()=>{if(end.current) box.scrollTop=box.scrollHeight;});
        resize.observe(box);
        resize.observe(box.firstElementChild!);
        return ()=>resize.disconnect();
    },[]);
    useEffect(()=>{
        if (!visible || !focused || !atEnd || !last || last<=room.readSeq || dialog || feed.error) return;
        if (last<room.latestSeq && (cursor.after===undefined || cursor.after>room.readSeq || cursor.focus)) return;
        const timer=setTimeout(()=>{
            if(document.hasFocus() && !document.hidden && !document.querySelector('dialog[open]') && end.current)
                void write(path,{readSeq:last,membershipVersion:room.membershipVersion},'PATCH').then(session.refresh,()=>report('已读状态暂未同步'));
        },450);
        return ()=>clearTimeout(timer);
    },[last,room.latestSeq,room.readSeq,atEnd,visible,focused,dialog,feed.error,cursor]);
    useEffect(()=>{
        if(!feed.data || !outbox.items.length) return;
        for(const item of outbox.items) {
            if(item.room===room.id && item.error && rows.some(m=>m.owner===session.me.owner && m.clientId===item.id))
                outbox.forget(item.id);
        }
    },[feed.data,outbox.items]);
    function toggle(id:string) {
        if(!selected.includes(id) && selected.length>=50) return report('一次最多转发 50 条');
        select(selected.includes(id)?selected.filter(i=>i!==id):[...selected,id]);
    }
    function actions(m:Message):MenuAction[] {
        const items:MenuAction[]=[];
        if(room.canSend) items.push({label:'引用回复',icon:'reply',run:()=>quote({
            id:m.id,agent:m.senderKind==='AGENT'?allowed.find(p=>p.owner===m.owner):undefined,
        })});
        if(m.text) items.push({label:'复制',icon:'copy',run:()=>void navigator.clipboard.writeText(m.text).then(()=>report('已复制'),()=>report('复制失败，请手动选择文字'))});
        items.push({label:'转发',icon:'forward',run:()=>{select([m.id]);show('forward');}},
            {label:'多选',icon:'select',run:()=>select([m.id])});
        items.push({label:m.favorite?'取消收藏':'收藏',icon:'favorite',run:()=>action.run(async()=>{
            await write('/im/messages/'+m.id+'/favorite',{favorite:!m.favorite},'PUT');
            report(m.favorite?'已取消收藏':'已收藏');
        })});
        if(memory.data && m.kind==='TEXT' && m.senderKind==='HUMAN' && !m.forwarded && !m.recalledAt) {
            const enabled=memory.data.includes(m.id);
            items.push({label:enabled?'移除记忆来源':'存为私人记忆来源',icon:'book',run:()=>{
                if(!confirm(enabled?'不再将这条消息作为私人记忆来源？':'只将这条原文用于你的私人记忆检索，其他人看不到。撤回消息或退出会话后来源失效。')) return;
                void action.run(async()=>{
                    await write('/im/messages/'+m.id+'/memory',{enabled:!enabled},'PUT');
                    report(enabled?'已移除记忆来源':'已存为私人记忆来源');
                });
            }});
        }
        if(m.text && (translations.data?.available || localTranslation)) items.push({label:'翻译',icon:'globe',run:()=>translate(m.id)});
        if(m.owner===session.me.owner && m.senderKind==='HUMAN' && Date.now()-Date.parse(m.createdAt)<120000) {
            items.push({label:'撤回',icon:'rewind',danger:true,run:()=>{
                if(confirm('撤回这条消息？独立转发的副本会保留。')) void action.run(()=>post('/im/messages/'+m.id+'/recall'));
            }});
        }
        return items;
    }
    return <section className="im-room" aria-label="消息流">
        <header className="im-heading">
            {compact ? <Tool name="back" label="返回会话" onClick={back}/> : <Avatar identity={room.peer?.owner || room.id} card={room.peer?.human} group={!room.peer?room.title:undefined}/>}
            <div className="im-summary">
                <h2 id="im-room-title" tabIndex={-1} title={room.title}>{room.title}</h2>
                <small>{room.peer?(room.title===room.peer.username?'私聊':'@'+room.peer.username):room.memberCount+' 人'}{grants.length>0 && ' · '+grants.length+' 个 Agent 已加入'}</small>
            </div>
            {room.canSend && <button type="button" className="im-agent-button" aria-label="Agent 协作" onClick={()=>show('agents')}>
                <Glyph name="agent"/>{!compact && '协作'}{!!needsAction && <i/>}
            </button>}
            <Tool name="search" label="查找聊天记录" onClick={()=>show('history')}/>
            <Tool name="more" label="聊天信息" onClick={()=>show('info')}/>
        </header>
        {room.announcement && <button className="im-announcement" onClick={()=>show('info')}>群公告 · {room.announcement}</button>}
        {room.canSend && (task || needsAction) && <button className="im-task" onClick={()=>show('agents')}>
            <Glyph name="agent"/><span>{needsAction?'私人 Agent 有待你核对的操作':task?.goal}</span>
            <strong>{!needsAction && task && taskState[task.state]}</strong><Glyph name="chevron"/>
        </button>}
        <Failure error={feed.error} retry={feed.refresh}/>
        <Failure error={action.error}/>
        <div className="im-stage">
            <div className="im-scroll" ref={scroll} onScroll={trackEnd}>
                <div className="im-column">
                    {!feed.data && !feed.error && <p className="im-note" role="status">正在读取消息…</p>}
                    {feed.data && !rows.length && <p className="im-note">{query?'没有更多可见消息':'还没有消息'}</p>}
                    {older && !selected.length && <button className="im-page" onClick={()=>page({before:first})}>查看更早消息</button>}
                    {rows.map((m,i)=>{
                        const mine=m.owner===session.me.owner && m.senderKind==='HUMAN';
                        const agent=m.senderKind==='AGENT';
                        const person=names.get(m.owner);
                        const target=m.agentOwner && names.get(m.agentOwner);
                        const marker=i===0 || date.format(new Date(m.createdAt))!==date.format(new Date(rows[i-1].createdAt));
                        const selectable=!m.recalledAt && m.kind!=='SYSTEM';
                        return <article key={m.id} data-seq={m.seq} data-focus={cursor.focus===m.seq || undefined} tabIndex={-1}>
                            {marker && <div className="im-date">{date.format(new Date(m.createdAt))}</div>}
                            {m.seq===firstUnread.current && <div className="im-date">以下是新消息</div>}
                            {m.kind==='SYSTEM' || m.recalledAt ? <div className="im-event">{mine?'你':m.sender.name}{agent?' (Agent)':''} {m.recalledAt?'撤回了一条消息':m.text}</div> :
                            <div className={'im-message'+(mine?' im-mine':'')} onContextMenu={e=>{
                                if (selected.length || window.getSelection()?.toString()) return;
                                e.preventDefault();e.currentTarget.querySelector<HTMLButtonElement>('[aria-haspopup="menu"]')?.click();
                            }}>
                                {selected.length>0 && selectable && <input type="checkbox" checked={selected.includes(m.id)}
                                    aria-label={'选择消息 '+m.seq} onChange={()=>toggle(m.id)}/>}
                                <button className="im-author" aria-label={'查看名片 '+m.sender.name} disabled={!person}
                                    onClick={()=>person && inspect({person,agent})}><Avatar identity={m.owner} card={m.sender} agent={agent}/></button>
                                <div className="im-message-text">
                                    <header>
                                        {!mine && <strong>{m.sender.name}</strong>}
                                        {agent && <em>Agent · {person?'@'+person.username:'原成员'}</em>}
                                        <time dateTime={m.createdAt} title={formatDateTime(m.createdAt)}>{clock.format(new Date(m.createdAt))}</time>
                                        {m.forwarded && <small>转发</small>}
                                        {memory.data?.includes(m.id) && <em>私人记忆来源</em>}
                                        {m.favorite && <Glyph name="favorite"/>}
                                    </header>
                                    <div className="im-bubble" data-kind={m.kind}>
                                        {m.reply && <button className="im-quote" disabled={!!m.reply.recalledAt} onClick={()=>go(m.reply!.seq)}>
                                            <strong>{m.reply.sender.name}{m.reply.senderKind==='AGENT'?' · Agent':''}</strong>
                                            <small>{summary(m.reply)}</small>
                                        </button>}
                                        {m.agentOwner && <em>@{target?target.agent.name+' · '+target.username:'原成员'} (Agent)</em>}
                                        <Body session={session} message={m}/>
                                    </div>
                                    {statuses.has(m.id) && <small>{delivery[statuses.get(m.id)!]}</small>}
                                </div>
                                {!selected.length && <ActionMenu label={'消息操作 '+m.seq} actions={actions(m)} className="im-more"/>}
                            </div>}
                        </article>;
                    })}
                    {newer && !selected.length && <button className="im-page" onClick={()=>page({after:last})}>查看后续消息</button>}
                </div>
            </div>
            {(!atEnd || newer || query) && !selected.length && <button className="im-latest" onClick={latest}><Glyph name="arrowDown"/>回到最新</button>}
            {notice && <div className="im-toast" role="status">{notice}</div>}
        </div>
        {selected.length>0 && <div className="im-actions im-selection">
            <button onClick={()=>select([])}>取消</button>
            <button className="im-primary" disabled={!chosen.length || chosen.length!==selected.length} onClick={()=>show('forward')}>
                转发已选 {chosen.length} 条
            </button>
        </div>}
        <div hidden={selected.length>0}>
            <Composer room={room} session={session} members={{people:[...names.values()],error:members.error,retry:members.refresh}}
                agents={allowed} reply={replyTarget} replyAgent={replyTarget && reply?.agent} dismiss={()=>quote(undefined)} outbox={outbox} sent={latest}/>
        </div>
        {panel==='history' && <History session={session} room={room} close={close}/>}
        {panel==='info' && <Details session={session} room={room} close={close} back={back}/>}
        {panel==='agents' && room.canSend && <AgentPanel session={session} room={room} snapshot={agents.data} error={agents.error}
            retry={agents.refresh} names={names} close={close}/>}
        {panel==='forward' && <Forward session={session} messages={chosen.length===selected.length?chosen:[]}
            close={()=>{close();select([]);}} done={()=>{close();select([]);report('已转发');}}/>}
        {translated && <Translate service={!!translations.data?.available} message={translated} close={()=>translate(undefined)}/>}
        {profile && <Profile session={session} person={profile.person} initial={profile.agent?'AGENT':'HUMAN'} close={()=>inspect(undefined)}/>}
    </section>;
}
