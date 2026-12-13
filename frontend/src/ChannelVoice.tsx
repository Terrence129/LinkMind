import {useEffect, useRef, useState} from 'react';
import {api} from './api';

type Info = {seconds:number; transcript?:string};

export function ChannelVoice({thread,message,revision,allowed}: {
    thread:string; message:string; revision:string; allowed:boolean;
}) {
    const path='/wechat/threads/'+encodeURIComponent(thread)+'/actions/voice?'+new URLSearchParams({message,revision});
    const button=useRef<HTMLButtonElement>(null);
    const audio=useRef<HTMLAudioElement>(null);
    const [info,setInfo]=useState<Info>();
    const [failed,setFailed]=useState(false);
    const [playing,setPlaying]=useState(false);
    useEffect(()=>{
        if (!allowed) return;
        const controller=new AbortController();
        const observer=new IntersectionObserver(entries=>{
            if (!entries.some(e=>e.isIntersecting)) return;
            observer.disconnect();
            api<Info>(path+'&info=true',{signal:controller.signal}).then(setInfo)
                .catch(()=>{if (!controller.signal.aborted) setFailed(true);});
        });
        observer.observe(button.current!);
        const track=audio.current!;
        return ()=>{observer.disconnect();controller.abort();track.pause();};
    },[allowed,path]);

    function toggle() {
        const track=audio.current!;
        if (!track.paused) {track.pause();return;}
        document.querySelectorAll<HTMLAudioElement>('audio[data-linkmind]').forEach(a=>a.pause());
        setFailed(false);
        track.src='/api'+path;
        void track.play().catch(e=>{if (e.name!=='AbortError') setFailed(true);});
    }

    const seconds=info?.seconds;
    const label=!allowed?'未开启媒体读取':failed?'暂不可用，点击重试':seconds?seconds+' 秒':'语音';
    return <>
        <button type="button" ref={button} className="channel-voice" disabled={!allowed}
            style={{width:Math.min(258,71+9*(seconds ?? 3))}}
            aria-label={(playing?'停止播放':'播放')+' · '+label} aria-pressed={playing}
            onClick={toggle}>
            <svg width="18" height="20" viewBox="0 0 18 20" aria-hidden="true">
                <path fill="currentColor" d="M1 10 4 7a5 5 0 0 1 0 6Z"/>
                <g fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round">
                    <path d="M7.6 5.3a7.4 7.4 0 0 1 0 9.4"/>
                    <path d="M11.4 2a12.2 12.2 0 0 1 0 16"/>
                </g>
            </svg>
            {seconds ? seconds+'″' : '语音'}
        </button>
        <audio data-linkmind ref={audio} preload="none" onPlaying={()=>setPlaying(true)}
            onPause={()=>setPlaying(false)} onEnded={()=>setPlaying(false)}
            onLoadedMetadata={e=>{
                const duration=e.currentTarget.duration;
                if (Number.isFinite(duration)) setInfo(prev=>({...prev,seconds:Math.max(1,Math.round(duration))}));
            }}
            onError={()=>{setFailed(true);setPlaying(false);}}/>
        {(!allowed || failed) && <small className="channel-voice-hint" role="status">{label}</small>}
        {allowed && info?.transcript && <p className="channel-transcript" dir="auto">{info.transcript}</p>}
    </>;
}
