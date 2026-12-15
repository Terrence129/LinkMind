import {PreviewImage} from './PreviewImage';
import {useState} from 'react';
import {errorMessage, post, type AvailableModel} from './api';
import {ChannelSettings} from './Wechat';
import type {Face} from './ChannelAvatar';
import {usePolling} from './usePolling';

type Session = {
    binding?: {connection: string; version: number} | null;
    state: string; nickname?: string; generation: string | null; qr: string | null; account: string | null;
    recovery?: {total:number; checked:number; pending:number; recovered:number; unanchored:number; incomplete:boolean};
    sender?: {background:boolean; visible:boolean; qr?:string; draft:boolean;
        replies?: {latest?:string; accepted:number; failed:number; uncertain:number}};
    webIssue?: string; web?: 'OFF' | 'UNVERIFIED' | 'INBOX' | 'READY'; enabled: boolean; gap: boolean; restricted: boolean; lastReceived: string | null;
};

const states: Record<string, string> = {
    UNCONFIGURED: '当前 LinkMind 用户未获准连接抖音，请检查后端 LINKMIND_DOUYIN_OWNER 设置。',
    CONFIRM: '请核对扫码账号。确认后将绑定为助手，收发仍保持关闭。',
    NOT_INSTALLED: '未找到内置抖音服务，请检查本机安装包。',
    OTHER_ACCOUNT: '当前已绑定其他抖音账号，现有绑定和授权保持不变。',
    ACCOUNT_MISMATCH: '当前账号与授权身份不符，未启用收发。',
    OFF: '使用独立的助手抖音号扫码。首次扫码后需确认绑定，收发需单独开启。',
    STARTING: '正在获取抖音登录二维码…', SCANNED: '已扫码，请在手机上确认登录。',
    QR_RETRY: '获取二维码时连接中断，正在自动重试…', QR_REFUSED: '手机端已拒绝这次登录。',
    QR_FAILED: '未能获取抖音二维码，请稍后重试。', QR_NETWORK: '登录服务连接失败，请检查网络后重试。',
    QR_REJECTED: '抖音暂未允许获取二维码，请稍后重试。', QR_RESPONSE: '抖音登录服务响应异常，请稍后重试。',
    QR_INTERRUPTED: '扫码状态查询中断，请重新获取二维码。',
    SCAN: '用助手抖音号扫码，在手机上确认登录。',
    ONLINE: '已登录', RECONNECTING: '正在重连，接收可能中断。', LOGIN_REQUIRED: '登录失效，请重新扫码。',
    EXPIRED: '二维码已过期，请重新扫码。', VERIFY: '抖音要求额外验证。请在本机浏览器新打开的验证页完成操作，再回到这里。若没有打开，请取消后重新扫码。',
    VERIFYING: '正在等待本机验证结果。', AUTHENTICATING: '已完成验证，正在等待抖音确认登录…',
    VERIFY_FAILED: '抖音验证未完成或已过期，请重新扫码。',
    UNAVAILABLE: '本机服务暂时不可用。请检查账号状态后重试。',
};

function HistoryCoverage({data}: {data:Session}) {
    const r=data.recovery;
    if (!r) return <small>历史连续性待核对</small>;
    if (!r.total) return <small>暂无可核对的授权会话。</small>;
    const summary=r.pending ? '正在补查历史' : data.gap ? '部分历史待核对' : '已核对授权会话';
    return <details>
        <summary>{summary} · {r.checked}/{r.total}</summary>
        <small>已补入 {r.recovered} 条可查看的记录，不补发回复。仅核对已授权会话中可读取的消息。</small>
        {r.incomplete && <small>有无法解析的消息。</small>}
        {r.unanchored>0 && <small>{r.unanchored} 个会话没有断线前的记录可供比对，无法判断是否漏收。</small>}
        {!r.pending && r.checked+r.unanchored<r.total && <small>部分会话未找到断线前的消息或平台未返回完整记录。</small>}
    </details>;
}

export function DouyinSettings({models, account, refresh}: {models: AvailableModel[]; account: Face; refresh: () => void}) {
    const [pending, setPending] = useState(false);
    const [issue, setIssue] = useState('');
    const {data, error, setData} = usePolling<Session>('/channel/douyin', !pending, 2000);
    const [draft,setDraft]=useState<{text:string; token:string; generation:string|null}>();
    async function change(action: 'login' | 'confirm' | 'cancel' | 'logout' | 'unbind' | 'web' | 'verify' | 'draft', command?:string) {
        if (!data || pending) return;
        if (action === 'unbind' && (!data.binding || !window.confirm(
            `解除抖音账号 ${data.account} 的绑定？收发将停止，原配对和授权失效。本机资料和历史记录会保留，再次使用需重新扫码授权。`
        ))) return;
        setPending(true);
        setIssue('');
        try {
            const body = action === 'web' || action==='draft' ?
                {generation:data.generation,binding:data.binding,action:command,token:command==='clear'?draft?.token:undefined}
                : action === 'unbind' ? data.binding :
                {generation: data.generation, account: action === 'confirm' ? data.account : undefined};
            if (action==='draft') {
                const result=await post<{text:string;token:string}>('/channel/douyin/draft',body);
                setDraft(command==='read' ? {...result,generation:data.generation} : undefined);
                return;
            }
            setDraft(undefined);
            setData(await post<Session>('/channel/douyin/' + action, body));
            refresh();
        } catch (failure) {
            setIssue(errorMessage(failure));
        } finally { setPending(false); }
    }
    const state = data?.state;
    const replies=data?.sender?.replies;
    const confirming = state === 'CONFIRM';
    const online = state === 'ONLINE' || state === 'RECONNECTING';
    const scanning = confirming || state === 'SCAN' || state === 'SCANNED' || state === 'QR_RETRY' || state === 'STARTING' || state === 'VERIFY' || state === 'VERIFYING' || state === 'AUTHENTICATING';
    const canConnect = state && !['UNCONFIGURED','NOT_INSTALLED','OTHER_ACCOUNT'].includes(state);
    return <>
        <section className="settings-block douyin-account" aria-labelledby="douyin-account-heading">
            <h3 id="douyin-account-heading">助手账号</h3>
            <div className="settings-card">
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>{confirming ? data?.nickname || '待绑定的抖音账号' : data?.account ? account.name || '已绑定账号' : '登录抖音'}</strong>
                        {confirming && <small>抖音 UID · {data?.account}</small>}
                        <small role="status">{pending ? '正在处理…' : state ? states[state] || states.UNAVAILABLE : '正在读取账号状态…'}</small>
                    </div>
                    {state==='VERIFY' && <button type="button" className="settings-button" disabled={pending}
                        onClick={()=>void change('verify')}>打开验证页</button>}
                    {confirming && <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('confirm')}>确认绑定</button>}
                    {canConnect && !data?.enabled && <button type="button" className="settings-button"
                        disabled={pending} onClick={() => void change(online ? 'logout' : scanning ? 'cancel' : 'login')}>
                        {online ? '退出登录' : scanning ? '取消' : '扫码登录'}
                    </button>}
                    {data?.binding && <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('unbind')}>解除绑定</button>}
                </div>
                {online && data && <>
                    <div className="settings-row">
                        <div className="settings-label">
                            <strong>收信 · {!data.enabled ? '已关闭' : state==='ONLINE' ? '正在接收' : '重连中'}</strong>
                            {data.enabled && data.lastReceived && <small>最近收到 · {new Date(data.lastReceived).toLocaleString('zh-CN', {hour12:false})}</small>}
                            {data.enabled && (data.gap || data.recovery) && <HistoryCoverage data={data}/>}
                        </div>
                    </div>
                    <div className="settings-row">
                        <div className="settings-label">
                            <strong>发信 · {!data.enabled ? '已关闭' : state!=='ONLINE' ? '等待重连' : data.restricted ? '暂停'
                                : data.web==='INBOX' ? '会话列表已加载' : data.web==='READY' ? '后台已连接' : '客户端'}</strong>
                            {replies?.latest && <details>
                                <summary>近 24 小时回复 · 平台接受 {replies.accepted} · 失败 {replies.failed} · 待核对 {replies.uncertain}</summary>
                                <small>最近生成于 {new Date(replies.latest).toLocaleString('zh-CN',{hour12:false})}。仅统计收到消息后生成的回复，详情见活动记录。</small>
                            </details>}
                            {data.enabled && data.web==='INBOX' && <small>发送时自动定位会话，再核对账号与收件人。</small>}
                            {data.enabled && data.webIssue && <small>{data.webIssue}</small>}
                            {data.enabled && data.restricted && data.web==='OFF' && <small>客户端发送受限（10509），可启用后台发送。</small>}
                            {data.enabled && <small>后台仅发送已授权的文字，打开会话可能标记已读。开启后重启自动恢复，结果以回执为准。</small>}
                        </div>
                        {state==='ONLINE' && data.enabled && data.sender && <button type="button" className="settings-button" disabled={pending}
                            onClick={()=>void change('web',data.sender?.background?'off':'on')}>
                            {data.sender.background?'关闭后台发送':'开启后台发送'}</button>}
                    </div>
                    {data.enabled && data.sender?.background && <>
                        {data.sender.qr && <div className="douyin-login">
                            <PreviewImage download={false} alt="请使用同一个抖音账号扫码验证发信" src={'data:image/png;base64,'+data.sender.qr}/>
                        </div>}
                        {data.sender.draft && <div className="settings-row">
                            <div className="settings-label">
                                <strong>未发送的草稿</strong>
                                {draft && draft.generation===data.generation && <>
                                    <textarea readOnly aria-label="未发送的文字" value={draft.text}/>
                                    <button className="settings-button" disabled={pending} onClick={()=>void navigator.clipboard.writeText(draft.text)
                                        .catch(()=>setIssue('未能复制，请手动选择文字复制。'))}>复制</button>
                                    <button className="settings-button" disabled={pending} onClick={()=>{
                                        if (window.confirm('清除输入框中显示的这份草稿？此操作不会发送消息。')) void change('draft','clear');
                                    }}>清除草稿</button>
                                </>}
                            </div>
                            <button className="settings-button" disabled={pending} onClick={()=>void change('draft','read')}>查看草稿</button>
                        </div>}
                        {(data.web==='UNVERIFIED' || data.web==='INBOX' || data.sender.visible) && <div className="settings-row">
                            <div className="settings-label"><strong>验证发信账号</strong>
                                <small>{data.sender.visible?'在验证窗口中完成登录或处理草稿，再返回后台。':'扫码不可用或需要额外验证时，可在本机打开专用窗口。'}</small>
                            </div>
                            {!data.sender.visible && <button className="settings-button" disabled={pending}
                                onClick={()=>void change('web','verify')}>打开验证窗口</button>}
                            <button className="settings-button" disabled={pending} onClick={()=>void change('web','resume')}>
                                {data.sender.visible?'返回后台':'重新连接'}</button>
                        </div>}
                    </>}
                </>}
                {state === 'SCAN' && data?.qr && <div className="douyin-login">
                    <PreviewImage download={false} alt="抖音登录二维码" src={'data:image/png;base64,' + data.qr}/>
                    <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('login')}>重新生成</button>
                </div>}
            </div>
        </section>
        {(issue || error) && <p role="alert" className="settings-error">{issue || error}</p>}
        {!confirming && data?.account && <ChannelSettings key={data.account} application="douyin" models={models} account={account}/>}
        <p className="settings-note">支持文字私信、普通群消息和作品卡片。收到卡片不会下载或分析视频。</p>
    </>;
}
