import {useState} from 'react';
import {errorMessage, post, type AvailableModel} from './api';
import {ChannelSettings} from './Wechat';
import {usePolling} from './usePolling';

type Session = {
    state: string; generation: string | null; qr: string | null; account: string | null;
    enabled: boolean; gap: boolean; restricted: boolean; lastReceived: string | null;
};

const states: Record<string, string> = {
    UNCONFIGURED: '尚未配置获准接入的助手账号。普通个人号和普通群的自动接入许可仍需核实。',
    NOT_INSTALLED: '未找到内置抖音服务，请检查本机安装包。',
    OTHER_ACCOUNT: '当前已绑定其他抖音账号，现有绑定和授权保持不变。',
    ACCOUNT_MISMATCH: '当前账号与授权身份不符，未启用收发。',
    OFF: '使用独立的助手抖音号扫码。登录后可查看本机缓存，收发需单独开启。',
    STARTING: '正在启动本机服务…', SCAN: '用助手抖音号扫码，在手机上确认登录。',
    ONLINE: '已登录', RECONNECTING: '正在重连，接收可能中断。', LOGIN_REQUIRED: '登录失效，请重新扫码。',
    EXPIRED: '二维码已过期，请重新扫码。', VERIFY: '需要额外验证，请先在抖音客户端核实账号。',
    UNAVAILABLE: '本机服务暂时不可用。请检查账号状态后重试。',
};

export function DouyinSettings({models}: {models: AvailableModel[]}) {
    const [pending, setPending] = useState(false);
    const [issue, setIssue] = useState('');
    const {data, error, setData} = usePolling<Session>('/channel/douyin', !pending, 2000);
    async function change(action: 'login' | 'cancel' | 'logout') {
        if (!data || pending) return;
        setPending(true);
        setIssue('');
        try {
            setData(await post<Session>('/channel/douyin/' + action, {generation: data.generation}));
        } catch (failure) {
            setIssue(errorMessage(failure));
        } finally { setPending(false); }
    }
    const state = data?.state;
    const online = state === 'ONLINE' || state === 'RECONNECTING';
    const scanning = state === 'SCAN' || state === 'STARTING';
    const canConnect = state && !['UNCONFIGURED','NOT_INSTALLED','OTHER_ACCOUNT'].includes(state);
    return <>
        <section className="settings-block douyin-account" aria-labelledby="douyin-account-heading">
            <h3 id="douyin-account-heading">助手账号</h3>
            <div className="settings-card">
                <div className="settings-row">
                    <div className="settings-label">
                        <strong>{data?.account ? '抖音 · ' + data.account : '登录抖音'}</strong>
                        <small role="status">{state ? states[state] : '正在读取账号状态…'}</small>
                        {online && <small>{data?.enabled ? '收发已开启' : '收发已关闭'} · 只显示本机可用记录</small>}
                        {data?.lastReceived && <small>最后收到新消息 · {new Date(data.lastReceived).toLocaleString('zh-CN', {hour12: false})}</small>}
                        {data?.gap && <small>接收记录有缺口，暂时无法确认完整的回复名单。</small>}
                        {data?.restricted && <small>平台拒绝了发送请求，自动发信已暂停。</small>}
                        {data?.enabled && <small>请先关闭收发再退出或重新登录。</small>}
                    </div>
                    {canConnect && !data?.enabled && <button type="button" className="settings-button"
                        disabled={pending} onClick={() => void change(online ? 'logout' : scanning ? 'cancel' : 'login')}>
                        {online ? '退出登录' : scanning ? '取消' : '扫码登录'}
                    </button>}
                </div>
                {state === 'SCAN' && data?.qr && <div className="douyin-login">
                    <img alt="抖音登录二维码" src={'data:image/png;base64,' + data.qr}/>
                    <button type="button" className="settings-button" disabled={pending}
                        onClick={() => void change('login')}>重新生成</button>
                </div>}
            </div>
        </section>
        {(issue || error) && <p role="alert" className="settings-error">{issue || error}</p>}
        {data?.account && <ChannelSettings key={data.account} application="douyin" models={models}/>}
        <p className="settings-note">支持文字私信、普通群消息和作品卡片。收到卡片不会下载或分析视频。</p>
    </>;
}
