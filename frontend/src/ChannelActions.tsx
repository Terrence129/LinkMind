import {useRef, useState} from 'react';
import {reviewPending, staleDraft, type Status, type useHandoff} from './WechatComposer';
import {usePolling} from './usePolling';
import {api, ApiError, post} from './api';
import type {ChannelThread} from './Channel';
import type {Attachment} from './MessageAttachment';
import {emojiText} from './channelEmoji';
import {ActionMenu, Icon, type MenuAction} from './WorkspaceControls';

export type Message = {
    id: string; serverId: string; direction: string; sender: string; avatar: string | null; createdAt: string; text: string;
    share?: {id: string; title: string; author: string};
    quote?: {sender: string; serverId: string; direction: string; text: string}; sticker?: boolean;
    actions?: string[]; revision?: string; media?: Attachment[];
};
export type Destination = Pick<ChannelThread, 'title' | 'id' | 'kind'>;
type Mode = 'REPLY' | 'FORWARD' | 'FAVORITE' | 'SELECT';
type Result = {state: string; partial: boolean};

export function useChannelActions(thread: Destination, account: string, destinations: Destination[], refresh: () => void, handoff: ReturnType<typeof useHandoff>) {
    const [mode, setMode] = useState<Mode>();
    const [selected, setSelected] = useState<Message[]>([]);
    const [text, setText] = useState('');
    const [target, setTarget] = useState('');
    const [hint, setHint] = useState('');
    const [pending, setPending] = useState<string>();
    const [busy, setBusy] = useState(false);
    const locked = useRef(false);
    const draftRevision=useRef<number | undefined>(undefined);
    const path = '/wechat/threads/' + thread.id + '/actions';
    const destination=usePolling<{status:Status}>('/wechat/threads/'+target+'/actions/control',
        mode==='FORWARD' && !!target,3000);

    function clear() {
        draftRevision.current=undefined;
        setMode(undefined);
        setTarget('');
        setText('');
        setSelected([]);
        setPending(undefined);
        setHint('');
    }
    function start(action: Mode, message: Message) {
        clear();
        setSelected([message]);
        setMode(action);
    }
    async function copy(rows: Message[]) {
        try {
            await navigator.clipboard.writeText(rows.map(row => row.text).join('\n'));
            clear();
            setHint('已复制文本');
        } catch {
            setHint('无法访问剪贴板，请选中文本后复制。');
        }
    }
    function toolbar(message: Message, author: string) {
        const actions = message.actions ?? [];
        if (mode === 'SELECT') {
            const checked = selected.some(item => item.id === message.id);
            return (actions.includes('forward') || actions.includes('copy')) && <label className="channel-check">
                <input type="checkbox" aria-label={'选择 ' + author + ' 的消息'} checked={checked}
                    disabled={!checked && selected.length >= 100}
                    onChange={() => setSelected(previous => checked ? previous.filter(item => item.id !== message.id)
                        : [...previous, message])}/>
            </label>;
        }
        if (!actions.length || mode || pending) return null;
        const menu: MenuAction[] = [];
        if (actions.includes('favorite')) menu.push({label: '收藏', icon: 'favorite', run: () => start('FAVORITE', message)});
        if (actions.includes('forward') || actions.includes('copy'))
            menu.push({label: '多选消息', icon: 'select', run: () => start('SELECT', message)});
        if (actions.includes('copy')) menu.push({label: '复制文本', icon: 'copy', run: () => void copy([message])});
        return <div className="message-actions channel-tools" role="group" aria-label="消息操作">
            {actions.includes('reply') && <button className="icon-button" type="button" title="回复" aria-label="回复"
                onClick={() => start('REPLY', message)}><Icon name="reply"/></button>}
            {actions.includes('forward') && <button className="icon-button" type="button" title="转发" aria-label="转发"
                onClick={() => start('FORWARD', message)}><Icon name="forward"/></button>}
            {menu.length > 0 && <ActionMenu label="更多消息操作" actions={menu}/>}
        </div>;
    }

    function panel(messages: Message[]) {
        if (!mode && !hint) return null;
        const rows = messages.filter(row => selected.some(s => s.id === row.id && s.revision === row.revision));
        const changed = rows.length !== selected.length;
        const reply = mode === 'REPLY';
        const favorite = mode === 'FAVORITE';
        const forward = mode === 'FORWARD';
        const to = forward ? destinations.find(item => item.id === target) : thread;
        const names = new Map<string, number>();
        if (forward) for (const item of destinations) names.set(item.title, (names.get(item.title) ?? 0) + 1);
        const status=forward ? destination.data?.status : handoff.panel.data?.status;
        const revision=status?.control.revision;
        const valid = rows.length > 0 && !changed && (favorite || revision!==undefined && !handoff.busy);
        async function submit() {
            if (locked.current || !mode || mode === 'SELECT' || (!pending && (!valid || !to))) return;
            if (!pending && !favorite && draftRevision.current!==undefined && staleDraft(draftRevision.current,status)) {
                draftRevision.current=revision;
                setHint('控制权已变化，请核对目标和内容后重新确认。');
                return;
            }
            const reviewed=pending || favorite ? [] : reviewPending(status);
            if (!reviewed) {setHint('请先接管发送目标并核对助手的发送结果。');return;}
            const id = pending ?? crypto.randomUUID();
            locked.current = true;
            setBusy(true);
            setHint('');
            try {
                const result = pending ? await api<Result>(path + '/' + pending) : await post<Result>(path, {
                    id, revision, reviewed, confirmed: true, kind: mode, target: to?.id, text: reply ? text : null,
                    messages: rows.map(row => ({id: row.id, revision: row.revision})),
                });
                handoff.panel.refresh();
                if (result.partial) {
                    clear();
                    setHint('部分消息已发送，请在目标会话逐条核对。不会自动重发。');
                } else if (result.state === 'ACCEPTED') {
                    clear();
                    setHint(favorite ? '已收藏到微信' : '已发送');
                    refresh();
                } else if (result.state === 'FAILED' || result.state === 'CANCELLED') {
                    setPending(undefined);
                    setHint('操作未完成，请检查微信权限和原消息。');
                } else {
                    setPending(id);
                    setHint(result.state === 'DISPATCHED' ? '已提交，等待微信回执。' : '结果待核对，不会自动重发。');
                }
            } catch (failure) {
                handoff.panel.refresh();
                destination.refresh();
                if (failure instanceof ApiError && failure.status < 500 && !pending) setHint(failure.message);
                else {
                    setPending(id);
                    setHint('结果待核对，不会自动重发。');
                }
            } finally {
                locked.current = false;
                setBusy(false);
            }
        }
        return <div className="channel-action-panel" onKeyDown={event => {
            if (event.key === 'Escape' && !busy && !event.nativeEvent.isComposing) clear();
        }}>
            {mode === 'SELECT' ? <div className="channel-action-line">
                <span>已选 {rows.length} 条</span>
                <button className="channel-action" type="button" disabled={!valid || rows.some(r => !r.actions?.includes('copy'))}
                    onClick={() => void copy(rows)}>复制文本</button>
                {selected.some(r => r.actions?.includes('forward')) &&
                    <button className="channel-action" type="button" disabled={!valid || rows.some(r => !r.actions?.includes('forward'))}
                        onClick={() => setMode('FORWARD')}>转发</button>}
                <button className="channel-action" type="button" onClick={clear}>取消</button>
            </div> : mode && <>
                <div className="channel-action-line">
                    <strong>{reply ? '回复' : favorite ? '收藏到微信' : '转发 ' + rows.length + ' 条消息'}</strong>
                    <span>{account || '当前微信号'} · {thread.title}</span>
                    <button className="channel-action" type="button" disabled={busy} onClick={clear}>{pending ? '关闭' : '取消'}</button>
                </div>
                {!changed && <div className="channel-excerpt">{rows.map(row =>
                    <div key={row.id}>{row.sender && row.sender + ' · '}{row.sticker ? '[表情包]' : emojiText(row.text)}</div>)}</div>}
                {reply && <textarea autoFocus aria-label="回复内容" placeholder="输入回复" value={text} maxLength={16384}
                    disabled={busy || !!pending} onChange={event => {draftRevision.current ??= revision;setText(event.target.value);handoff.edit();}}/>}
                <div className="channel-action-line">
                    {forward && <select autoFocus aria-label="转发到" value={target} disabled={busy || !!pending}
                        onChange={event => setTarget(event.target.value)}>
                        <option value="">选择接收会话</option>
                        {destinations.map(item => <option key={item.id} value={item.id}>
                            {item.kind === 'group' ? '群聊' : '私聊'} · {item.title}
                            {(names.get(item.title) ?? 0) > 1 ? ' · ' + item.id.slice(0, 8) : ''}
                        </option>)}
                    </select>}
                    {!favorite && !pending && <small>确认后接管发送目标，空闲 30 分钟自动交还</small>}
                    {!pending && changed && <span role="alert">原消息已变化，请重新选择。</span>}
                    {(!pending || !favorite) && <button className="channel-confirm" type="button" onClick={() => void submit()}
                        disabled={busy || !pending && (!valid || !to || (reply && !text.trim()))}>
                        {busy ? '处理中…' : pending ? '核对状态' : reply ? '确认发送' : forward ? '确认转发' : '确认收藏'}
                    </button>}
                </div>
            </>}
            {hint && <div className="channel-action-line"><span role="status">{hint}</span>
                {!mode && <button type="button" className="icon-button" aria-label="关闭提示" onClick={clear}><Icon name="close"/></button>}
            </div>}
        </div>;
    }
    return {toolbar, panel, composing:!!mode};
}
