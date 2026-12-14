import {PreviewImage} from './PreviewImage';
import {useRef, useState} from 'react';
import {usePolling} from './usePolling';
import {ApiError, errorMessage, post} from './api';
import {Icon} from './WorkspaceControls';
import './assistant.css';

type Profile = {deleted: boolean; revision: number; displayName: string; avatar: string; style: string; instructions: string; introduced: boolean};
const path = '/assistant/profile';

export function useAssistantProfile() {
    const {data: profile, error, refresh, setData} = usePolling<Profile>(path);
    async function save(value: Profile) {
        const result = await post<Profile>(path, value);
        setData(result);
    }

    return {profile, error, refresh, save};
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
    const {profile, save, refresh, error} = assistant;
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

    async function clear(action: 'reset' | 'delete') {
        if (!profile || busy) return;
        const title = action === 'reset' ? '重置私人助手' : '删除私人助手';
        if (!window.confirm(title + '？\n\n普通聊天也会失去全部共享长期记忆，包括偏好、人物档案、账号关联和分享授权。助手设置与当前助手会话将被清除，无法撤销。\n\n普通聊天原文、外部文件及渠道连接保留。已授权的渠道仍可接收新消息。')) return;
        setBusy(true);
        setMessage('');
        setFailed('');
        try {
            await post(path + '/' + action, {revision: profile.revision, confirmation: 'CLEAR_SHARED_MEMORY'});
            window.location.replace(location.pathname);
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
        </div>
        <div className="settings-actions">
            {message && <span role="status" className="settings-note">{message}</span>}
            {failed && <span role="alert" className="settings-error">{failed}</span>}
            <button className="settings-button" type="button" disabled={busy}
                onClick={() => {setFailed(''); setMessage(''); setDraft(undefined); refresh();}}>重新载入</button>
            <button className="settings-button ink" disabled={!draft || busy}>{profile?.deleted ? '保存并重新创建' : '保存'}</button>
        </div>
        {!profile?.deleted && <div className="settings-actions">
            <button type="button" className="settings-button" disabled={busy} onClick={() => void clear('reset')}>重置私人助手</button>
            <button type="button" className="settings-button" disabled={busy} onClick={() => void clear('delete')}>删除私人助手</button>
        </div>}
    </form>;
}

export function Welcome({assistant, compose, configure, disabled}: {
    assistant: AssistantState; compose: (text: string) => void; configure: () => void; disabled: boolean;
}) {
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const {profile, save, refresh} = assistant;
    if (!profile || profile.introduced) return null;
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
