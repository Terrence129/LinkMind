import {useEffect, useRef, useState} from 'react';
import type {RefObject} from 'react';
import {accountFetch, api, ApiError, errorMessage} from './api';
import type {History, Message} from './api';
import './voice.css';

type Mode = 'TEXT' | 'MATCH' | 'VOICE' | 'BOTH' | 'AUTO';
export type Settings = {
    configured: boolean;
    scopes: {scope: string; label: string; parent: string | null}[];
    preferences: {scope: string; mode: Mode | null; voice: string | null; enabled: boolean}[];
    sounds: {id: string; name: string; status: string; custom: boolean; model: "Flash" | "Plus"; language: string; gender: string; sample: string}[];
};
type Clips = {messages: string[]; choice: {enabled: boolean; mode: Mode}};
export type Transcript = {clip?: string; text: string};
const glyph = {
    mic: 'M9 5a3 3 0 0 1 6 0v7a3 3 0 0 1-6 0z M5 11v1a7 7 0 0 0 14 0v-1 M12 19v3',
    wave: 'M3 10v4 M7.5 6v12 M12 3v18 M16.5 7v10 M21 10v4',
    listen: 'M3 9h4l5-5v16l-5-5H3z M16 9a4.5 4.5 0 0 1 0 6 M19 5.5a9 9 0 0 1 0 13',
    stop: 'M7 7h10v10H7z', cancel: 'M6 6l12 12M18 6 6 18', check: 'M5 12l4 4L19 6',
    play: 'M7 5l11 7-11 7z', pause: 'M8 6h2v12H8z M14 6h2v12h-2z', send: 'M12 20V4M5 11l7-7 7 7',
    download: 'M12 3v12m-5-5 5 5 5-5M4 16v4h16v-4',
};
export function SoundIcon({name}: {name: keyof typeof glyph}) {
    return <svg width="19" height="19" viewBox="0 0 24 24" aria-hidden="true" stroke="currentColor"
        fill={['play','pause','stop'].includes(name) ? 'currentColor' : 'none'} strokeWidth="1.8"
        strokeLinecap="round" strokeLinejoin="round"><path d={glyph[name]}/></svg>;
}

function time(seconds: number) {
    return Math.floor(seconds / 60) + ':' + String(Math.floor(seconds % 60)).padStart(2, '0');
}

export async function toWave(blob: Blob, max: number) {
    if (blob.size > 20_000_000) throw new Error('文件过大，请选择较短的录音');
    const context = new AudioContext({sampleRate: 16000});
    try {
        const clip = await context.decodeAudioData(await blob.arrayBuffer());
        if (!clip.duration || clip.duration > max + .5) throw new Error('录音时长不能超过 ' + max + ' 秒');
        const n = Math.min(clip.length, max * clip.sampleRate);
        const bytes = new ArrayBuffer(n * 2 + 44);
        const v = new DataView(bytes);
        const tag = (at: number, word: string) => [...word].forEach((ch,i) => v.setUint8(at+i,ch.charCodeAt(0)));
        tag(0,'RIFF'); v.setUint32(4,n*2+36,true); tag(8,'WAVEfmt '); v.setUint32(16,16,true);
        v.setUint16(20,1,true); v.setUint16(22,1,true); v.setUint32(24,clip.sampleRate,true);
        v.setUint32(28,clip.sampleRate*2,true); v.setUint16(32,2,true); v.setUint16(34,16,true);
        tag(36,'data'); v.setUint32(40,n*2,true);
        const channels = Array.from({length:clip.numberOfChannels}, (_,i)=>clip.getChannelData(i));
        for (let i=0; i<n; i++) {
            let sample = 0;
            for (const channel of channels) sample += channel[i];
            v.setInt16(44+i*2,Math.round(Math.max(-1,Math.min(1,sample/channels.length))*32767),true);
        }
        return new Blob([bytes],{type:'audio/wav'});
    } finally { void context.close(); }
}

export async function sound(path: string, body: object, signal?: AbortSignal) {
    const response=await accountFetch('/voice'+path,{method:'POST',headers:{'Content-Type':'application/json'},
        body:JSON.stringify(body), signal:AbortSignal.any([AbortSignal.timeout(180000),...(signal ? [signal] : [])])});
    if (!response.ok) {
        const error=await response.json().catch(()=>({}));
        throw new ApiError(response.status,error.message || '音频暂时不可用');
    }
    return response.blob();
}

function silence() {
    document.querySelectorAll<HTMLAudioElement>('audio[data-linkmind]').forEach(audio=>audio.pause());
}

export function useAudioUrl(blob?: Blob) {
    const [url,setUrl]=useState('');
    useEffect(()=>{
        if (!blob) { setUrl(''); return; }
        const link=URL.createObjectURL(blob);
        setUrl(link);
        return ()=>URL.revokeObjectURL(link);
    },[blob]);
    return url;
}

export function Player({src,label,auto=false}: {src:string;label:string;auto?:boolean}) {
    const ref=useRef<HTMLAudioElement>(null);
    const [playing,setPlaying]=useState(false);
    const [duration,setDuration]=useState(0);
    const [position,setPosition]=useState(0);
    const [failed,setFailed]=useState(false);
    function play() {
        const track=ref.current!;
        if (!track.paused) return track.pause();
        silence();
        setFailed(false);
        if (track.error) track.load();
        void track.play().catch(e=>{ if (e.name!=='NotAllowedError' && e.name!=='AbortError') setFailed(true); });
    }
    useEffect(()=>{
        const track=ref.current;
        if (auto && src) play();
        return ()=>track?.pause();
    },[auto,src]);
    return <div className="voice-player" role="group" aria-label={label}>
        <audio data-linkmind ref={ref} src={src || undefined} preload="metadata"
            onPlay={()=>setPlaying(true)} onPause={()=>setPlaying(false)}
            onLoadedMetadata={e=>setDuration(e.currentTarget.duration)}
            onTimeUpdate={e=>setPosition(e.currentTarget.currentTime)}
            onEnded={()=>{setPosition(0);setPlaying(false);}} onError={()=>setFailed(true)}/>
        <button type="button" className="voice-disc" title={playing?'暂停':'播放'} aria-label={(playing?'暂停':'播放')+label} onClick={play}>
            <SoundIcon name={playing?'pause':'play'}/></button>
        {failed ? <span role="alert">无法播放，请重试</span> : <>
            <input type="range" min={0} max={duration || 1} step={.05} value={position}
                aria-label={label+'进度'} onChange={e=>{ref.current!.currentTime=Number(e.target.value);}}/>
            <span>{time(position || duration)}</span></>}
        <a href={src} download="LinkMind.wav" aria-label="下载音频" title="下载音频"><SoundIcon name="download"/></a>
    </div>;
}

export function Recorder({limit,done,cancel,title}: {limit:number;done:(b:Blob)=>void;cancel:()=>void;title:string}) {
    const stop=useRef<()=>void>(()=>{});
    const canvas=useRef<HTMLCanvasElement>(null);
    const [elapsed,setElapsed]=useState(-1);
    const [error,setError]=useState('');
    const [finishing,setFinishing]=useState(false);
    const finish=useRef(done);
    useEffect(()=>{finish.current=done;},[done]);
    useEffect(()=>{
        let mounted=true, started=false;
        let media:MediaStream | undefined, context:AudioContext | undefined, frame=0, timer=0;
        let recorder:MediaRecorder | undefined;
        const release=()=>{
            cancelAnimationFrame(frame);
            clearTimeout(timer);
            media?.getTracks().forEach(t=>t.stop());
            if (context && context.state!=='closed') void context.close();
        };
        async function start() {
            silence();
            try {
                media=await navigator.mediaDevices.getUserMedia({audio:{channelCount:1},video:false});
                if (!mounted) {release();return;}
                context=new AudioContext();
                const meter=context.createAnalyser();
                meter.fftSize=1024;
                context.createMediaStreamSource(media).connect(meter);
                const values=new Float32Array(meter.fftSize), peaks:number[]=[];
                const pieces:Blob[]=[];
                recorder=new MediaRecorder(media);
                recorder.ondataavailable=e=>{if (e.data.size) pieces.push(e.data);};
                recorder.onerror=()=>{started=false; release(); if(mounted) setError('录音中断，请重试');};
                recorder.onstop=async()=>{
                    release();
                    if (!mounted || !started) return;
                    setFinishing(true);
                    try {
                        const wave=await toWave(new Blob(pieces,{type:recorder!.mimeType}),limit);
                        if (mounted) finish.current(wave);
                    } catch { if (mounted) setError('录音太短或格式不可用，请重录'); }
                };
                stop.current=()=>{
                    if (recorder?.state==='recording') {recorder.stop();release();}
                };
                recorder.start();
                started=true;
                const startTime=performance.now();
                let tick=0;
                const draw=(now:number)=>{
                    if (!mounted || !canvas.current) return;
                    frame=requestAnimationFrame(draw);
                    if (now-tick<55) return;
                    tick=now;
                    setElapsed(Math.max(0,Math.floor((now-startTime)/1000)));
                    meter.getFloatTimeDomainData(values);
                    let peak=0;
                    for (const value of values) peak=Math.max(peak,Math.abs(value));
                    peaks.push(Math.min(1,peak*3)); if (peaks.length>150) peaks.shift();
                    const target=canvas.current, width=Math.round(target.clientWidth*2);
                    target.width=width;target.height=56;
                    const pen=target.getContext('2d')!;
                    pen.strokeStyle=getComputedStyle(target).color;pen.lineWidth=4;pen.lineCap='round';
                    for (let i=0;i<width/9;i++) {
                        const h=Math.max(1,(peaks[peaks.length-1-i] ?? 0)*24);
                        pen.beginPath();pen.moveTo(width-5-i*9,28-h);pen.lineTo(width-5-i*9,28+h);pen.stroke();
                    }
                };
                frame=requestAnimationFrame(draw);
                timer=window.setTimeout(stop.current,limit*1000-250);
            } catch {
                release();
                if (mounted) setError('无法录音，请允许浏览器使用麦克风');
            }
        }
        void start();
        return ()=>{mounted=false; if (recorder?.state==='recording') recorder.stop(); release();};
    },[limit]);
    return <div className="voice-capture" role="group" aria-label={title} onKeyDown={e=>{if (e.key==='Escape') cancel();}}>
        <button className="icon-button" type="button" aria-label="取消录音" title="取消录音" onClick={cancel}><SoundIcon name="cancel"/></button>
        {error ? <span role="alert">{error}</span> : <>
            <span role="status">{finishing?'处理中…':elapsed<0?'等待麦克风…':title}</span>
            <canvas ref={canvas} aria-hidden="true"/>
            {elapsed>=0 && <time>{time(elapsed)}</time>}
            <button type="button" className="voice-disc" disabled={elapsed<0 || finishing} onClick={()=>stop.current()}
                aria-label="结束录音" title="结束录音"><SoundIcon name="check"/></button>
        </>}
    </div>;
}

function Review({blob,cancel,send}: {blob:Blob;cancel:()=>void;send:()=>void}) {
    const url=useAudioUrl(blob);
    return <div className="voice-capture">
        <button className="icon-button" type="button" aria-label="丢弃录音" title="丢弃录音" onClick={cancel}><SoundIcon name="cancel"/></button>
        {url && <Player src={url} label="录音"/>}
        <button type="button" className="voice-disc" onClick={send} aria-label="发送录音" title="发送录音"><SoundIcon name="send"/></button>
    </div>;
}

type ComposeProps = {
    conversation:string; editor:RefObject<HTMLTextAreaElement|null>; blocked:boolean; canRecordNote:boolean;
    enabled:boolean; settings:()=>void; insert:(text:string)=>void; send:(note:Transcript)=>void;
    report:(error:string)=>void; busy:(value:boolean)=>void;
};

export function VoiceComposer(props:ComposeProps) {
    const [action,setAction]=useState<'dictate'|'note'>();
    const [preview,setPreview]=useState<Blob>();
    const [pending,setPending]=useState(false);
    const [late,setLate]=useState('');
    const original=useRef({text:'',start:0,end:0});
    const request=useRef<AbortController | null>(null);
    useEffect(()=>()=>request.current?.abort(),[]);
    function cancel() {
        request.current?.abort();setAction(undefined);setPreview(undefined);setPending(false);setLate('');props.busy(false);
    }
    function record(mode:'note'|'dictate') {
        if (!props.enabled) {props.settings();return;}
        const field=props.editor.current!;
        original.current={text:field.value,start:field.selectionStart,end:field.selectionEnd};
        setAction(mode);props.busy(true);props.report('');
    }
    function insert(text:string,append=false) {
        const field=props.editor.current!;
        if (!append && original.current.text!==field.value) {setLate(text);return;}
        const {start,end}=append?{start:field.value.length,end:field.value.length}:original.current;
        const next=field.value.slice(0,start)+text+field.value.slice(end);
        if (next.length>20000) {props.report('草稿超过 20000 字，请先精简');setLate(text);return;}
        props.insert(next);cancel();
        requestAnimationFrame(()=>{field.focus();field.setSelectionRange(start+text.length,start+text.length);});
    }
    async function convert(wave:Blob) {
        const abort=new AbortController();request.current=abort;
        setPending(true);
        const body=new FormData();
        body.set('file',wave,'recording.wav');
        if (action==='note') body.set('conversation',props.conversation);
        try {
            const result=await api<Transcript>('/voice/transcribe',{method:'POST',body,signal:abort.signal},75000);
            if (abort.signal.aborted) return;
            if (action==='note') {
                if (props.editor.current?.value) {props.report('请先处理当前草稿，再发送录音');return;}
                cancel();props.send(result);
            } else insert(result.text);
        } catch(e) {if (!abort.signal.aborted) {props.report(errorMessage(e)); if (!preview) cancel();}}
        finally {if(!abort.signal.aborted) setPending(false);}
    }
    if (action) return <div className="voice-active">
        {pending || late ? <div className="voice-capture"><span role="status">{late || '正在转写…'}</span>
            {late && <button type="button" onClick={()=>insert(late,true)}>追加到草稿</button>}
            <button type="button" onClick={cancel}>{late?'丢弃':'取消'}</button></div>
        : preview ? <Review blob={preview} cancel={cancel} send={()=>void convert(preview)}/>
        : <Recorder limit={300} title={action==='dictate'?'口述中':'录制语音'} cancel={cancel}
            done={blob=>action==='note'?setPreview(blob):void convert(blob)}/>}
    </div>;
    return <div className="voice-buttons">
        <button type="button" className="icon-button" disabled={props.blocked} aria-label="口述" title="口述，转写后可编辑"
            onClick={()=>record('dictate')}><SoundIcon name="mic"/></button>
        {props.canRecordNote && <button type="button" className="voice-disc" disabled={props.blocked}
            aria-label="发语音" title="发语音" onClick={()=>record('note')}><SoundIcon name="wave"/></button>}
    </div>;
}

export function useVoice(conversation:string,history:History|null,report:(error:string)=>void) {
    const [clips,setClips]=useState<Clips>();
    const [version,refresh]=useState(0);
    // Persist only this tab's pending turn IDs and input medium, never audio or text.
    const key='linkmind.voice.'+conversation;
    const submitted=useRef(new Map<string,boolean>());
    useEffect(()=>{
        try {submitted.current=new Map<string,boolean>(JSON.parse(sessionStorage.getItem(key) ?? '[]'));}
        catch {submitted.current.clear();}
    },[key]);
    function persist() {
        try {
            if (submitted.current.size) sessionStorage.setItem(key,JSON.stringify([...submitted.current]));
            else sessionStorage.removeItem(key);
        } catch { /* The current tab can still finish without session storage. */ }
    }
    useEffect(()=>{
        function changed() {refresh(v=>v+1);}
        window.addEventListener('voice-settings',changed);
        return ()=>{window.removeEventListener('voice-settings',changed);silence();};
    },[]);
    useEffect(()=>{
        if (!history) return;
        const abort=new AbortController();
        api<Clips>('/voice/web/'+conversation,{signal:abort.signal}).then(data=>{if (!abort.signal.aborted) setClips(data);}).catch(()=>{});
        return ()=>abort.abort();
    },[conversation,version,history?.messages.length]);
    const enabled=!!clips?.choice.enabled;
    useEffect(()=>{
        if (!clips || !history || !submitted.current.size) return;
        for (const turn of history.turns) {
            if (!submitted.current.has(turn.id) || turn.state==='QUEUED' || turn.state==='RUNNING') continue;
            const last=history.messages.filter(m=>m.role==='assistant' && m.turnId===turn.id).at(-1);
            if (turn.state==='COMPLETED' && last && !last.revision) continue;
            const spoken=!!submitted.current.get(turn.id);
            submitted.current.delete(turn.id);
            persist();
            if (!enabled || turn.state!=='COMPLETED' || !last?.revision || clips.messages.includes(last.id)) continue;
            const format=history.tools?.slice().reverse().find(t=>t.turnId===turn.id && t.tool==='reply_format' && t.state==='SUCCEEDED');
            const mode=(format?.receipt as {mode?:string})?.mode ?? clips.choice.mode;
            if (mode!=='VOICE' && mode!=='BOTH' && !(mode==='MATCH' && spoken)) continue;
            void sound('/web/'+conversation+'/'+last.id,{revision:last.revision,reply:true})
                .then(()=>refresh(v=>v+1)).catch(e=>report(errorMessage(e)));
        }
    },[history,enabled,clips,conversation,report]);
    return {enabled,has:(message:Message)=>clips?.messages.includes(message.id),
        submitted:(turn:string,note:boolean)=>{
            if (!enabled && !note) return;
            submitted.current.set(turn,note);
            persist();
            refresh(v=>v+1);
        }};
}

export function ReadAloud({message,conversation,enabled,settings}:{
    message:Message;conversation:string;enabled:boolean;settings:()=>void;
}) {
    const [blob,setBlob]=useState<Blob>();
    const [loading,setLoading]=useState(false);
    const [error,setError]=useState('');
    const abort=useRef<AbortController | null>(null);
    const url=useAudioUrl(blob);
    useEffect(()=>()=>abort.current?.abort(),[]);
    function close() {abort.current?.abort();setBlob(undefined);setLoading(false);setError('');}
    async function read() {
        if (!enabled) return settings();
        if (blob || loading) {close();return;}
        silence();
        setLoading(true);setError('');
        const controller=new AbortController();abort.current=controller;
        try {
            const audio=await sound('/web/'+conversation+'/'+message.id,{revision:message.revision,reply:false},controller.signal);
            if (!controller.signal.aborted) setBlob(audio);
        } catch (e) {if (!controller.signal.aborted) setError(errorMessage(e));}
        finally {if (!controller.signal.aborted) setLoading(false);}
    }
    return <><button type="button" className="icon-button" title={blob||loading?'停止朗读':'朗读'}
        aria-label={blob||loading?'停止朗读':'朗读'} onClick={()=>void read()}>
        <SoundIcon name={blob||loading?'stop':'listen'}/></button>
        {loading && <span role="status">正在合成…</span>}{url && <Player key={url} label="朗读" src={url} auto/>}
        {error && <span role="alert">{error}</span>}</>;
}
