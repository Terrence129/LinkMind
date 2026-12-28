import {useEffect, useRef, useState} from 'react';
import {api, ApiError, errorMessage, post} from './api';
import {usePolling} from './usePolling';
import type {Destination} from './ChannelActions';

type Control = {revision:number; action:string; expiresAt?:string; effectiveAt?:string};
export type Status = {control:Control; uncertain:{id:string;state:string;text?:string}[]; history:Control[]};
type Panel = {status:Status; unresolved:string[];label?:string;textLimit?:number;fileLimit?:number;sendBlock?:string};
type Member = {id:string; name:string};
type Receipt = {state:string};
const time=(date:string)=>new Date(date).toLocaleTimeString('zh-CN',{hour:'2-digit',minute:'2-digit'});
const actions:Record<string,string>={TAKE:'本人接管',RETURN:'手动交还',EXTEND:'本人续期',EXPIRE:'超时交还'};

export function reviewPending(status?:Status) {
    if (!status?.uncertain.length) return [];
    if (!status.control.expiresAt) return;
    const list=status.uncertain.map(item=>item.id.slice(0,8)+' · '+(item.text || '请核对活动记录')).join('\n');
    if (window.confirm('以下助手消息可能已发出，请核对会话。仍要手动发送吗？\n'+list))
        return status.uncertain.map(item=>item.id);
}

export function staleDraft(revision:number, status?:Status) {
    if (!status || status.control.revision===revision) return false;
    const newer=status.history.filter(h=>h.revision>revision);
    return newer.length!==status.control.revision-revision || newer.some(h=>h.action!=='EXTEND');
}

export function useHandoff(id:string,active:boolean,application='wechat') {
    const wechat=application==='wechat';
    const path=(wechat?'/wechat':'/channel/'+encodeURIComponent(application))+'/threads/'+id+'/actions';
    const panel=usePolling<Panel>(path+'/control',active,3000);
    const state=panel.data?.status.control;
    const [problem,setProblem]=useState('');
    const [busy,setBusy]=useState(false);
    const renewing=useRef(false);
    const pending=useRef(false);
    const timer=useRef<number | undefined>(undefined);
    const latest=useRef(state);
    latest.current=state;
    useEffect(()=>()=>window.clearTimeout(timer.current),[]);
    async function change(action:string,revision=state?.revision) {
        if (renewing.current || revision===undefined) return;
        window.clearTimeout(timer.current);
        pending.current=false;
        renewing.current=true;
        setBusy(true);
        try {
            const status=await post<Status>(path+'/control',{revision,action});
            panel.setData(old=>({...old,status,unresolved:old?.unresolved ?? []}));
            latest.current=status.control;
            setProblem('');
            return status.control;
        } catch (e) {
            setProblem(errorMessage(e)+'，请核对接管状态');
            panel.refresh();
        } finally {
            renewing.current=false;
            setBusy(false);
            if (pending.current && latest.current?.expiresAt) edit();
        }
    }
    function edit() {
        const current=latest.current;
        if (!current?.expiresAt) return;
        pending.current=true;
        if (renewing.current) return;
        window.clearTimeout(timer.current);
        if (Date.parse(current.expiresAt)-Date.now()<10000) void change('EXTEND',current.revision);
        else timer.current=window.setTimeout(()=>void change('EXTEND',current.revision),400);
    }
    return {state,change,edit,path,panel,busy,problem,wechat};
}

export function WechatComposer({account,thread,handoff,refresh}:{
    account:string; thread:Destination; handoff:ReturnType<typeof useHandoff>; refresh:()=>void;
}) {
    const {path,panel,busy,state,change,edit,problem,wechat}=handoff;
    const [text,setText]=useState('');
    const [file,setFile]=useState<File>();
    const [members,setMembers]=useState<Member[]>([]);
    const [cursor,setCursor]=useState('');
    const [mention,setMention]=useState('');
    const [working,setWorking]=useState(false);
    const [hint,setHint]=useState('');
    const [pending,setPending]=useState<string>();
    const [clock,setClock]=useState(Date.now());
    const input=useRef<HTMLInputElement>(null);
    const locked=useRef(false);
    const held=state?.expiresAt;
    const fileLimit=panel.data?.fileLimit ?? 0;
    const blocked=!state || busy || working || !!panel.error;
    const draftKey='linkmind.wx.'+thread.id;
    const draft=useRef<{revision:number; stale:boolean} | null>(null);
    useEffect(()=>{
        if (!held) return;
        const timer=window.setInterval(()=>setClock(Date.now()),10000);
        return ()=>window.clearInterval(timer);
    },[held]);
    useEffect(()=>{
        if (draft.current && state && draft.current.revision!==state.revision) {
            if (staleDraft(draft.current.revision,panel.data?.status)) draft.current.stale=true;
            draft.current.revision=state.revision;
        }
    },[state,panel.data]);
    function edited() {
        if (state && !draft.current) draft.current={revision:state.revision,stale:false};
        edit();
    }
    async function loadMembers() {
        setWorking(true);
        try {
            const result=await api<{members:Member[];cursor:string}>(path+'/members'+(cursor?'?cursor='+encodeURIComponent(cursor):''));
            setMembers(old=>[...old,...result.members.filter(m=>!old.some(v=>v.id===m.id))]);
            setCursor(result.cursor);
            if (!result.members.length) setHint('当前没有可提及的成员。');
        } catch (e) { setHint(errorMessage(e)); }
        finally {setWorking(false);}
    }
    async function send(check?:string) {
        if (locked.current || blocked || !state) return;
        if (!check && draft.current?.stale) {
            setHint('控制权已变化。请核对原草稿并重新确认接管。');
            return;
        }
        const reviewed=check?[]:reviewPending(panel.data?.status);
        if (!reviewed) {setHint('请先接管并核对助手的发送结果。');return;}
        locked.current=true;
        setWorking(true);
        setHint('');
        const id=check || crypto.randomUUID();
        try {
            let result:Receipt;
            if (check) result=await api<Receipt>(path+'/'+id);
            else if (file) {
                const form=new FormData();
                form.append('file',file);
                form.append('revision',String(state.revision));
                form.append('id',id);
                form.append('confirmed','true');
                for (const item of reviewed) form.append('reviewed',item);
                result=await api<Receipt>(path+'/file',{method:'POST',body:form});
            } else result=await post<Receipt>(path,{kind:'TEXT',id,target:thread.id,text,confirmed:true,
                revision:state.revision,reviewed,mentions:mention?[mention]:[]});
            if (result.state==='ACCEPTED') {
                if (!check || check===pending) {
                    setText(''); setFile(undefined); setMention(''); setPending(undefined);
                    draft.current=null;
                    if (input.current) input.current.value='';
                }
                setHint('已发送');
                refresh();
            } else if (['FAILED','CANCELLED'].includes(result.state)) {
                if (!check || check===pending) setPending(undefined);
                setHint('发送未完成，请核对内容和连接。');
            } else {
                if (!check) setPending(id);
                setHint('结果待核对，不会自动重发。');
            }
        } catch (e) {
            if (!check && (!(e instanceof ApiError) || e.status>=500)) setPending(id);
            setHint(errorMessage(e));
        } finally { setWorking(false); locked.current=false; panel.refresh(); }
    }

    const status=panel.data?.status;
    return <section className="wx-compose" aria-label="手动发言">
        <div className="wx-buttons">
            {panel.error ? <span role="status">无法获取接管状态，已暂停手动发送</span> :
                <span>{!state ? '正在获取接管状态…' : held?'你已接管，'+time(held)+' 自动交还':'按助手权限接待'}</span>}
            {panel.error && <button type="button" onClick={panel.refresh}>重新获取</button>}
            <button type="button" disabled={blocked} onClick={async()=>{
                const result=await change(held?'EXTEND':'TAKE');
                if (result) {draft.current=null;setHint('');}
            }}>{held?'继续接管':'我来接管'}</button>
            {held && <button type="button" disabled={blocked} onClick={()=>void change('RETURN')}>交还助手</button>}
            {!!status?.history.length && <details><summary>交接记录</summary><div>{status.history.map(h=>
                <p key={h.revision}>{h.effectiveAt && new Date(h.effectiveAt).toLocaleString()} · {actions[h.action]}</p>)}</div></details>}
        </div>
        {panel.data?.sendBlock && <small role="status">{panel.data.sendBlock}</small>}
        {held && Date.parse(held)-clock<120000 && <small role="status">即将自动交还，仍在协调时可继续接管。</small>}
        {status?.uncertain.map(item=><small key={item.id} role="alert">助手{item.state==='UNKNOWN'?'结果待核对':'已提交'} · {item.text || '请查看活动记录'} · {item.id.slice(0,8)}</small>)}
        <textarea id={draftKey} rows={2} maxLength={panel.data?.textLimit} aria-label={(panel.data?.label ?? account)+'消息'} disabled={working || !!pending || !!file}
            value={text} onChange={e=>{setText(e.target.value); edited();}} placeholder={'以'+(account||'助手账号')+'发送到「'+thread.title+'」'}/>
        <div className="wx-buttons">
            {wechat && thread.kind==='group' && !file && <>
                {(!members.length || cursor) && <button type="button" disabled={working || !!pending} onClick={()=>void loadMembers()}>
                    {cursor?'更多成员':'@ 成员'}</button>}
                {!!members.length && <select aria-label="提及成员" value={mention} disabled={working || !!pending}
                    onChange={e=>{setMention(e.target.value); edited();}}>
                    <option value="">不提及</option>
                    {members.map(m=><option key={m.id} value={m.id}>{m.name} · {m.id}</option>)}
                </select>}
            </>}
            {(fileLimit>0 || file) && <><input hidden ref={input} type="file" aria-label={wechat?'上传微信附件':'上传附件'} disabled={working || !!pending}
                onChange={e=>{
                    const selected=e.target.files?.[0];
                    if (!selected) return;
                    if (!selected.size || selected.size>fileLimit) {
                        e.target.value='';
                        setHint(!selected.size?'附件不能为空。':'附件不能超过 '+Math.floor(fileLimit/1024/1024*10)/10+' MB。');
                        return;
                    }
                    setHint('');
                    setFile(selected);
                    edited();
                }}/>
            <button type="button" disabled={!!text || !!mention || working || !!pending} onClick={()=>{
                if (file && input.current) {setFile(undefined);input.current.value='';} else input.current?.click();
            }}>{file?'移除 '+file.name:'图片或文件'}</button></>}
            <button type="button" className="channel-confirm" disabled={blocked || !pending && (!!panel.data?.sendBlock || (file ? file.size>fileLimit : !text.trim()))}
                onClick={()=>void send(pending)}>{working?'处理中…':pending?'核对状态':held?'发送':'接管并发送'}</button>
        </div>
        {panel.data?.unresolved.filter(id=>id!==pending).map(id=><button type="button" key={id} disabled={blocked}
            onClick={()=>void send(id)}>核对未决操作 {id.slice(0,8)}</button>)}
        {(hint || problem) && <small role="status">{problem || hint}</small>}
    </section>;
}
