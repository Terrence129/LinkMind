import {PreviewImage} from './PreviewImage';
import {useEffect, useState} from 'react';
import {api, errorMessage} from './api';
import {usePolling} from './usePolling';

type Device = {state: string; username?: string; revision: string | null; qr?: string};
const labels: Record<string,string> = {
    OFF: '连接独立助手微信号后，可先手动聊天。', MISSING: '此版本未随包提供微信组件，请安装含微信的 LinkMind。',
    MIGRATION: '已有微信连接。请先停用独立服务，完成离线备份和资料准备，再确认迁入。',
    OCCUPIED: '本机微信组件已由其他用户使用。', LOGIN: '正在登录，请在手机上确认…',
    LOGOUT: '正在核对退出结果…', SCAN: '请用助手微信号扫码，在手机上确认',
    CONFIRM: '请核对助手微信号，再绑定到 LinkMind。', ONLINE: '微信已连接',
    PAUSED: '微信已断开，登录资料已保留。', LOGGED_OUT: '已退出微信', EXPIRED: '登录已过期，请重新连接。',
    MISMATCH: '登录身份与原记录不符，已暂停收发。请退出后使用原账号登录。',
    UNAVAILABLE: '服务暂不可用，请核对安装包和资料目录后重试。', RECONNECTING: '正在重连',
    LOGIN_REQUIRED: '登录失效，请重新登录。', FAILED: '操作未完成，请核对手机状态。',
};

export function WechatDevice({refresh}: {refresh: () => void}) {
    const [busy,setBusy]=useState(false);
    const [problem,setProblem]=useState('');
    const device=usePolling<Device>('/wechat/device',!busy,2000);
    const current=device.data;
    const state=current?.state ?? '';
    useEffect(()=>{ if (state) refresh(); },[state,refresh]);
    if (state==='REPLAY') return null;
    async function change(action:string) {
        if (!current || busy) return;
        if (action==='FRESH' && !window.confirm('确认不迁入原连接？原微信资料和回执保留，新账号不会沿用原授权、配对或接管状态。请先停用旧服务。')) return;
        if (action==='REMOVE' && !window.confirm('解除微信连接并停用原授权？保留本机资料和历史凭证。')) return;
        if (action==='LOGOUT' && !window.confirm('要退出这个微信号吗？下次使用需重新登录。')) return;
        setBusy(true);
        setProblem('');
        try {
            const next=await api<Device>('/wechat/device',{method:'POST',headers:{'Content-Type':'application/json'},
                body: JSON.stringify({action,revision:current.revision})},35000);
            device.setData(next);
            refresh();
        } catch (failure) { setProblem(errorMessage(failure)); }
        finally { setBusy(false); }
    }
    const button=(action:string,label:string)=><button type="button" className="channel-action" disabled={busy}
        onClick={()=>void change(action)}>{label}</button>;
    return <section className="wx-device" aria-label="微信登录">
        <strong>{current?.username || '助手微信号'}</strong>
        <span role="status">{busy?'正在处理…':labels[state] || '正在读取登录状态…'}</span>
        {current?.qr && !device.error && !busy && <PreviewImage download={false} imageClass="wechat-login-qr" alt="助手微信登录二维码"
            src={'data:image/png;base64,'+current.qr}/>}
        <div className="wx-buttons">
            {['OFF','PAUSED','LOGGED_OUT','EXPIRED','LOGIN_REQUIRED','FAILED','UNAVAILABLE'].includes(state) &&
                button('CONNECT',state==='OFF'?'连接微信':'重新连接')}
            {state==='MIGRATION' && <>{button('IMPORT','迁入 LinkMind')}{button('FRESH','保留原件，改用新连接')}</>}
            {['LOGIN','SCAN','CONFIRM'].includes(state) && button('CANCEL','取消登录')}
            {state==='CONFIRM' && button('CONFIRM','确认绑定')}
            {['ONLINE','RECONNECTING'].includes(state) && button('DISCONNECT','断开')}
            {['ONLINE','MISMATCH','CONFIRM'].includes(state) && button('LOGOUT','退出微信')}
            {current?.revision && !['LOGIN','LOGOUT','SCAN'].includes(state) && button('REMOVE','移除连接')}
        </div>
        {(problem || device.error) && <span role="alert">{problem || device.error}</span>}
    </section>;
}
