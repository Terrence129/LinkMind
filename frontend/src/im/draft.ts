import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {roomPath, write, type Room} from './data';

export const storageKey=(owner:string)=>'linkmind.pending.'+owner+'.im.';
export const draftKey=(owner:string,room:Room)=>storageKey(owner)+'draft.'+room.id+'.'+room.membershipVersion;

export function stored<T>(key:string):T|undefined {
    try {return JSON.parse(sessionStorage.getItem(key) ?? 'null') ?? undefined;}
    catch {return undefined;}
}
export function remember(key:string,data?:unknown) {
    try {if (data) sessionStorage.setItem(key,JSON.stringify(data)); else sessionStorage.removeItem(key);}
    catch { /* Restricted storage still permits in-memory retries. */ }
}

type Draft={text:string; epoch:number|null};
type Copy=Draft & {version:number};
const cloud=(room:Room):Draft=>({text:room.draft,epoch:room.draftEpoch ?? null});
const equal=(a:Draft,b:Draft)=>a.text===b.text && (!a.text || a.epoch===b.epoch);

// The text and its last reviewed audience travel together, including while offline.
// Only an empty editor starts with today's audience. An unknown old audience requires review.
export function useDraft(room:Room,owner:string,refresh:()=>void) {
    const key=draftKey(owner,room);
    const [state,render]=useState(()=>{
        const copy=stored<Copy>(key);
        const saved=cloud(room);
        const draft=copy?{text:copy.text,epoch:copy.epoch ?? null}:saved;
        // A legacy browser could have copied the current epoch into a local edit of an older draft.
        if (copy && saved.text && saved.epoch!==room.epoch && draft.epoch===room.epoch) draft.epoch=saved.epoch;
        const version=copy && !equal(draft,saved)?copy.version:room.draftVersion;
        return {draft,saved,version,saving:false,conflict:version<room.draftVersion,error:''};
    });
    const latest=useRef(state);
    const timer=useRef<number>(undefined);
    const active=useRef(true);
    function update(change:Partial<typeof state>) {
        const next=latest.current={...latest.current,...change};
        if (!active.current) return;
        render(next);
        remember(key,next.saving || next.conflict || !equal(next.draft,next.saved)?{...next.draft,version:next.version}:undefined);
    }

    // Serialize writes. Acknowledging a prior edit must not approve a newer text or audience.
    async function flush(confirmEpoch?:number) {
        const {draft,saved,saving,conflict,version}=latest.current;
        if (saving || conflict) return false;
        if (confirmEpoch===undefined && equal(draft,saved)) return true;
        const submitted=confirmEpoch===undefined?draft:{...draft,epoch:confirmEpoch};
        update({saving:true,error:''});
        try {
            const result=await write<{draftVersion:number;draftEpoch:number|null}>(roomPath(room.id),{
                draft:submitted.text,draftEpoch:submitted.epoch,draftVersion:version,
                membershipVersion:room.membershipVersion,confirmAudience:confirmEpoch===undefined?undefined:true,
            },'PATCH');
            if (result.draftVersion!==version+1 || (submitted.text && result.draftEpoch!==submitted.epoch))
                throw new Error('草稿回执与提交内容不符');
            const unchanged=latest.current.draft===draft;
            update({saving:false,version:result.draftVersion,saved:submitted,draft:unchanged?submitted:latest.current.draft});
            return unchanged;
        } catch {
            update({saving:false,error:confirmEpoch===undefined?'save':'review'});
            return false;
        } finally {
            refresh();
            if (active.current && latest.current.draft!==draft && !equal(latest.current.draft,latest.current.saved)) void flush();
        }
    }

    useLayoutEffect(()=>{
        const d=latest.current;
        if (d.saving || room.draftVersion<=d.version) return;
        const saved=cloud(room);
        if (!equal(d.draft,d.saved) && !equal(d.draft,saved)) {
            update({conflict:true,error:''});
            return;
        }
        update({draft:saved,saved,version:room.draftVersion,conflict:false,error:''});
    },[room.draftVersion,state.saving]);
    useEffect(()=>{
        active.current=true;
        const save=()=>void flush();
        const lastChance=()=>{if (!latest.current.error) save();};
        if (equal(latest.current.draft,latest.current.saved)) remember(key);
        else save();
        window.addEventListener('pagehide',lastChance);
        window.addEventListener('online',save);
        return ()=>{
            active.current=false;
            clearTimeout(timer.current);
            window.removeEventListener('pagehide',lastChance);
            window.removeEventListener('online',save);
            // Logout clears the owner's storage before this cleanup. Never submit under a new session.
            if (stored(key)) lastChance();
        };
    },[]);
    function edit(text:string) {
        const {draft,saved}=latest.current;
        const previous=draft.text?draft:saved;
        update({draft:{text,epoch:text && previous.text?previous.epoch:room.epoch},error:''});
        clearTimeout(timer.current);
        if (!text) void flush();
        else timer.current=window.setTimeout(flush,650);
    }
    function resolve(keep:boolean) {
        const saved=cloud(room);
        update({draft:keep?latest.current.draft:saved,saved,version:room.draftVersion,conflict:false,error:''});
        void flush();
    }
    return {...state,edit,flush,resolve};
}
