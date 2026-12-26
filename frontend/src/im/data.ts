import {useCallback, useEffect, useRef, useState} from 'react';
import {api, ApiError, errorMessage} from '../api';
import {usePollingVisible} from '../usePolling';

export type Card = {name:string; bio:string; avatar:string};
export type Person = {owner:string; username:string; human:Card; agent:Card};
export type AgentAddress = Person & {media:boolean;version:number;audienceRevision:number};
export type Contact = {peer:Person; status:'FRIEND'|'INCOMING'|'OUTGOING'|'NONE'; note:string; greeting:string; blocked:boolean};
export type Role = 'OWNER'|'ADMIN'|'MEMBER';
export type Member = {person:Person; role:Role};
export type Room = {
    id:string; kind:'DIRECT'|'GROUP'; peer:Person|null; title:string; announcement:string;
    invitePolicy:'ALL'|'ADMINS'; role:Role; memberCount:number; latestSeq:number; readSeq:number;
    unread:number; pinned:boolean; muted:boolean; draft:string; draftVersion:number; draftEpoch:number|null; updatedAt:string;
    last:Message|null; epoch:number; membershipVersion:number; settingsVersion:number; canSend:boolean;
};
export type Identity = 'HUMAN'|'AGENT';
export type Media = {id:string; name:string; mime:string; bytes:number; thumbnail:boolean};
export type Message = {
    id:string; roomId:string; seq:number; agentOwner:string|null; forwarded:boolean; owner:string; senderKind:Identity; sender:Card;
    clientId:string; kind:'TEXT'|'IMAGE'|'VIDEO'|'VOICE'|'FILE'|'EMOJI'|'LINK'|'LOCATION'|'CARD'|'BUNDLE'|'SYSTEM';
    text:string; attachment:Media|null; url:string; latitude:number|null; longitude:number|null;
    card:Person|null; cardKind:Identity|null; items:Message[]; reply:Message|null; favorite:boolean;
    createdAt:string; recalledAt:string|null;
};
export type Content = {
    kind:Exclude<Message['kind'],'SYSTEM'|'BUNDLE'>; text?:string; url?:string; latitude?:number; longitude?:number;
    cardOwner?:string; cardKind?:Identity; attachmentId?:string; replyId?:string; agentOwner?:string; agentGrantVersion?:number; agentAudienceRevision?:number;
};
export type State = {me:Person; contacts:Contact[]; rooms:Room[]};
export type Session = State & {refresh:()=>void; revision:number; visit:(room:string,seq?:number)=>void};
export const roomPath = (id:string) => '/im/rooms/' + id;
export const mediaUrl = (id:string) => '/api/im/media/' + encodeURIComponent(id);
export const friends = (state:State) => state.contacts.filter(c => !c.blocked && c.status === 'FRIEND');
export function summary(message:Message) {
    if (message.recalledAt) return '消息已撤回';
    const label = {TEXT:'', SYSTEM:'', EMOJI:'', IMAGE:'图片', VIDEO:'视频', VOICE:'语音', FILE:'文件',
        LINK:'链接', LOCATION:'位置', CARD:message.cardKind === 'AGENT' ? 'Agent 名片' : '名片', BUNDLE:'合并转发'}[message.kind];
    return (label ? '[' + label + '] ' : '') + (message.text || message.url || message.attachment?.name ||
        (message.cardKind === 'AGENT' ? message.card?.agent : message.card?.human)?.name || '');
}

export function write<T>(path:string, body:unknown, method:'PUT'|'PATCH'|'POST'='POST') {
    return api<T>(path, {method, headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)});
}

// Every refresh is server-authoritative. Never display a different query's stale results.
export function useRead<T>(path:string|undefined, revision = 0, scope?:number) {
    const [result,setResult] = useState<{path:string; scope?:number; data?:T; error?:string}>();
    const trigger=useRef<()=>void>(()=>{});
    const refresh=useCallback(()=>{trigger.current();},[]);
    useEffect(() => {
        if (!path) {setResult(undefined);return;}
        const controller = new AbortController();
        let loading=false, dirty=false;
        // Keep one request in flight per resource. A hot room cannot starve reads by aborting them continuously.
        trigger.current=async()=>{
            dirty=true;
            if (loading) return;
            loading=true;
            while(dirty && !controller.signal.aborted) {
                dirty=false;
                try {
                    const data=await api<T>(path,{signal:controller.signal});
                    if(!controller.signal.aborted) setResult({path,scope,data});
                } catch(failure) {
                    if(!controller.signal.aborted) setResult(prev=>({path,scope,error:errorMessage(failure),
                        data:prev?.path===path && prev.scope===scope && !(failure instanceof ApiError && failure.status<500)?prev.data:undefined}));
                }
            }
            loading=false;
        };
        return () => {controller.abort();trigger.current=()=>{};};
    },[path,scope]);
    useEffect(refresh,[refresh,path,revision,scope]);
    return {...(result?.path===path && result?.scope===scope ? result:undefined),refresh};
}

export function useLive() {
    const visible = usePollingVisible();
    const [revision,bump] = useState(0);
    const [disconnected,setDisconnected] = useState(false);
    const timer = useRef<number>(undefined);
    const refresh = useCallback(() => {
        if (timer.current !== undefined) return;
        // Collapse local writes and concurrent change notifications. Do not debounce indefinitely under load.
        timer.current = window.setTimeout(() => {timer.current=undefined; bump(n=>n+1);}, 120);
    }, []);
    useEffect(() => {
        if (!visible) return;
        const stream = new EventSource('/api/im/events');
        stream.addEventListener('sync', refresh);
        stream.onopen = () => {setDisconnected(false); refresh();};
        stream.onerror = () => setDisconnected(true);
        window.addEventListener('focus',refresh);
        window.addEventListener('online',refresh);
        return () => {
            stream.close();
            window.removeEventListener('focus',refresh);
            window.removeEventListener('online',refresh);
            clearTimeout(timer.current);
            timer.current = undefined;
        };
    },[visible,refresh]);
    useEffect(() => {
        if (visible && disconnected) {
            const id = window.setInterval(refresh, 8000);
            return () => clearInterval(id);
        }
    },[visible, disconnected, refresh]);
    return {revision,refresh,disconnected};
}

export function useAction(refresh:()=>void) {
    const once = useRef(false);
    const [busy,setBusy] = useState(false);
    const [error,setError] = useState('');
    async function run(work:()=>Promise<unknown>) {
        if (once.current) return;
        once.current=true;
        setBusy(true);
        setError('');
        try {await work();}
        catch (failure) {setError(errorMessage(failure));}
        finally {once.current=false; setBusy(false); refresh();}
    }
    return {busy,error,run};
}
