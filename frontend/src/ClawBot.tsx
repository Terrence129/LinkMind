import {useEffect, useEffectEvent, useState} from 'react';
import {QRCodeCanvas} from 'qrcode.react';
import {api, errorMessage, post} from './api';
import {usePollingVisible} from './usePolling';

type Scan = {attempt: string; content: string};
const base = '/channel/clawbot/';
const instructions: Record<string,string> = {
    wait: '用自己的微信扫描二维码，然后在手机上确认。',
    scaned: '已扫码，请在手机微信上确认连接。',
    retry: '暂时无法获取扫码状态，正在重试…',
    pin: '请填写手机微信显示的验证码。',
};

export function ClawBotLogin({refresh}: {refresh: () => void}) {
    const [scan,setScan] = useState<Scan>();
    const [state,setState] = useState('');
    const [error,setError] = useState('');
    const [busy,setBusy] = useState(false);
    const [pin,setPin] = useState<string>();
    const changed = useEffectEvent(refresh);
    const verifying = state === 'pin';
    const visible = usePollingVisible();

    async function start() {
        setBusy(true);
        setError('');
        try {
            setScan(await api<Scan>(base+'login',{method:'POST'},16000));
            setState('wait');
        } catch (failure) { setError(errorMessage(failure)); }
        finally { setBusy(false); }
    }

    async function cancel() {
        setBusy(true);
        setError('');
        try {
            await post(base+'cancel',{attempt:scan?.attempt});
            setScan(undefined);
            setPin(undefined);
        } catch (failure) { setError(errorMessage(failure)); }
        finally { setBusy(false); refresh(); }
    }

    useEffect(() => {
        if (!scan || verifying || busy || !visible) return;
        const controller = new AbortController();
        let timer: number;
        async function check(code?: string) {
            let status: string;
            try {
                const result = await api<{status:string}>(base+'poll',{
                    method:'POST', signal:controller.signal, headers:{'Content-Type':'application/json'},
                    body:JSON.stringify({attempt:scan?.attempt,pin:code}),
                },42000);
                status = result.status;
            } catch { status = 'retry'; }
            if (controller.signal.aborted) return;
            if (code) setPin(undefined);
            if (status === 'confirmed' || !instructions[status]) {
                setScan(undefined);
                if (status !== 'confirmed') setError(status === 'verify_code_blocked' ? '验证次数过多，请稍后重试。'
                    : status === 'binded_redirect' ? '该微信已有关联，请先在微信中核对绑定。' : '二维码已失效，请重新扫码。');
                changed();
                return;
            }
            setState(status);
            if (status !== 'pin' && !code) timer = window.setTimeout(check,status === 'retry' ? 3000 : 1000);
        }
        void check(pin);
        return () => { controller.abort(); window.clearTimeout(timer); };
    }, [scan, verifying, pin, busy, visible]);

    return <>
        <div className="settings-row">
            <span className="settings-label"><strong>用微信连接私人助手</strong>
                <small>只接收你发到「微信 ClawBot」的私聊。原微信连接、好友和群聊保持不变。</small></span>
            <button className="settings-button" type="button" disabled={busy} onClick={scan ? cancel : start}>
                {scan ? '取消扫码' : busy ? '正在获取二维码…' : '扫码连接'}</button>
        </div>
        {scan && <div className="clawbot-scan">
            {!verifying && <QRCodeCanvas value={scan.content} size={204} marginSize={4} role="img" aria-label="微信 ClawBot 绑定二维码"/>}
            <p role="status">{instructions[state]}</p>
            {verifying && <form onSubmit={event=>{
                event.preventDefault();
                setPin(String(new FormData(event.currentTarget).get('code')));
                setState('scaned');
            }}>
                <input type="password" name="code" inputMode="numeric" pattern="[0-9]{1,16}" maxLength={16}
                    required autoComplete="one-time-code" aria-label="微信验证码"/>
                <button className="settings-button" disabled={busy} type="submit">确认验证码</button>
            </form>}
        </div>}
        {error && <p className="settings-error" role="alert">{error}</p>}
    </>;
}
