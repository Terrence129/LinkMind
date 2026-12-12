import {useState} from 'react';
import {usePolling} from './usePolling';
import {api,errorMessage,post} from './api';
import {Player,Recorder,SoundIcon,sound,toWave,useAudioUrl} from './Voice';
import type {Settings} from './Voice';

const modes={MATCH:'语音来就语音回',TEXT:'只回文字',VOICE:'优先语音',BOTH:'文字和语音',AUTO:'由助手判断'};
const statuses: Record<string,string>={OK:'可用',CREATING:'创建待核对',DEPLOYING:'处理中',UNDEPLOYED:'未通过',
    UNAVAILABLE:'工作空间不匹配',DELETING:'云端删除待核对'};

export default function VoiceSettings() {
    const {data,setData,error:loadError,refresh}=usePolling<Settings>('/voice');
    const [scope,setScope]=useState('global');
    const [busy,setBusy]=useState(false);
    const [error,setError]=useState('');
    const [open,setOpen]=useState(false);
    const [name,setName]=useState('');
    const [sample,setSample]=useState<Blob>();
    const [recording,setRecording]=useState(false);
    const [consent,setConsent]=useState(false);
    const [line,setLine]=useState('你好，我是你的助手。今天有什么安排？');
    const [preview,setPreview]=useState<Blob>();
    const [deleting,setDeleting]=useState('');
    const sampleUrl=useAudioUrl(sample);
    const audio=useAudioUrl(preview);
    async function change(send:()=>Promise<Settings>) {
        if (busy) return;
        setError('');setBusy(true);setPreview(undefined);
        try {
            setData(await send());
            window.dispatchEvent(new Event('voice-settings'));
            return true;
        } catch(e) {
            setError(errorMessage(e));
            await api<Settings>('/voice').then(setData).catch(()=>{});
        } finally {setBusy(false);}
        return false;
    }
    if (loadError) return <p role="alert">{loadError} <button onClick={refresh}>重试</button></p>;
    if (!data) return <p role="status">正在读取声音设置…</p>;
    const preference=(scope:string)=>data.preferences.find(p=>p.scope===scope);
    const enabled=data.configured && !!preference('global')?.enabled;
    const global=scope==='global';
    const parent=data.scopes.find(s=>s.scope===scope)?.parent;
    const own=preference(scope);
    const current=own?.voice ?? (parent && preference(parent)?.voice) ?? preference('global')?.voice ?? data.sounds[0].id;
    const mode=own?.mode ?? (parent && preference(parent)?.mode) ?? preference('global')?.mode ?? 'MATCH';
    const active=data.sounds.find(s=>s.id===current);
    function save(values:object,at=scope) {
        void change(()=>post<Settings>('/voice/settings',{...preference(at),scope:at,...values}));
    }
    async function listen() {
        setBusy(true);setError('');setPreview(undefined);
        try {setPreview(await sound('/preview',{voice:current,text:line}));}
        catch(e) {setError(errorMessage(e));}
        finally {setBusy(false);}
    }
    function close() {
        setOpen(false);setRecording(false);setName('');setConsent(false);setSample(undefined);
    }
    async function clone() {
        if (!sample || !consent || !name.trim()) return;
        const body=new FormData();
        body.set('name',name.trim());body.set('consent','true');body.set('file',sample,'voice.wav');
        if (await change(()=>api<Settings>('/voice/profiles',{method:'POST',body},75000))) close();
    }
    return <section className="voice-settings">
        <div className="voice-row">
            <div><strong>云端语音</strong><p>百炼 · 新加坡</p></div>
            <button type="button" className="voice-toggle" role="switch" aria-label="云端语音" aria-checked={enabled}
                disabled={!data.configured || busy} onClick={()=>{close();save({enabled:!enabled},'global');}}><span/></button>
        </div>
        {!data.configured && <p className="voice-help">服务端还未配置语音。请在本机 .env.local 中设置 DASHSCOPE_WORKSPACE_ID 和 DASHSCOPE_API_KEY，重启后端后再启用。</p>}
        <p>启用后，录音和获准读取的语音将发送到百炼转写。朗读与语音回复只提交说稿和所选音色。已授权的好友和群聊接待也会沿用这里的设置。</p>
        <fieldset disabled={busy}>
            <legend>回复偏好</legend>
            <label className="voice-row">应用到
                <select value={scope} onChange={e=>{setScope(e.target.value);setPreview(undefined);}}>
                    {data.scopes.map(s=><option key={s.scope} value={s.scope}>{s.parent && s.parent!=='global'?'会话 · ':''}{s.label}</option>)}
                </select>
            </label>
            <label className="voice-row">回复方式
                <select value={own?.mode ?? (global?mode:'')} onChange={e=>save({mode:e.target.value || null})}>
                    {!global && <option value="">跟随上级{!own?.mode?' · '+modes[mode as keyof typeof modes]:''}</option>}
                    {Object.entries(modes).map(([id,label])=><option key={id} value={id}>{label}</option>)}
                </select>
            </label>
            <label className="voice-row">音色
                <select value={own?.voice ?? (global?current:'')} onChange={e=>save({voice:e.target.value || null})}>
                    {!global && <option value="">跟随上级{!own?.voice?' · '+(active?.name ?? '已失效'):''}</option>}
                    {!active && <option value={current} disabled>音色已失效，请重选</option>}
                    {data.sounds.map(s=><option key={s.id} value={s.id} disabled={s.status!=='OK'}>
                        {s.name}{s.custom?' · 克隆':''}{s.status!=='OK'?' · '+statuses[s.status]:''}
                    </option>)}
                </select>
            </label>
            {!active && <p role="alert">已选声音不可用，请重新选择。</p>}
            <div className="voice-sample">
                <input aria-label="试听内容" value={line} maxLength={500} onChange={e=>setLine(e.target.value)}/>
                <button type="button" disabled={!enabled || active?.status!=='OK' || !line.trim()} onClick={()=>void listen()}>
                    <SoundIcon name="play"/>试听</button>
            </div>
            {audio && <Player src={audio} label="音色试听" auto/>}
        </fieldset>
        <fieldset disabled={busy}>
            <legend>我的声音</legend>
            {data.sounds.filter(s=>s.custom).map(s=><div key={s.id} className="voice-row">
                <div><strong>{s.name}</strong><p>{statuses[s.status]}</p></div>
                <div className="voice-line">
                    {s.status!=='DELETING' && s.status!=='UNAVAILABLE' &&
                        <button type="button" onClick={()=>void change(()=>post('/voice/profiles/'+s.id+'/refresh'))}>刷新状态</button>}
                    {deleting===s.id ? <>
                        <button type="button" onClick={()=>setDeleting('')}>取消</button>
                        <button type="button" className="danger" onClick={()=>void change(()=>api('/voice/profiles/'+s.id,{method:'DELETE'}))}>确认删除云端音色</button>
                    </> : <button type="button" disabled={s.status==='UNAVAILABLE'} className="danger" onClick={()=>setDeleting(s.id)}>删除</button>}
                </div>
            </div>)}
            {!open ? <button className="voice-add" type="button" disabled={!enabled} onClick={()=>setOpen(true)}>＋ 克隆音色</button>
            : <div className="voice-clone">
                <input placeholder="给声音取个名字" aria-label="音色名称" maxLength={40} value={name} onChange={e=>setName(e.target.value)}/>
                <p>请提供 3–60 秒清晰的单人录音，建议 10–20 秒。样本仅用于创建音色，原声不在 LinkMind 留存。云端音色可在这里删除。</p>
                {recording ? <Recorder title="录制样本" limit={60} done={b=>{setSample(b);setRecording(false);}} cancel={()=>setRecording(false)}/>
                    : <div className="voice-line">
                        <button type="button" onClick={()=>{setSample(undefined);setRecording(true);}}><SoundIcon name="mic"/>{sample?'重新录制':'录制样本'}</button>
                        <label className="voice-file">上传音频<input type="file" accept="audio/*" onChange={e=>{
                            const file=e.target.files?.[0];e.target.value='';
                            if (!file) return;
                            setSample(undefined);setError('');setBusy(true);
                            void toWave(file,60).then(setSample).catch(()=>setError('请上传不超过 60 秒的有效音频')).finally(()=>setBusy(false));
                        }}/></label>
                    </div>}
                {sampleUrl && <Player label="音色样本" src={sampleUrl}/>}
                <label className="voice-consent"><input type="checkbox" checked={consent} onChange={e=>setConsent(e.target.checked)}/>
                    我拥有样本使用权，允许提交给百炼克隆声音，并在选用后用于朗读和获准的对外回复。</label>
                <div className="voice-line"><button type="button" onClick={close}>取消</button>
                    <button type="button" className="primary" disabled={!name.trim() || !sample || !consent} onClick={()=>void clone()}>创建音色</button></div>
            </div>}
        </fieldset>
        {busy && <p role="status">处理中…</p>}{error && <p role="alert">{error}</p>}
    </section>;
}
