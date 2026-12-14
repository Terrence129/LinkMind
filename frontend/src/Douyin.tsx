import {PreviewImage} from './PreviewImage';
import {useState} from 'react';
import {errorMessage, post, type AvailableModel} from './api';
import {ChannelSettings} from './Wechat';
import type {Face} from './ChannelAvatar';
import {usePolling} from './usePolling';

type Session = {
    binding?: {connection: string; version: number} | null;
    state: string; nickname?: string; generation: string | null; qr: string | null; account: string | null;
    enabled: boolean; gap: boolean; restricted: boolean; lastReceived: string | null;
};

const states: Record<string, string> = {
    UNCONFIGURED: '当前 LinkMind 用户未获准连接抖音，请检查后端 LINKMIND_DOUYIN_OWNER 设置。',
    CONFIRM: '请核对扫码账号。确认后将绑定为助手，收发仍保持关闭。',
    NOT_INSTALLED: '未找到内置抖音服务，请检查本机安装包。',
    OTHER_ACCOUNT: '当前已绑定其他抖音账号，现有绑定和授权保持不变。',
    ACCOUNT_MISMATCH: '当前账号与授权身份不符，未启用收发。',
    OFF: '使用独立的助手抖音号扫码。首次扫码后需确认绑定，收发需单独开启。',
    STARTING: '正在启动本机服务…', SCAN: '用助手抖音号扫码，在手机上确认登录。',
    ONLINE: '已登录', RECONNECTING: '正在重连，接收可能中断。', LOGIN_REQUIRED: '登录失效，请重新扫码。',
    EXPIRED: '二维码已过期，请重新扫码。', VERIFY: '抖音要求额外验证。请在本机浏览器新打开的验证页完成操作，再回到这里。若没有打开，请取消后重新扫码。',
    AUTHENTICATING: '已完成验证，正在等待抖音确认登录…',
    VERIFY_FAILED: '抖音验证未完成或已过期，请重新扫码。',
    UNAVAILABLE: '本机服务暂时不可用。请检查账号状态后重试。',
};

export function DouyinSettings({models, account, refresh}: {models: AvailableModel[]; account: Face; refresh: () => void}) {
    const [pending, setPending] = useState(false);
    const [issue, setIssue] = useState('');
    const {data, error, setData} = usePolling<Session>('/channel/douyin', !pending, 2000);
    async function change(action: 'login' | 'confirm' | 'cancel' | 'logout' | 'unbind') {
        if (!data || pending) return;
        if (action === 'unbind' && (!data.binding || !window.confirm(
            `解除抖音账号 ${data.account} 的绑定？收发将停止，原配对和授权失效。本机资料和历史记录会保留，再次使用需重新扫码授权。`
        ))) return;
        setPending(true);
        setIssue('');
        try {
            const body = action === 'unbind' ? data.binding :
                {generation: data.generation, account: action === 'confirm' ? data.account : undefined};
            setData(await post<Session>('/channel/douyin/' + action, body));
            refresh();
        } catch (failure) {
            setIssue(errorMessage(failure));
        } finally { setPending(false); }
    }
    const state = data?.state;
    const confirming = state === 'CONFIRM';
    const online = state === 'ONLINE' || state === 'RECONNECTING';
    const scanning = confirming || state === 'SCAN' || state === 'STARTING' || state === 'VERIFY' || state === 'AUTHENTICATING';
    const canConnect = state && !['UNCONFIGURED','NOT_INSTALLED','OTHER_ACCOUNT'].includes(state);
    return <>
        <section className="settings-block douyin-account" aria-labelledby="douyin-account-heading">
            <h3 id="douyin-account-heading">助手账号</h3>
            <div className="settings-card">
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>{confirming ? data?.nickname || '待绑定的抖音账号' : data?.account ? account.name || '已绑定账号' : '登录抖音'}</strong>
                        {confirming && <small>抖音 UID · {data?.account}</small>}
                        <small role="status">{state ? states[state] : '正在读取账号状态…'}</small>
                        {online && <small>{data?.enabled ? '收发已开启' : '收发已关闭'} · 只显示本机可用记录</small>}
                        {data?.lastReceived && <small>最后收到新消息 · {new Date(data.lastReceived).toLocaleString('zh-CN', {hour12: false})}</small>}
                        {data?.gap && <small>接收记录有缺口，暂时无法确认完整的回复名单。</small>}
                        {data?.restricted && <small>平台拒绝了发送请求，自动发信已暂停。</small>}
                        {data?.enabled && <small>请先关闭收发再退出或重新登录。</small>}
                    </div>
                    {confirming && <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('confirm')}>确认绑定</button>}
                    {canConnect && !data?.enabled && <button type="button" className="settings-button"
                        disabled={pending} onClick={() => void change(online ? 'logout' : scanning ? 'cancel' : 'login')}>
                        {online ? '退出登录' : scanning ? '取消' : '扫码登录'}
                    </button>}
                    {data?.binding && <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('unbind')}>解除绑定</button>}
                </div>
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
