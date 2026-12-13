import {useState} from 'react';
import {errorMessage} from './api';
import {Player, SoundIcon, sound, useAudioUrl} from './Voice';
import type {Settings} from './Voice';

type Sound = Settings['sounds'][number];
type Props = {
    sounds: Sound[];
    active?: Sound;
    enabled: boolean;
    busy: boolean;
    inherited: boolean;
    canInherit: boolean;
    select: (id: string | null) => void;
};

const prices = {
    Flash: '每百万 Token 输入 $0.23，输出 $1.87',
    Plus: '每万计费字符 $0.30，汉字按 2 个字符计'
};

export default function VoiceLibrary({sounds, active, enabled, busy, inherited, canInherit, select}: Props) {
    const [model,setModel] = useState(active?.model ?? 'Flash');
    const [query,setQuery] = useState('');
    const [gender,setGender] = useState('');
    const [line,setLine] = useState('');
    const [loading,setLoading] = useState('');
    const [error,setError] = useState('');
    const [preview,setPreview] = useState<{voice: Sound; blob: Blob}>();
    const audio = useAudioUrl(preview?.blob);
    const catalog = sounds.filter(s=>s.model===model && s.status==='OK');
    const matches = catalog.filter(s=>(!gender || s.gender===gender) &&
        [s.name,s.language,s.id].some(value=>value.toLowerCase().includes(query.trim().toLowerCase())));

    async function listen(voice: Sound) {
        setLoading(voice.id);
        setError('');
        setPreview(undefined);
        try {
            const blob = await sound('/preview',{voice:voice.id,text:line.trim() || voice.sample});
            setPreview({voice,blob});
        } catch (e) {
            setError(errorMessage(e));
        } finally {
            setLoading('');
        }
    }

    return <fieldset className="voice-library" disabled={busy || !!loading}>
        <legend>音色库</legend>
        <div className="voice-row">
            <div>{inherited?'跟随上级':'当前使用'} · <strong>{active?.status==='OK' ?
                [active.name,active.model,active.language].join(' · ') : '音色已失效，请重选'}</strong></div>
            {canInherit && <button type="button" onClick={()=>select(null)}>恢复跟随</button>}
        </div>
        <div className="voice-models" role="group" aria-label="合成模型">
            {(['Flash','Plus'] as const).map(m=><button type="button" key={m} aria-pressed={model===m}
                onClick={()=>{setModel(m);setQuery('');setGender('');setPreview(undefined);setError('');}}>
                <strong>{m}</strong><span>{prices[m]}</span>
            </button>)}
        </div>
        <p>新加坡站美元标价，试听也计费。<a href="https://www.alibabacloud.com/help/en/model-studio/model-pricing"
            target="_blank" rel="noreferrer">查看官方价格 ↗</a>　选用后才会更改当前入口的模型和音色。</p>
        <div className="voice-line">
            <input aria-label="搜索音色" placeholder="搜索名称、语言或音色 ID" value={query} onChange={e=>setQuery(e.target.value)}/>
            <select aria-label="筛选声音" value={gender} onChange={e=>setGender(e.target.value)}>
                <option value="">全部声音</option><option value="女">女声</option><option value="男">男声</option>
            </select>
        </div>
        <input aria-label="试听内容" placeholder="自定义试听内容，留空使用对应语言的示例" value={line}
            maxLength={500} onChange={e=>setLine(e.target.value)}/>
        <p role="status">{matches.length} 个音色 · {enabled?'请使用音色支持的语言，中文可选多语种与方言。':'开启云端语音后可试听。'}</p>
        {error && <p role="alert">{error}</p>}
        {preview && audio && <div className="voice-line"><strong>{preview.voice.name} · {preview.voice.language}</strong>
            <Player src={audio} label="音色试听" auto/></div>}
        <div className="voice-results" key={model+query+gender} role="list" aria-label="可选音色">
            {matches.map(s=>{
                const selected=s.id===active?.id;
                return <div className="voice-row" key={s.id} role="listitem" data-selected={selected}>
                    <div><strong>{s.name}</strong><p>{s.language}{s.gender && ' · '+s.gender+'声'}</p></div>
                    <button type="button" disabled={!enabled} aria-label={'试听 '+s.name+' '+s.language} onClick={()=>void listen(s)}>
                        <SoundIcon name="play"/>{loading===s.id?'合成中':'试听'}</button>
                    <button type="button" disabled={selected && !inherited} onClick={()=>select(s.id)}>
                        {selected && !inherited?'已选用':selected?'固定使用':'选用'}</button>
                </div>;
            })}
            {!matches.length && <p>没有匹配的音色，请更换关键词或筛选条件。</p>}
        </div>
    </fieldset>;
}
