import {PreviewImage} from './PreviewImage';
import {createContext, useEffect, useRef, useState} from 'react';
import {usePolling} from './usePolling';
import {ApiError, errorMessage, post} from './api';
import {Icon} from './WorkspaceControls';
import './assistant.css';

type Profile = {deleted: boolean; paused: boolean; generation: number; revision: number; displayName: string; avatar: string; style: string; instructions: string; introduced: boolean};
const path = '/assistant/profile';
export const AssistantStopped = createContext(false);
type Lifecycle = 'pause' | 'resume' | 'recreate' | 'reset' | 'delete';

export function useAssistantProfile(owner: string) {
    const {data: profile, error, refresh, setData} = usePolling<Profile>(path);
    const channel = useRef<BroadcastChannel | null>(null);
    useEffect(() => {
        const updates = new BroadcastChannel('linkmind.assistant.' + owner);
        channel.current = updates;
        updates.onmessage = refresh;
        return () => {updates.close(); channel.current = null;};
    }, [owner, refresh]);

    async function save(value: Profile) {
        const {revision, displayName, avatar, style, instructions, introduced} = value;
        setData(await post<Profile>(path, {revision, displayName, avatar, style, instructions, introduced}));
        channel.current?.postMessage('changed');
    }

    async function change(action: Lifecycle, revision: number) {
        const clear = action === 'reset' || action === 'delete';
        const result = await post<Profile>(path + '/' + action, clear
            ? {revision, confirmation: 'CLEAR_SHARED_MEMORY'} : {revision});
        channel.current?.postMessage('changed');
        if (clear) location.replace(location.pathname);
        else setData(result);
    }

    return {profile, error, refresh, save, change};
}

export type AssistantState = ReturnType<typeof useAssistantProfile>;

export function AssistantAvatar({profile,preview=false}: {profile?: Profile;preview?:boolean}) {
    if (preview && profile?.avatar) return <PreviewImage src={profile.avatar} alt="助手头像" imageClass="assistant-avatar"/>;
    return profile?.avatar ? <img alt="" className="assistant-avatar" src={profile.avatar}/> : <Icon name="assistant"/>;
}

async function thumbnail(file: File) {
    if (!['image/png', 'image/jpeg', 'image/webp'].includes(file.type) || file.size > 8 * 1024 * 1024) {
        throw new Error('请选择 8 MB 以内的 JPG、PNG 或 WebP 图片');
    }
    const image = await createImageBitmap(file);
    try {
        const canvas = document.createElement('canvas');
        canvas.width = canvas.height = 128;
        const context = canvas.getContext('2d')!;
        const side = Math.min(image.width, image.height);
        context.fillStyle = '#fff';
        context.fillRect(0, 0, 128, 128);
        context.drawImage(image, (image.width-side)/2, (image.height-side)/2, side, side, 0, 0, 128, 128);
        return canvas.toDataURL('image/jpeg', 0.9);
    } finally {
        image.close();
    }
}

export function AssistantSettings({assistant}: {assistant: AssistantState}) {
    const {profile, save, refresh, change, error} = assistant;
    const [draft, setDraft] = useState<Profile>();
    const [busy, setBusy] = useState(false);
    const [message, setMessage] = useState('');
    const [failed, setFailed] = useState('');
    const upload = useRef<HTMLInputElement>(null);
    const form = draft ?? profile;

    if (error) return <p role="alert" className="settings-error">{error} <button onClick={refresh}>重试</button></p>;
    if (!form) return <p className="settings-note" role="status">正在读取设置…</p>;

    function edit(change: Partial<Profile>) {
        setDraft({...form!, ...change});
        setMessage('');
        setFailed('');
    }

    async function select(file: File) {
        setBusy(true);
        setMessage('');
        try { edit({avatar: await thumbnail(file)}); }
        catch (failure) { setFailed(failure instanceof Error ? failure.message : '无法读取图片'); }
        finally { setBusy(false); }
    }

    async function manage(action: Lifecycle) {
        if (!profile || busy) return;
        if (action === 'reset' || action === 'delete') {
            const title = action === 'reset' ? '重置私人助手' : '删除私人助手';
            if (!window.confirm(title + '？\n\n普通聊天也会失去全部共享长期记忆，包括偏好、人物档案、账号关联和分享授权。当前助手对话、设置和临时研究结果会清除。已暂停的事项和观察授权将失效，无法撤销。\n\n保留普通聊天原文、明确另存的研究档案、外部文件和渠道连接。')) return;
        }
        setBusy(true);
        setMessage('');
        setFailed('');
        try {
            await change(action, profile.revision);
            setDraft(undefined);
            if (action === 'pause') setMessage('已暂停。对话历史和共享记忆已保留。');
            if (action === 'resume') setMessage('已恢复。不会补发暂停前的操作。');
            if (action === 'recreate') setMessage('已重新创建。旧记忆和委托不会恢复。');
        } catch (failure) {
            setFailed(errorMessage(failure));
        } finally { setBusy(false); }
    }

    async function submit() {
        if (!draft || busy) return;
        setBusy(true);
        setFailed('');
        try {
            await save(draft);
            setDraft(undefined);
            setMessage('已保存，后续请求会使用新设置。');
        } catch (failure) {
            setFailed(failure instanceof ApiError && failure.status === 409 ? '其他页面已更新，请先复制修改，再重新载入。' : errorMessage(failure));
        } finally { setBusy(false); }
    }

    return <form className="assistant-settings" onSubmit={event => {event.preventDefault(); void submit();}}>
        <div className="settings-card">
            <div className="settings-row">
                <span className="settings-label"><strong>{profile?.deleted ? '助手已删除' : profile?.paused ? '助手已暂停' : '持续工作已开启'}</strong>
                    <small>{profile?.deleted ? '你仍可继续聊天。重新创建后可再委托事项。'
                        : profile?.paused ? '仍可新建对话。恢复时不会补发旧操作，已单独暂停的事项需手动继续。'
                        : '暂停将停止新的委托、后台研究、周期任务和渠道自动回复。已派发的操作仍会留下回执。'}</small></span>
                <button type="button" className="settings-button" disabled={busy || !!draft}
                    onClick={() => void manage(profile?.deleted ? 'recreate' : profile?.paused ? 'resume' : 'pause')}>
                    {profile?.deleted ? '重新创建私人助手' : profile?.paused ? '恢复私人助手' : '暂停私人助手'}
                </button>
            </div>
        </div>
        {!profile?.deleted && <div className="settings-card">
            <div className="settings-row">
                <span className="assistant-portrait"><AssistantAvatar profile={form} preview/></span>
                <input type="file" ref={upload} hidden accept="image/jpeg,image/png,image/webp" onChange={event => {
                    const file = event.target.files?.[0];
                    event.target.value = '';
                    if (file) void select(file);
                }}/>
                <div className="assistant-buttons">
                    <button type="button" className="settings-button" disabled={busy} onClick={() => upload.current?.click()}>选择头像</button>
                    {form.avatar && <button type="button" className="settings-button" disabled={busy} onClick={() => edit({avatar: ''})}>移除</button>}
                </div>
            </div>
            <label className="settings-row"><span className="settings-label"><strong>助手名字</strong></span>
                <input type="text" value={form.displayName} maxLength={32} disabled={busy}
                    placeholder="私人助手" onChange={event => edit({displayName: event.target.value})}/></label>
            <label className="settings-row"><span className="settings-label"><strong>表达风格</strong></span>
                <textarea rows={2} value={form.style} maxLength={500} disabled={busy}
                    placeholder="简洁直接，先说结论，用中文和我交流。" onChange={event => edit({style: event.target.value})}/></label>
            <label className="settings-row"><span className="settings-label"><strong>长期指令</strong>
                <small>当前要求优先。这里的内容会发给所选模型，不会增加应用权限或自动创建任务。</small></span>
                <textarea rows={4} value={form.instructions} maxLength={2000} disabled={busy}
                    placeholder="比较方案时列出总价，注明遗漏的费用和不确定的假设。" onChange={event => edit({instructions: event.target.value})}/></label>
        </div>}
        <div className="settings-actions">
            {message && <span role="status" className="settings-note">{message}</span>}
            {failed && <span role="alert" className="settings-error">{failed}</span>}
            <button className="settings-button" type="button" disabled={busy}
                onClick={() => {setFailed(''); setMessage(''); setDraft(undefined); refresh();}}>重新载入</button>
            {!profile?.deleted && <button className="settings-button ink" disabled={!draft || busy}>保存</button>}
        </div>
        {!profile?.deleted && <div className="settings-actions">
            <button type="button" className="settings-button" disabled={busy} onClick={() => void manage('reset')}>重置私人助手</button>
            <button type="button" className="settings-button" disabled={busy} onClick={() => void manage('delete')}>删除私人助手</button>
        </div>}
    </form>;
}

export function Welcome({assistant, compose, configure, disabled}: {
    assistant: AssistantState; compose: (text: string) => void; configure: () => void; disabled: boolean;
}) {
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const {profile, save, refresh} = assistant;
    if (!profile || profile.introduced || profile.paused || profile.deleted) return null;
    async function skip() {
        if (!profile) return;
        setBusy(true);
        try { await save({...profile, introduced: true}); }
        catch (failure) {
            if (failure instanceof ApiError && failure.status === 409) refresh();
            else setError(errorMessage(failure));
        } finally { setBusy(false); }
    }
    return <section className="assistant-welcome" aria-label="初次见面">
        <span className="assistant-portrait"><AssistantAvatar profile={profile} preview/></span>
        <h2 className="empty">你好，我是{profile.displayName || '你的私人助手'}</h2>
        <p>告诉我你最近想推进的事，或者先看看我能帮你做什么。</p>
        <div className="assistant-buttons">
            <button className="where" disabled={busy || disabled} onClick={() => compose('结合你对我的了解，建议几件你能帮我做的事，等我选择。')}><Icon name="assistant"/><b>结合我的情况给建议</b></button>
            <button className="where" disabled={busy} onClick={configure}><Icon name="gear"/>设置名字和偏好</button>
            <button className="where" disabled={busy} onClick={() => void skip()}>跳过</button>
        </div>
        {error && <p role="alert">{error}</p>}
    </section>;
}
