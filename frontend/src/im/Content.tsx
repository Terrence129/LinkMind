import {useState} from 'react';
import {api, errorMessage} from '../api';
import {formatDateTime} from '../dateTime';
import {MessageAttachment} from '../MessageAttachment';
import {Player} from '../Voice';
import {Avatar, Failure, Glyph, Modal} from './Controls';
import {Profile} from './People';
import {mediaUrl, summary, type Media, type Message, type Session} from './data';

function Attachment({file,kind}:{file:Media;kind:Message['kind']}) {
    const src=mediaUrl(file.id);
    if (kind==='VOICE' && file.mime==='audio/wav') return <Player label="语音消息" src={src}/>;
    const type=file.mime.startsWith('image/')?'image':file.mime.startsWith('video/')?'video':file.mime.startsWith('audio/')?'audio'
        :file.mime==='text/plain'?'text':file.mime==='application/pdf'?'pdf':'file';
    return <MessageAttachment key={file.id} file={{type,name:file.name,bytes:file.bytes,preview:src,
        thumbnail:file.thumbnail?src+'/thumbnail':undefined,download:src+'?download=true'}}/>;
}

export function Body({session,message:m}:{session:Session;message:Message}) {
    const [opened,open]=useState(false);
    if(m.recalledAt) return <small>消息已撤回</small>;
    const agent=m.cardKind==='AGENT';
    const card=agent?m.card?.agent:m.card?.human;
    const coordinates=m.latitude+', '+m.longitude;
    let address:URL|undefined;
    try {if(m.url) address=new URL(m.url);} catch { /* Unavailable links stay as plain text. */ }
    return <>
        {m.attachment && <Attachment file={m.attachment} kind={m.kind}/>}
        {m.kind==='LOCATION' && <a className="im-file" rel="noopener noreferrer" target="_blank"
            href={'https://www.openstreetmap.org/?mlat='+m.latitude+'&mlon='+m.longitude+'#map=16/'+m.latitude+'/'+m.longitude}>
            <Glyph name="location"/><span className="im-summary"><strong>{m.text || '查看位置'}</strong><small>{coordinates}</small></span>
            <Glyph name="external"/>
        </a>}
        {m.kind==='LINK' && (address && ['https:','http:'].includes(address.protocol) ?
            <a className="im-file" rel="noopener noreferrer" target="_blank" href={address.href} title={address.href}>
                <Glyph name="link"/><span className="im-summary"><strong>{m.text || address.href}</strong><small dir="ltr">{address.host}</small></span>
                <Glyph name="external"/>
            </a> : m.url)}
        {m.kind==='CARD' && m.card && <>
            <button className="im-file" onClick={()=>open(true)}>
                <Avatar identity={m.card.owner} card={card} agent={agent}/><span className="im-summary"><strong>{card?.name}</strong>
                    <small>{agent?'Agent 名片':'个人名片'} · @{m.card.username}</small></span><Glyph name="chevron"/>
            </button>
            {opened && <Profile person={m.card} initial={m.cardKind || 'HUMAN'} session={session} close={()=>open(false)}/>}
        </>}
        {m.kind==='BUNDLE' && <>
            <button className="im-bundle" onClick={()=>open(true)}>
                <strong>聊天记录 · {m.items.length} 条</strong>
                {m.items.slice(0,3).map((v,i)=><small key={i}>{v.sender.name}{v.senderKind==='AGENT'?' (Agent)':''} · {summary(v)}</small>)}
            </button>
            {opened && <Modal title="合并转发的聊天记录" close={()=>open(false)} wide>
                {m.items.map((item,i)=><div className="im-forwarded" key={i}>
                    <small>{item.sender.name}{item.senderKind==='AGENT'?' · Agent':''} · {formatDateTime(item.createdAt)}</small>
                    <Body session={session} message={item}/>
                </div>)}
            </Modal>}
        </>}
        {m.text && !['LOCATION','LINK','BUNDLE'].includes(m.kind) && <p dir="auto">{m.text}</p>}
    </>;
}

const languages={zh:'中文',en:'英语',ja:'日语',ko:'韩语',fr:'法语',es:'西班牙语',de:'德语'};
type TranslatorAPI = {create:(options:{sourceLanguage:string;targetLanguage:string})=>Promise<{translate:(text:string)=>Promise<string>;destroy:()=>void}>};
const translator=(window as Window & {Translator?:TranslatorAPI}).Translator;
export const localTranslation=Boolean(translator);

export function Translate({message,service,close}:{message:Message;service:boolean;close:()=>void}) {
    const [source,from]=useState('en');
    const [target,to]=useState('zh');
    const [result,show]=useState('');
    const [error,warn]=useState('');
    const [busy,wait]=useState(false);
    const options=Object.entries(languages).map(([id,label])=><option key={id} value={id}>{label}</option>);
    async function translate() {
        wait(true);warn('');show('');
        try {
            if(service) {
                const response=await api<{text:string}>('/im/translation',{method:'POST',headers:{'Content-Type':'application/json'},
                    body:JSON.stringify({messageId:message.id,target})},25000);
                show(response.text);
            } else {
                const engine=await translator!.create({sourceLanguage:source,targetLanguage:target});
                try {show(await engine.translate(message.text));} finally {engine.destroy();}
            }
        } catch(e) {warn(service?errorMessage(e):'浏览器暂不支持此语言组合，或语言包不可用。');}
        finally {wait(false);}
    }
    return <Modal title="翻译 · 仅自己可见" close={close}>
        <p>{message.text}</p>
        <small>{service?'仅将所选正文交给服务器配置的本地翻译服务。':'由本机浏览器翻译，首次使用可能需要下载语言包。'}</small>
        <div className="im-line">
            {!service && <label className="im-grow">原文<select value={source} disabled={busy} onChange={e=>{from(e.target.value);show('');}}>{options}</select></label>}
            <label className="im-grow">译为<select value={target} disabled={busy} onChange={e=>{to(e.target.value);show('');}}>{options}</select></label>
            <button className="im-primary" disabled={busy || (!service && target===source)} onClick={translate}>{busy?'翻译中…':'翻译'}</button>
        </div>
        <Failure error={error}/>
        {result && <p role="status" dir="auto">{result}</p>}
    </Modal>;
}
