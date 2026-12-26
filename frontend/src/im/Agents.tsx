import {useState, type FormEvent} from 'react';
import {post} from '../api';
import {usePrivatePolling} from '../usePolling';
import {formatDateTime} from '../dateTime';
import {Avatar, Failure, Modal} from './Controls';
import {mediaUrl, roomPath, useAction, useRead, write, type Person, type Room, type Session} from './data';

export const taskState={SUBMITTED:'等待接受',WORKING:'协作中',INPUT_REQUIRED:'等待确认',COMPLETED:'双方已确认',
    REJECTED:'已拒绝',FAILED:'未完成',CANCELED:'已取消',EXPIRED:'已过期'};
const actionNames:Record<string,string>={RECOVERED:'升级后恢复待办',REVOKED:'授权失效',SUBMIT:'发起委托',ACCEPT:'接受',REJECT:'拒绝',PROGRESS:'更新进度',
    PROPOSE:'提交方案',AVAILABILITY:'提供空闲时段',CONFIRM:'确认',CANCEL:'取消',FAIL:'报告失败',EXPIRED:'过期'};
type Grant={owner:string;mode:'REQUESTED'|'ACTIVE'|'OFF';media:boolean;fromSeq:number;version:number;audienceRevision:number;canAddress:boolean};
type Revision={epoch:number;version:number;myGrantVersion:number;peerGrantVersion:number};
type Task=Omit<Revision,'epoch'> & {id:string;roomId:string;initiator:string;peer:string;goal:string;scope:string;state:keyof typeof taskState;
    action:string;canRevise:boolean;progress:string|null;result:string|null;startAt:string|null;endAt:string|null;confirmedBy:string[];expiresAt:string;updatedAt:string};
type Peer=Person & {version:number};
type Invitation={id:string;epoch:number;myGrantVersion:number;peers:Peer[]};
export type Snapshot={epoch:number;grants:Grant[];tasks:Task[];pending:{id:string;text:string;attachmentId?:string;expiresAt:string}[]};
type Event={version:number;actor:string|null;action:string;state:keyof typeof taskState;at:string;start_at?:string;end_at?:string};
const dateValue=(date:Date)=>new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,16);
const asInstant=(value:FormDataEntryValue|null)=>value ? new Date(String(value)).toISOString():undefined;

function TimePair({required=false}:{required?:boolean}) {
    return <div className="im-line im-dates">
        <label>开始<input type="datetime-local" name="start" required={required}/></label>
        <label>结束<input type="datetime-local" name="end" required={required}/></label>
    </div>;
}
function Create({room,session,opened,epoch,mine,peers,close}:{
    room:Room;session:Session;opened:Invitation;epoch:number;mine?:Grant;peers:Peer[];close:()=>void;
}) {
    // Preserve the reviewed roster and both grants. Refreshing while typing cannot retarget this request.
    const [peer,select]=useState(opened.peers[0].owner);
    const selected=opened.peers.find(p=>p.owner===peer)!;
    const stale=room.epoch!==opened.epoch || epoch!==opened.epoch || mine?.mode!=='ACTIVE'
        || mine.version!==opened.myGrantVersion || selected.version!==peers.find(p=>p.owner===peer)?.version;
    const [due]=useState(()=>dateValue(new Date(Date.now()+86400000)));
    const {busy,error,run}=useAction(session.refresh);
    function submit(event:FormEvent<HTMLFormElement>) {
        event.preventDefault();
        if (stale) return;
        const form=new FormData(event.currentTarget);
        void run(async()=>{
            await post(roomPath(room.id)+'/tasks',{id:opened.id,epoch:opened.epoch,peer,
                myGrantVersion:opened.myGrantVersion,peerGrantVersion:selected.version,goal:form.get('goal'),scope:form.get('scope'),
                expiresAt:asInstant(form.get('due')),startAt:asInstant(form.get('start')),endAt:asInstant(form.get('end'))});
            close();
        });
    }
    return <Modal title="发起协作" close={close}>
        <form className="im-stack" onSubmit={submit}>
            <label>协作对象<select name="peer" required value={peer} onChange={e=>select(e.target.value)}>{opened.peers.map(p=>
                <option key={p.owner} value={p.owner}>{p.agent.name} · @{p.username}</option>)}</select></label>
            <small>将与 @{selected.username} 的私人 Agent「{selected.agent.name}」协作。</small>
            <label>目标<input name="goal" required maxLength={500} data-focus placeholder="希望双方一起完成什么？"/></label>
            <label>授权范围<textarea name="scope" required maxLength={1000} rows={3} placeholder="约定可分享的内容和允许的行动"/></label>
            <label>响应截止时间<input name="due" type="datetime-local" required defaultValue={due}/></label>
            <details><summary>附上建议时间（可选）</summary><TimePair/></details>
            <small>以上内容对双方可见。日程方案需要双方确认，不会自动写入外部日历。</small>
            <Failure error={stale?'成员或授权已变化，请关闭后重新发起协作。':error}/>
            <button className="im-primary" disabled={busy || stale}>提交委托</button>
        </form>
    </Modal>;
}

function WorkLink({path,revision}:{path:string;revision:Revision}) {
    const {data,error,refresh}=usePrivatePolling<{selected:string|null;selectionVersion:number;choices:{id:string;title:string;version:number}[]}>(path+'/work',true,3000);
    const action=useAction(refresh);
    if(!data?.choices.length && !data?.selected) return <Failure error={error} retry={refresh}/>;
    return <>
        <label>有新方案或协作结束时，唤醒我的事项一次
            <select key={[data.selectionVersion,...data.choices.map(c=>c.id+':'+c.version)].join('/')}
                    value={data.selected || ''} disabled={action.busy} onChange={e=>{
                const choice=data.choices.find(c=>c.id===e.target.value);
                void action.run(()=>write(path+'/work',{...revision,selectionVersion:data.selectionVersion,
                    workId:choice?.id || null,workVersion:choice?.version || 0},'PUT'));
            }}>
                <option value="">不唤醒</option>
                {data.selected && !data.choices.some(c=>c.id===data.selected) &&
                    <option disabled value={data.selected}>已关联其他事项</option>}
                {data.choices.map(c=><option key={c.id} value={c.id}>{c.title}</option>)}
            </select>
        </label>
        <small>仅通知我的事项，仍需单独核对授权。</small>
        <Failure error={action.error}/>
    </>;
}

function Evidence({path,name,version}:{path:string;name:(owner:string)=>string;version:number}) {
    const [after,move]=useState(0);
    const {data,error,refresh}=useRead<Event[]>(path+'/events?after='+after,version);
    return <div className="im-review">
        <Failure error={error} retry={refresh}/>
        {data?.map(e=><small key={e.version}>第 {e.version} 版 · {e.actor?name(e.actor):'系统'} · {actionNames[e.action] || taskState[e.state]}
            {e.start_at && ' · '+formatDateTime(e.start_at)} · {formatDateTime(e.at)}</small>)}
        {after>0 && <button onClick={()=>move(0)}>回到开头</button>}
        {data?.length===100 && <button onClick={()=>move(data.at(-1)!.version)}>下一页</button>}
    </div>;
}

function TaskView({session,task:t,name,epoch,authorized}:{session:Session;task:Task;name:(owner:string)=>string;epoch:number;authorized:boolean}) {
    const path=roomPath(t.roomId)+'/tasks/'+t.id;
    const {busy,error,run}=useAction(session.refresh);
    const [edit,choose]=useState<{action:string;revision:Revision}>();
    const [windows,count]=useState(1);
    const [history,log]=useState(false);
    const [more,expand]=useState(false);
    const me=session.me.owner;
    const peer=t.peer===me?t.initiator:t.peer;
    const active=t.state==='WORKING'||t.state==='INPUT_REQUIRED';
    const completed=t.state==='COMPLETED';
    const revision={epoch,version:t.version,myGrantVersion:t.myGrantVersion,peerGrantVersion:t.peerGrantVersion};
    const stale=edit && (!authorized || !t.canRevise || edit.revision.epoch!==epoch || edit.revision.version!==t.version
        || edit.revision.myGrantVersion!==t.myGrantVersion || edit.revision.peerGrantVersion!==t.peerGrantVersion);
    const availability=edit?.action==='AVAILABILITY';
    const recipient=t.peer===me?'你':'对方';
    const progress=t.action==='RECOVERED'?t.progress:t.action==='REJECT'?recipient+'已拒绝协作':
        t.action==='ACCEPT'?recipient+'已接受协作，'+(t.state==='WORKING'?'等待方案':'等待双方确认'):
        t.state==='SUBMITTED'?(t.peer===me?'请核对目标和授权范围，再决定是否接受。':'等待对方接受'):t.progress;
    const stamp=[epoch,t.myGrantVersion,t.peerGrantVersion,t.version].join(':');
    function change(action:string,params?:object) {
        if(!t.canRevise || (action!=='CANCEL' && (!authorized || stale))) return;
        void run(async()=>{
            await post(path,{action,...(action==='CANCEL'?revision:edit?.revision ?? revision),...params});
            choose(undefined);
        });
    }
    function submit(event:FormEvent<HTMLFormElement>) {
        event.preventDefault();
        if(!edit || stale) return;
        const form=new FormData(event.currentTarget);
        if(availability) change(edit.action,{minutes:Number(form.get('minutes')),
            windows:form.getAll('start').map((s,i)=>({startAt:asInstant(s),endAt:asInstant(form.getAll('end')[i])}))});
        else change(edit.action,{text:form.get('text'),startAt:asInstant(form.get('start')),endAt:asInstant(form.get('end'))});
    }
    return <section className="im-task-body">
        <div className="im-line"><h3 className="im-grow">{t.goal}</h3><em>{taskState[t.state]}</em></div>
        <small>与 {name(peer)} · 第 {t.version} 版 · 截止 {formatDateTime(t.expiresAt)}</small>
        <p>{t.scope}</p>
        {progress && <p>{progress}</p>}
        {t.result && <strong>{t.result}</strong>}
        {t.startAt && t.endAt && <div>{formatDateTime(t.startAt)} 至 {formatDateTime(t.endAt)}</div>}
        {t.confirmedBy.length>0 && <small>已确认 · {t.confirmedBy.map(name).join('、')}</small>}
        <Failure error={error}/>
        {!t.canRevise && <small>这条记录仅供查看。若要继续协商，请发起新协作。</small>}
        {edit ? <form className="im-stack" onSubmit={submit}>
            {availability ? <>
                <small>时段仅供本轮匹配。对方只会看到双方共同的时间提议，双方填写的时长应一致。</small>
                <label>时长（分钟）<input required type="number" min={1} max={1440} name="minutes" defaultValue={30}/></label>
                {Array.from({length:windows},(_,i)=><TimePair required key={i}/>)}
                <div className="im-actions">
                    {windows>1 && <button type="button" onClick={()=>count(windows-1)}>删除末段</button>}
                    {windows<16 && <button type="button" onClick={()=>count(windows+1)}>再加一段</button>}
                </div>
            </> : <>
                <label>{actionNames[edit.action]}<textarea name="text" rows={2} maxLength={edit.action==='PROPOSE'?2000:500} required/></label>
                {edit.action==='PROPOSE' && <><small>可附上新时间。新方案需双方重新确认。</small><TimePair/></>}
            </>}
            {stale && <Failure error="协作、成员或授权已变化，请取消编辑后重新核对。"/>}
            <div className="im-actions">
                <button type="button" onClick={()=>choose(undefined)}>取消编辑</button>
                <button className="im-primary" disabled={busy || stale}>{availability?'提交空闲时段':'提交'}</button>
            </div>
        </form> : t.canRevise && authorized && <div key={stamp} className="im-actions">
            {t.state==='SUBMITTED' && t.peer===me && <>
                <button disabled={busy} onClick={()=>change('REJECT')}>拒绝协作</button>
                <button className="im-primary" disabled={busy} onClick={()=>change('ACCEPT')}>接受协作</button>
            </>}
            {active && <button disabled={busy} onClick={()=>choose({action:'AVAILABILITY',revision})}>匹配空闲时间</button>}
            {(active || completed) && <button disabled={busy} onClick={()=>choose({action:'PROPOSE',revision})}>
                {t.state==='WORKING'?'提出方案':'修改方案'}</button>}
            {t.state==='INPUT_REQUIRED' && !t.confirmedBy.includes(me) &&
                <button disabled={busy} className="im-primary" onClick={()=>change('CONFIRM')}>确认此方案</button>}
        </div>}
        <div className="im-actions">
            <button className="im-link" onClick={()=>log(!history)}>{history?'收起记录':'查看操作记录'}</button>
            {t.canRevise && authorized && active && <button className="im-link" onClick={()=>expand(!more)} aria-expanded={more}>{more?'收起':'更新状态'}</button>}
            {t.canRevise && (active || completed || t.state==='SUBMITTED') && <button key={stamp} className="im-danger" disabled={busy || !!edit}
                onClick={()=>confirm('取消本次协作？此操作不会变更外部日历。') && change('CANCEL')}>{completed?'撤销方案':'取消协作'}</button>}
        </div>
        {t.canRevise && authorized && more && active && !edit && <div key={'more:'+stamp} className="im-actions">
            <button disabled={busy} onClick={()=>{expand(false);choose({action:'PROGRESS',revision});}}>更新进度</button>
            <button disabled={busy} onClick={()=>{expand(false);choose({action:'FAIL',revision});}}>报告失败</button>
        </div>}
        {history && t.canRevise && authorized && (active || t.state==='SUBMITTED') && <WorkLink key={'work:'+stamp} path={path} revision={revision}/>}
        {history && <Evidence path={path} name={name} version={t.version}/>}
    </section>;
}

export function AgentPanel({session,room,snapshot,error,retry,names,close}:{
    session:Session;room:Room;snapshot?:Snapshot;error?:string;retry:()=>void;names:Map<string,Person>;close:()=>void;
}) {
    const [creating,create]=useState<Invitation>();
    const action=useAction(session.refresh);
    const path=roomPath(room.id)+'/agents';
    const me=session.me;
    const mine=snapshot?.grants.find(g=>g.owner===me.owner);
    const active=mine?.mode==='ACTIVE';
    const peers=snapshot?.grants.flatMap(g=>{
        const person=names.get(g.owner);
        return person && g.owner!==me.owner && g.mode==='ACTIVE'?[{...person,version:g.version}]:[];
    }) ?? [];
    const current=snapshot?.epoch===room.epoch;
    const name=(owner:string)=>owner===me.owner?'我':names.get(owner)?'@'+names.get(owner)!.username:'原成员';
    function authorize(mode:'ACTIVE'|'OFF',media:boolean) {
        if(active && !confirm('更改授权会使尚未完成的协作和旧授权失效，确定继续？'))return;
        void action.run(()=>write(path,{epoch:snapshot!.epoch,version:mine?.version ?? 0,mode,media},'PUT'));
    }
    return <Modal title="Agent 协作" close={close} wide>
        <Failure error={error} retry={retry}/>
        <Failure error={action.error}/>
        {!snapshot && !error && <small>正在核对成员与授权…</small>}
        {snapshot && <>
            <div className="im-grant">
                <Avatar card={me.agent} agent/>
                <div className="im-summary"><strong>{me.agent.name}</strong>
                    <small role="status">我的私人 Agent · {active?'已加入':mine?.mode==='REQUESTED'?'待批准':'未加入'}</small>
                </div>
                <div className="im-actions">
                    {mine?.mode==='REQUESTED' && <button disabled={action.busy || !current} onClick={()=>authorize('OFF',false)}>拒绝</button>}
                    <button className={active?'im-danger':'im-primary'} disabled={action.busy || !current}
                        onClick={()=>authorize(active?'OFF':'ACTIVE',false)}>{active?'让 Agent 退出':'允许加入'}</button>
                </div>
            </div>
            <small>加入后可按需读取「{room.title}」的新消息。通过输入框的加号选择 @Agent 或直接回复它时，会调用已配置的模型作答，所有会话成员可见。普通聊天不会调用模型。</small>
            {active && <label className="im-toggle">允许按需读取和发送附件
                <input role="switch" type="checkbox" checked={mine.media} disabled={action.busy || !current}
                    onChange={()=>authorize('ACTIVE',!mine.media)}/></label>}
            {snapshot.pending.map(d=><div key={d.id} className="im-task-body">
                <h3>待你核对 · {room.title}</h3>
                <small>{room.peer?'@'+room.peer.username:room.memberCount+' 位成员'} · 截止 {formatDateTime(d.expiresAt)}</small>
                <p>{d.text}</p>
                {d.attachmentId && <a href={mediaUrl(d.attachmentId)} rel="noopener noreferrer" target="_blank">查看附件</a>}
                <div className="im-actions">
                    {[false,true].map(approve=><button key={String(approve)} className={approve?'im-primary':undefined} disabled={action.busy}
                        onClick={()=>action.run(()=>post(path+'/drafts/'+d.id,{approve}))}>{approve?'同意执行':'放弃'}</button>)}
                </div>
            </div>)}
            <div className="im-line">
                <h3 className="im-grow">双方协作</h3>
                {active && current && peers.length>0 && <button onClick={()=>create({id:crypto.randomUUID(),
                    epoch:snapshot.epoch,myGrantVersion:mine.version,peers})}>发起协作</button>}
            </div>
            <small>{peers.length?'已加入 · '+peers.map(p=>p.agent.name+' (@'+p.username+')').join('、'):'双方分别允许自己的 Agent 加入后，即可发起协作。'}</small>
            {snapshot.tasks.length>0 && <small>以下协作记录仅双方可见，确认方案不会写入外部日历。</small>}
            {snapshot.tasks.map(t=><TaskView key={t.id} task={t} session={session} name={name} epoch={snapshot.epoch}
                authorized={current && active && peers.some(p=>p.owner===(t.peer===me.owner?t.initiator:t.peer))}/>)}
            {creating && <Create session={session} room={room} opened={creating} epoch={snapshot.epoch}
                mine={mine} peers={peers} close={()=>create(undefined)}/>}
        </>}
    </Modal>;
}
