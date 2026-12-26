import {useState, type FormEvent} from 'react';
import {post} from '../api';
import {Avatar, Failure, Glyph, Modal} from './Controls';
import {friends, roomPath, useAction, useRead, write, type Identity, type Member, type Person, type Room, type Session} from './data';

const statusLabels = {FRIEND:'好友', INCOMING:'申请加你为好友', OUTGOING:'等待对方通过', NONE:'非好友'};
const roleLabels = {OWNER:'群主', ADMIN:'管理员', MEMBER:'成员'};
type Props = {session:Session; close:()=>void};

export function PersonRow({person,detail,agent,alias,onClick}:{
    person:Person; detail?:string; agent?:boolean; alias?:string; onClick:()=>void;
}) {
    const card = agent ? person.agent : person.human;
    return <button className="im-row" type="button" onClick={onClick}>
        <Avatar identity={person.owner} card={card} agent={agent}/>
        <span className="im-summary"><strong>{alias || card.name}</strong><small>{detail || '@'+person.username}</small></span>
        <Glyph name="chevron"/>
    </button>;
}

export function Profile({session,close,person,initial='HUMAN'}:Props & {person:Person; initial?:Identity}) {
    const {me,contacts,refresh,visit} = session;
    const self = person.owner === me.owner;
    const contact = contacts.find(c=>c.peer.owner === person.owner);
    const current = self ? me : contact?.peer || person;
    const [kind,choose] = useState<Identity>(initial);
    const agent = kind === 'AGENT';
    const card = agent ? current.agent : current.human;
    const [note,setNote] = useState(contact?.note ?? '');
    const [greeting,setGreeting] = useState('');
    const {busy,error,run} = useAction(refresh);
    const status = contact?.status || 'NONE';
    const act = (action:string) => run(() => post('/im/contacts/'+person.owner,
        {action,...(action==='REQUEST'?{greeting}:action==='NOTE'?{note}:{})}));
    const start = () => run(async () => {
        const room = await post<Room>('/im/direct',{peer:person.owner});
        close();
        visit(room.id);
    });
    function save(event:FormEvent<HTMLFormElement>) {
        event.preventDefault();
        const form = new FormData(event.currentTarget);
        void run(async () => {
            await write('/im/profile',{kind,name:form.get('name'),bio:form.get('bio'),avatar:form.get('avatar')},'PUT');
            close();
        });
    }
    return <Modal title={self?'我的名片':'查看名片'} close={close}>
        <div className="im-switch" role="group" aria-label="名片身份">
            <button type="button" aria-pressed={!agent} onClick={()=>choose('HUMAN')}>个人</button>
            <button type="button" aria-pressed={agent} onClick={()=>choose('AGENT')}>私人 Agent</button>
        </div>
        <div className="im-identity">
            <Avatar identity={person.owner} card={card} agent={agent}/><h3>{card.name}</h3>
            <small>{agent ? '归属 @'+current.username+' 的私人 Agent' : '@'+current.username}</small>
            {!self && card.bio && <p>{card.bio}</p>}
        </div>
        <Failure error={error}/>
        {self ? <form key={kind} onSubmit={save} className="im-stack">
            <div className="im-line">
                <label>头像<input name="avatar" maxLength={12} defaultValue={card.avatar} size={4} placeholder="首字"/></label>
                <label className="im-grow">显示名称<input name="name" maxLength={40} required defaultValue={card.name}/></label>
            </div>
            <label>简介<textarea name="bio" maxLength={200} rows={3} defaultValue={card.bio}/></label>
            <button className="im-primary" disabled={busy}>保存名片</button>
        </form> : <>
            {agent && <small>好友关系属于本人。建立私聊后，双方可以分别授权自己的 Agent 加入协作。</small>}
            {contact?.blocked ? <button type="button" disabled={busy} onClick={()=>act('UNBLOCK')}>移出黑名单</button> :
                status==='FRIEND' ? <>
                    <div className="im-line"><label className="im-grow">好友备注
                        <input value={note} maxLength={60} onChange={e=>setNote(e.target.value)}/></label>
                        <button type="button" disabled={busy || note===contact?.note} onClick={()=>act('NOTE')}>保存备注</button>
                    </div>
                    <button type="button" className="im-primary" disabled={busy} onClick={start}>发消息</button>
                    <button className="im-danger" disabled={busy} onClick={()=>confirm('删除 @'+current.username+' 的好友关系？') && act('REMOVE')}>删除好友</button>
                </> : status==='INCOMING' ? <>
                    <p>对方请求添加你为好友{contact?.greeting && ' · '+contact.greeting}</p>
                    <div className="im-actions">
                        <button disabled={busy} onClick={()=>act('REJECT')}>拒绝</button>
                        <button className="im-primary" disabled={busy} onClick={()=>act('ACCEPT')}>接受申请</button>
                    </div>
                </> : status==='OUTGOING' ? <p>已发出好友申请，等待对方通过。</p> :
                <form className="im-stack" onSubmit={e=>{e.preventDefault();void act('REQUEST');}}>
                    <label>验证消息<input placeholder="介绍一下自己" maxLength={200} value={greeting} onChange={e=>setGreeting(e.target.value)}/></label>
                    <button className="im-primary" disabled={busy}>发送好友申请</button>
                </form>}
            {!contact?.blocked && <button className="im-danger" disabled={busy}
                onClick={()=>confirm('将 @'+current.username+' 加入黑名单？好友关系会一并删除。') && act('BLOCK')}>加入黑名单</button>}
        </>}
    </Modal>;
}

export function Directory({session,close}:Props) {
    const [q,search] = useState('');
    const [submitted,submit] = useState('');
    const [person,select] = useState<Person>();
    const {data,error,refresh} = useRead<Person[]>(submitted ? '/im/people?q='+encodeURIComponent(submitted) : undefined);
    const contacts = session.contacts.filter(c=>c.blocked || c.status!=='NONE');
    const filtered = contacts.filter(c=>[c.note,c.peer.human.name,c.peer.username,c.peer.agent.name].some(v=>v.toLowerCase().includes(q.trim().toLowerCase())));
    const groups = [
        {title:'新的朋友', rows:filtered.filter(c=>!c.blocked && c.status==='INCOMING')},
        {title:'好友', rows:filtered.filter(c=>!c.blocked && c.status==='FRIEND')},
        {title:'已申请', rows:filtered.filter(c=>!c.blocked && c.status==='OUTGOING')},
        {title:'黑名单', rows:filtered.filter(c=>c.blocked)},
    ];
    return <Modal title="通讯录" close={close}>
        <form className="im-line" onSubmit={e=>{e.preventDefault();submit(q.trim());}}>
            <input data-focus type="search" className="im-grow" aria-label="搜索联系人" placeholder="输入完整用户名添加好友"
                value={q} onChange={e=>{search(e.target.value);submit('');}}/>
            <button disabled={!q.trim()}>查找</button>
        </form>
        {submitted ? <>
            <Failure error={error} retry={refresh}/>
            {!error && (!data ? <small>正在查找…</small> : !data.length ? <p>未找到该用户，请核对用户名。</p> :
                data.map(p=><PersonRow key={p.owner} person={p} onClick={()=>select(p)}/>))}
        </> : <>
            {groups.map(g=>!!g.rows.length && <div key={g.title}><h3>{g.title} · {g.rows.length}</h3>
                {g.rows.map(c=><PersonRow key={c.peer.owner} person={c.peer} alias={c.note}
                    detail={'@'+c.peer.username+' · '+(c.blocked?'已拉黑':c.greeting && c.status==='INCOMING'?c.greeting:statusLabels[c.status])}
                    onClick={()=>select(c.peer)}/>)}
            </div>)}
            {!filtered.length && <p className="im-note">{q?'按「查找」搜索完整用户名':'还没有联系人，试着搜一位好友的用户名。'}</p>}
        </>}
        {person && <Profile person={person} session={session} close={()=>select(undefined)}/>}
    </Modal>;
}

export function AddMembers({session,room,existing,close}:Props & {room?:Room; existing?:Member[]}) {
    const [epoch]=useState(room?.epoch);
    const stale=room?.epoch!==epoch;
    const [q,search] = useState('');
    const [members,pick] = useState<string[]>([]);
    const [title,setTitle] = useState('');
    const [policy,setPolicy] = useState('ALL');
    const {busy,error,run} = useAction(session.refresh);
    const list = friends(session).filter(c=>!existing?.some(m=>m.person.owner===c.peer.owner));
    const items = list.filter(c=>[c.peer.human.name,c.peer.username,c.note].some(v=>v.toLowerCase().includes(q.trim().toLowerCase())));
    function submit(event:FormEvent) {
        event.preventDefault();
        if(stale) return;
        void run(async () => {
            if (room) await post(roomPath(room.id)+'/group',{action:'INVITE',members,epoch});
            else {
                const created=await post<Room>('/im/groups',{title,members,invitePolicy:policy});
                session.visit(created.id);
            }
            close();
        });
    }
    return <Modal title={room?'邀请好友加入「'+room.title+'」':'发起群聊'} close={close}>
        <form className="im-stack" onSubmit={submit}>
            {!room && <>
                <label>群名称<input data-focus required maxLength={60} value={title} onChange={e=>setTitle(e.target.value)}/></label>
                <label>谁能邀请好友<select value={policy} onChange={e=>setPolicy(e.target.value)}>
                    <option value="ALL">所有成员</option><option value="ADMINS">群主和管理员</option></select></label>
            </>}
            <input type="search" aria-label="筛选好友" value={q} placeholder="搜索好友" onChange={e=>search(e.target.value)}/>
            <div className="im-choices">
                {!items.length && <small>{list.length?'没有匹配的好友':'暂无可邀请的好友'}</small>}
                {items.map(({peer:p,note})=><label className="im-row" key={p.owner}>
                    <Avatar identity={p.owner} card={p.human}/><span className="im-summary"><strong>{note || p.human.name}</strong><small>@{p.username}</small></span>
                    <input type="checkbox" checked={members.includes(p.owner)}
                        onChange={e=>pick(e.target.checked?[...members,p.owner]:members.filter(id=>id!==p.owner))}/>
                </label>)}
            </div>
            <Failure error={stale?'群成员已变化，请关闭后重新选择邀请对象。':error}/>
            <button className="im-primary" disabled={busy || stale || !members.length || (!room && !title.trim())}>
                {room?'邀请':'创建群聊'}{members.length ? ' · '+members.length+' 人':''}
            </button>
        </form>
    </Modal>;
}

export function Details({session,room,close,back}:Props & {room:Room; back:()=>void}) {
    const path=roomPath(room.id);
    const group=room.kind==='GROUP';
    const members=useRead<Member[]>(group ? path+'/members':undefined,0,room.epoch);
    const owner = room.role==='OWNER';
    const admin = room.role!=='MEMBER';
    const [person,select] = useState<Person>();
    const [invite,showInvite] = useState(false);
    const [q,search] = useState('');
    // A role mutation advances the room version. Fetch the roster only after that version arrives.
    const [awaiting,waitFor]=useState<number>();
    const action=useAction(session.refresh);
    const {error,run}=action;
    const busy=action.busy || awaiting===room.epoch;
    const edit = (body:{action:string;[field:string]:unknown}) => run(async()=>{
        await post(path+'/group',{...body,epoch:room.epoch});
        if (body.action!=='EDIT') waitFor(room.epoch);
    });
    const exit = (action:string) => run(async () => {await post(path+'/group',{action,epoch:room.epoch}); close();back();});
    function save(event:FormEvent<HTMLFormElement>) {
        event.preventDefault();
        const fields = new FormData(event.currentTarget);
        void edit({action:'EDIT',settingsVersion:room.settingsVersion,title:fields.get('title'),announcement:fields.get('announcement'),
            ...(owner?{invitePolicy:fields.get('policy')}:{})});
    }
    return <Modal title={group?'群聊信息':'聊天信息'} close={close}>
        {room.peer && <PersonRow person={room.peer} onClick={()=>select(room.peer!)}/>}
        {(['pinned','muted'] as const).map(k=><label key={k} className="im-toggle">
            {k==='pinned'?'置顶会话':'消息免打扰'}
            <input type="checkbox" role="switch" checked={room[k]} disabled={busy} onChange={()=>run(()=>write(path,{[k]:!room[k],membershipVersion:room.membershipVersion},'PATCH'))}/>
        </label>)}
        <Failure error={error}/>
        {group && <>
            {admin ? <form key={room.epoch+':'+room.settingsVersion} className="im-stack" onSubmit={save}>
                <label>群名称<input required name="title" maxLength={60} defaultValue={room.title}/></label>
                <label>群公告<textarea name="announcement" rows={3} maxLength={2000} defaultValue={room.announcement}/></label>
                {owner && <label>谁能邀请好友<select name="policy" defaultValue={room.invitePolicy}>
                    <option value="ALL">所有成员</option><option value="ADMINS">群主和管理员</option></select></label>}
                <button disabled={busy}>保存群资料</button>
            </form> : <div><h3>{room.title}</h3><p>{room.announcement || '暂无群公告'}</p></div>}
            <div className="im-line"><h3 className="im-grow">群成员 · {room.memberCount}</h3>
                {(admin || room.invitePolicy==='ALL') && <button disabled={busy || !members.data} onClick={()=>showInvite(true)}>邀请好友</button>}
            </div>
            <Failure error={members.error} retry={members.refresh}/>
            {members.data && members.data.length>8 && <input aria-label="搜索群成员" type="search" value={q} onChange={e=>search(e.target.value)} placeholder="搜索群成员"/>}
            <div className="im-choices">
                {members.data?.filter(({person:p})=>(p.human.name+' '+p.username).toLowerCase().includes(q.trim().toLowerCase()))
                    .map(({person:p,role})=><div key={p.owner} className="im-line im-member">
                        <PersonRow person={p} detail={roleLabels[role]+' · @'+p.username} onClick={()=>select(p)}/>
                        {admin && role!=='OWNER' && (owner || role==='MEMBER') &&
                            <select value="" aria-label={'管理 '+p.human.name+' @'+p.username} disabled={busy} onChange={e=>{
                                const action=e.target.value;
                                if (action==='ROLE') void edit({action,peer:p.owner,role:role==='ADMIN'?'MEMBER':'ADMIN'});
                                else if (confirm((action==='TRANSFER'?'将群主转让给 ':'移出群成员 ')+'@'+p.username+'？')) void edit({action,peer:p.owner});
                            }}>
                                <option disabled value="">管理</option>
                                {owner && <option value="ROLE">{role==='ADMIN'?'取消管理员':'设为管理员'}</option>}
                                {owner && <option value="TRANSFER">转让群主</option>}
                                <option value="REMOVE">移出群聊</option>
                            </select>}
                    </div>)}
            </div>
            {owner && <small>想退出并保留群聊，请先将群主转让给其他成员。</small>}
            <button disabled={busy} className="im-danger"
                onClick={()=>confirm(owner?'解散「'+room.title+'」？所有成员将失去访问权限。':'退出「'+room.title+'」？退出后将无法再查看群消息。') && exit(owner?'DISBAND':'LEAVE')}>
                {owner?'解散群聊':'退出群聊'}
            </button>
            {invite && <AddMembers session={session} room={room} existing={members.data} close={()=>showInvite(false)}/>}
        </>}
        {person && <Profile session={session} person={person} close={()=>select(undefined)}/>}
    </Modal>;
}
