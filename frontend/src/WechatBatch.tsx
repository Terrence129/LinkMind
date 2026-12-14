import {useState} from 'react';
import type {ChannelStatus, ChannelThread, Grants, ResourceAccess} from './Channel';
import {ChannelAvatar, type Face} from './ChannelAvatar';

export type DirectoryThread = Pick<ChannelThread, 'id' | 'title'> & {faces?: Face[]};
type Changes = Partial<Omit<ResourceAccess, 'id'>>;

export function WechatBatch({status, grants, directory, disabled, error, apply}: {
    status: ChannelStatus; grants: Grants; directory?: DirectoryThread[]; disabled: boolean;
    error: string; apply: (body: object) => Promise<boolean>;
}) {
    const [kind, setKind] = useState('group');
    const [query, setQuery] = useState('');
    const [selected, setSelected] = useState(new Map<string, number>());
    const [base, setBase] = useState(grants);
    const [changes, setChanges] = useState<Changes>({});
    const [scope, setScope] = useState('');
    const [text, setText] = useState('');
    const [saved, setSaved] = useState('');
    const profiles = new Map(directory?.map(item => [item.id, item]));
    const overrides = new Map(status.overrides.map(item => [item.id, item]));
    const eligible = status.threads.filter(t => !t.ownerLinked && (!kind || t.kind === kind));
    const chosen = eligible.filter(t => selected.has(t.id));
    const visible = eligible.filter(t => (profiles.get(t.id)?.title || t.title)
        .toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()));
    const all = visible.length > 0 && visible.every(t => selected.has(t.id));
    const stale = chosen.length !== selected.size || (selected.size > 0 &&
        (base.connection !== grants.connection || base.version !== grants.version ||
            (!!scope && chosen.some(t => selected.get(t.id) !== t.guidanceRevision))));
    const changed = Object.values(changes).some(value => value !== undefined) || !!scope;
    const blocked = (changes.ownerRequests && !status.ownerSubject) || (changes.naturalReplies && !grants.receiveReplies);
    const ready = !disabled && !stale && !blocked && chosen.length > 0 && changed && (scope !== 'replace' || !!text.trim());

    function reset() {
        setSelected(new Map());
        setChanges({});
        setScope('');
        setText('');
        setQuery('');
    }

    function choose(ids: string[], add: boolean) {
        if (!selected.size) setBase(grants);
        const next = new Map(selected);
        const revisions = new Map(eligible.map(t => [t.id, t.guidanceRevision]));
        for (const id of ids) {
            if (!add) next.delete(id);
            else if (!next.has(id)) next.set(id, revisions.get(id)!);
        }
        setSelected(next);
    }

    function setting(key: keyof Changes, label: string, hint: string, allow = true) {
        const enabled = chosen.filter(t => overrides.get(t.id)?.[key]).length;
        return <label className="settings-row">
            <span className="settings-label"><strong>{label}
                {!!chosen.length && <span className="channel-enabled">已开 {enabled}/{chosen.length}</span>}
            </strong><small>{hint}</small></span>
            <select aria-label={label} value={changes[key]?.toString() ?? ''} onChange={e =>
                setChanges({...changes, [key]: e.target.value === '' ? undefined : e.target.value === 'true'})}>
                <option value="">不修改</option>
                <option value="true" disabled={!allow}>开启</option>
                <option value="false">关闭</option>
            </select>
        </label>;
    }

    async function save() {
        if (!ready) return;
        const ok = await apply({connection: base.connection, version: base.version, threads: [...selected.keys()],
            revisions: scope ? Object.fromEntries(selected) : undefined,
            ...changes, guidance: scope === 'clear' ? '' : scope === 'replace' ? text.trim() : undefined});
        if (ok) {
            setSaved('已更新 ' + chosen.length + ' 个会话。');
            reset();
        }
    }

    return <details className="settings-disclosure channel-batch">
        <summary>批量配置会话</summary>
        <fieldset disabled={disabled} onChange={() => setSaved('')}>
            <div className="channel-targets">
                <div className="channel-find">
                    <select aria-label="批量操作范围" value={kind} onChange={e => {setKind(e.target.value); reset();}}>
                        <option value="group">群聊</option><option value="direct">私聊</option><option value="">全部</option>
                    </select>
                    <input type="text" aria-label="搜索会话" placeholder="搜索会话" value={query} onChange={e => setQuery(e.target.value)}/>
                </div>
                <div className="channel-count">
                    <label><input type="checkbox" checked={all} disabled={!visible.length}
                        onChange={e => choose(visible.map(t => t.id), e.target.checked)}/>{query ? '全选搜索结果' : '全选'}</label>
                    <span>已选 {selected.size} 个</span>
                    {selected.size > 0 && <button className="settings-button" type="button"
                        onClick={() => setSelected(new Map())}>清除选择</button>}
                </div>
                <div className="channel-choices" role="group" aria-label="选择要批量配置的会话">
                    {visible.map(t => {
                        const profile = profiles.get(t.id);
                        const title = profile?.title || t.title;
                        return <label key={t.id}>
                            <input type="checkbox" aria-label={title} checked={selected.has(t.id)}
                                onChange={e => choose([t.id], e.target.checked)}/>
                            <ChannelAvatar faces={profile?.faces ?? [{name: title}]} group={t.kind === 'group'}/>
                            <span dir="auto">{title}</span><small>{t.kind === 'group' ? '群聊' : '私聊'}</small>
                        </label>;
                    })}
                    {!visible.length && <p className="settings-note">{query ? '没有匹配的会话' : '暂无可选会话'}</p>}
                </div>
                {kind !== 'group' && <p className="settings-note">已配对的本人私聊不参与批量操作。群聊专属设置请切换到「群聊」。</p>}
            </div>
            {setting('history', '授权读取历史', '允许私人助手及各会话回看记录。关闭不影响账号级授权。')}
            {kind === 'direct' && <>
                {setting('explore', '允许查看个人资料', '允许查询昵称和签名。后台查看资料和朋友圈还需要开启私聊学习和自动探索，平台可能保留访问记录。')}
                {setting('observeMemory', '从私聊中学习', '记住开启后对方发来的消息和已被平台接受的助手回复。关闭后停用这些来源。')}
            </>}
            {kind === 'group' && <>
                {setting('naturalReplies', '允许自然接话', grants.receiveReplies
                    ? '助手发言后，模型会读取后续普通文字消息，判断是否在追问。' : '需先开启「接待新消息」。', grants.receiveReplies)}
                {setting('ownerRequests', '本人 @ 助手时直接在群内回复', status.ownerSubject
                    ? '同时开启自然接话后，交谈中本人无需重复 @ 也能使用个人工具。邮件等私人内容可能发到群里，所有群成员可见。' : '需先在好友私聊中完成本人配对。', !!status.ownerSubject)}
                {setting('observeAll', '让关注事项接收普通群消息', '只允许已关注这些群的事项观察，回复仍需另行授权。')}
                {setting('observeMemory', '从群内日常交流中学习', grants.recordMemory
                    ? '可记住开启后收到的普通群消息。不自动发言，关闭后停用这部分记忆。'
                    : '请先开启账号的「允许从群聊提炼记忆」。',grants.recordMemory)}
            </>}
            <label className="settings-row">
                <span className="settings-label"><strong>回复范围与可公开的信息</strong>
                    {scope && <small>将{scope === 'clear' ? '清空' : '替换'}所选会话原有的回复范围。</small>}
                </span>
                <select aria-label="批量修改回复范围" value={scope} onChange={e => setScope(e.target.value)}>
                    <option value="">不修改</option><option value="replace">统一替换</option><option value="clear">清空</option>
                </select>
            </label>
            {scope === 'replace' && <label className="settings-row">
                <textarea aria-label="新的回复范围" value={text} rows={3} maxLength={4000} onChange={e => setText(e.target.value)}/>
            </label>}
            <div className="settings-actions">
                {stale ? <span className="settings-error" role="alert">会话或设置已变化，请清除选择后重选。</span>
                    : error ? <span className="settings-error" role="alert">{error}</span>
                    : <span className="settings-note" role="status">{saved || (selected.size
                        ? '已选 ' + chosen.map(t => profiles.get(t.id)?.title || t.title).join('、') : '仅应用已修改的设置。')}</span>}
                <button className="settings-button ink" type="button" disabled={!ready}
                    onClick={() => void save()}>应用到 {selected.size} 个会话</button>
            </div>
        </fieldset>
    </details>;
}
