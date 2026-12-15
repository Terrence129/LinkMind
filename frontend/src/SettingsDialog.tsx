import {alternateShortcut, modifiedEnter, type ComposerPreferences} from './followUp';
import {Fragment, lazy, Suspense, useLayoutEffect, useRef, useState} from 'react';
import type {PointerEvent} from 'react';
import {post, errorMessage, type AvailableModel, type Choice} from './api';
import {DraftAudienceForm, RuntimeSettings} from './RuntimeSettings';
import {effortLabel} from './Reasoning';
import {Connectors} from './Connectors';
import {MemorySettings} from './MemorySettings';
import {AssistantSettings, type AssistantState} from './AssistantSettings';
import {AccountSettings, type Session} from './Account';
import {Icon} from './WorkspaceControls';
import './settings.css';

const VoiceSettings = lazy(() => import('./VoiceSettings'));
const UsageSettings = lazy(() => import('./UsageSettings'));

export type Appearance = {
    theme: 'system' | 'light' | 'dark';
    font: 'system' | 'serif' | 'mono';
    density: 'comfortable' | 'compact';
    size: number;
};
type AppearanceProps = {appearance: Appearance; onAppearanceChange: (value: Appearance) => void};
export const fontSizes = [12, 13, 14, 15, 16, 17, 18, 20, 22];
const defaultAppearance: Appearance = {theme: 'system', font: 'system', density: 'comfortable', size: 14};
export type SettingsSection = 'account' | 'general' | 'voice' | 'appearance' | 'models' | 'context' | 'connections' | 'memory' | 'audiences' | 'assistant' | 'usage';

type SettingsPage = {id: SettingsSection; title: string; description: string; group?: string};
const pages: SettingsPage[] = [
    {id: 'general', title: '通用', description: '设置消息发送方式和每轮对话的执行限制。'},
    {id: 'appearance', title: '外观', description: '调整主题、文字和间距。更改会立即生效并保存在此浏览器。'},
    {id: 'account', title: '账号与安全', description: '管理登录密码和恢复方式。'},
    {id: 'assistant', title: '私人助手', description: '自定义你在网页上使用的私人助手。这些设置不影响普通聊天或渠道身份。'},
    {id: 'voice', title: '声音', description: '调整口述、朗读和语音消息使用的声音。'},
    {id: 'models', title: '模型', description: '新对话和跟随默认的渠道使用全局设置。已有对话沿用上次选择。'},
    {id: 'context', title: '上下文', description: '设置当前模型的输出上限，以及长对话如何压缩较早的历史。'},
    {id: 'connections', title: '应用连接', group: '工具', description: '连接应用，管理账号、工具权限和持续关注的范围。'},
    {id: 'usage', title: '用量与费用', group: '数据', description: '按本地日期核对模型调用、已知估算和缺少计价依据的记录。'},
    {id: 'memory', title: '记忆', description: '查看助手记住的事。需要纠正或忘记时，直接在私聊中告诉助手。'},
    {id: 'audiences', title: '草稿受众', description: '登记名称后，可在私聊中指定允许写进草稿的内容。'},
];

// FreeHand Web, app.js glyphs and workbench.js preferences (MIT, see ../LICENSE.FreeHand).
const themeChoices: [Appearance['theme'], string, string][] = [
    ['system', '系统', 'M4 5h16v11H4zM9 20h6M12 16v4'],
    ['light', '浅色', 'M12 16a4 4 0 1 0 0-8 4 4 0 0 0 0 8zM12 2.5v2M12 19.5v2M4.6 4.6L6 6M18 18l1.4 1.4M2.5 12h2M19.5 12h2M4.6 19.4L6 18M18 6l1.4-1.4'],
    ['dark', '深色', 'M20 14.5A8 8 0 0 1 9.5 4a8 8 0 1 0 10.5 10.5z'],
];

function AppearanceSettings({appearance, onAppearanceChange}: AppearanceProps) {
    return <section className="appearance-settings">
        <h3>外观</h3>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label"><strong>主题</strong><small>“系统”跟随设备的浅色或深色设置</small></div>
                <div className="settings-segments" role="group" aria-label="主题">
                    {themeChoices.map(([theme, label, path]) => <button className="settings-segment" key={theme} type="button"
                        aria-label={label} title={label} aria-pressed={appearance.theme === theme}
                        onClick={() => onAppearanceChange({...appearance, theme})}>
                        <svg viewBox="0 0 24 24" aria-hidden="true"><path d={path}/></svg>
                    </button>)}
                </div>
            </div>
            <div className="settings-row">
                <div className="settings-label"><strong>密度</strong><small>会话列表与消息之间的间距</small></div>
                <div className="settings-segments" role="group" aria-label="密度">
                    {(['comfortable', 'compact'] as const).map(density => <button className="settings-segment" key={density}
                        type="button" aria-pressed={appearance.density === density} onClick={() => onAppearanceChange({...appearance, density})}>
                        {density === 'compact' ? '紧凑' : '舒适'}
                    </button>)}
                </div>
            </div>
        </div>
        <h3>文字</h3>
        <div className="settings-card">
            <label className="settings-row">
                <span className="settings-label"><strong>字体</strong><small>用于对话与输入框</small></span>
                <select aria-label="字体" value={appearance.font}
                    onChange={event => onAppearanceChange({...appearance, font: event.target.value as Appearance['font']})}>
                    <option value="system">系统</option><option value="serif">衬线</option><option value="mono">等宽</option>
                </select>
            </label>
            <label className="settings-row">
                <span className="settings-label"><strong>字号</strong></span>
                <select aria-label="字号" value={appearance.size}
                    onChange={event => onAppearanceChange({...appearance, size: Number(event.target.value)})}>
                    {fontSizes.map(size => <option key={size} value={size}>{size} px</option>)}
                </select>
            </label>
        </div>
        <div className="settings-actions">
            <button className="settings-button" type="button" onClick={() => onAppearanceChange(defaultAppearance)}>恢复默认外观</button>
        </div>
    </section>;
}

function ProviderMark({name}: {name: string}) {
    return <span className="svc-mark" aria-hidden="true">
        <span className="initial">{Array.from(name.trim())[0]?.toUpperCase() || '?'}</span>
    </span>;
}

function Models({models, onModelsChange, choice, onSelectModel}: {
    models: AvailableModel[]; onModelsChange: (models: AvailableModel[]) => void; choice?: Choice; onSelectModel?: (choice: Choice) => void;
}) {
    const defaults = models[0];
    const [saving, setSaving] = useState(false);
    const [error, setError] = useState('');
    async function save(model: AvailableModel | null, effort?: string) {
        setSaving(true);
        setError('');
        try {
            const choice = model && {provider: model.provider, model: model.model};
            onModelsChange(await post<AvailableModel[]>('/models/default', {choice, effort: effort || null}));
        } catch (failure) {
            setError(errorMessage(failure));
        } finally {
            setSaving(false);
        }
    }
    const providers = new Map<string, AvailableModel[]>();
    for (const model of models) {
        const choices = providers.get(model.provider);
        if (choices) choices.push(model);
        else providers.set(model.provider, [model]);
    }
    const current = models.find(model => model.provider === choice?.provider && model.model === choice.model);
    if (!defaults) return <div className="settings-card"><p className="settings-empty">请在后端配置至少一个文本模型。</p></div>;

    return <div className="cx">
        <div className="settings-card">
            <label className="settings-row">
                <span className="settings-label"><strong>全局默认模型</strong>
                    {defaults.cloud && <small>允许使用的对话内容将发送给所选云模型。</small>}
                    {!defaults.toolCalling && <small>渠道会使用首个支持工具调用的模型。</small>}
                </span>
                <select aria-label="全局默认模型" disabled={saving} value="0"
                    onChange={event => void save(models[Number(event.target.value)])}>
                    {models.map((model, index) => <option key={index} value={index}>{model.provider} · {model.model}</option>)}
                </select>
            </label>
            <label className="settings-row">
                <span className="settings-label"><strong>默认思考强度</strong></span>
                <select aria-label="默认思考强度" disabled={saving || !defaults.reasoningEfforts?.length}
                    value={defaults.preferredEffort ?? ''} onChange={event => void save(defaults, event.target.value)}>
                    <option value="">模型默认{defaults.defaultEffort && ' · ' + effortLabel(defaults.defaultEffort)}</option>
                    {defaults.reasoningEfforts?.map(value => <option key={value} value={value}>{effortLabel(value)}</option>)}
                </select>
            </label>
        </div>
        <div className="settings-actions">
            {saving && <span className="settings-note" role="status">正在保存…</span>}
            {error && <span className="settings-error" role="alert">{error}</span>}
            <button type="button" className="settings-button" disabled={saving} onClick={() => void save(null)}>恢复系统默认</button>
        </div>
        <h3>可用模型</h3>
        <div className="settings-card cx-connections">{Array.from(providers, ([provider, options]) => {
            const selected = current?.provider === provider ? current : undefined;
            return <details className="settings-model-connection" name="model-provider" key={provider}>
                <summary className="settings-row svc model-conn">
                    <ProviderMark name={provider}/>
                    <span className="what"><b>{provider}</b>
                        <span className="svc-line"><span className="svc-detail" title={selected?.model}>
                            {selected ? `当前对话 · ${selected.model}` : `${options.length} 个模型`}
                        </span></span>
                    </span>
                    {provider === defaults.provider && <span className="svc-default" title={'新对话使用 ' + defaults.model}>
                        <Icon name="check"/>默认
                    </span>}
                    <Icon name="down"/>
                </summary>
                {onSelectModel ? <label className="settings-row conn-sub">
                    <span className="settings-label"><strong>当前对话模型</strong>
                        {selected?.cloud && <small>将允许使用的对话内容发送给所选云模型。</small>}
                    </span>
                    <select aria-label={`${provider} 当前对话模型`} value={selected?.model ?? ''}
                        onChange={event => onSelectModel({provider, model: event.target.value})}>
                        <option value="" disabled>选择模型</option>
                        {options.map(model => <option key={model.model} value={model.model}>{model.model}</option>)}
                    </select>
                </label> : <ul className="conn-sub settings-model-list">
                    {options.map(model => <li key={model.model}>{model.model}{model.cloud && ' · 云模型'}</li>)}
                </ul>}
            </details>;
        })}</div>
    </div>;
}

export function SettingsDialog({composerPreferences, onComposerChange, session, assistant, section, models, onModelsChange, choice, onSelectModel, appearance, onAppearanceChange, onClose}: AppearanceProps & {
    composerPreferences: ComposerPreferences;
    onComposerChange: (value: ComposerPreferences) => void;
    session: Session;
    assistant: AssistantState;
    section: SettingsSection | null;
    models: AvailableModel[]; onModelsChange: (models: AvailableModel[]) => void;
    choice?: Choice;
    onSelectModel?: (choice: Choice) => void;
    onClose: () => void;
}) {
    const dialog = useRef<HTMLDialogElement>(null);
    const page = useRef<HTMLDivElement>(null);
    const pointerDown = useRef<{id: number; x: number; y: number} | null>(null);
    const [current, setCurrent] = useState<SettingsSection>('general');
    const active = pages.find(item => item.id === current)!;

    function select(next: SettingsSection) {
        if (page.current) page.current.scrollTop = 0;
        setCurrent(next);
    }

    useLayoutEffect(() => {
        const box = dialog.current;
        if (!box) return;
        if (section === null) {
            if (box.open) box.close();
            return;
        }
        select(section);
        if (!box.open) {
            box.showModal();
            box.focus({preventScroll: true});
        }
    }, [section]);

    function outside(event: PointerEvent<HTMLDialogElement>) {
        if (event.target !== event.currentTarget) return false;
        const bounds = event.currentTarget.getBoundingClientRect();
        return event.clientX < bounds.left || event.clientX > bounds.right ||
            event.clientY < bounds.top || event.clientY > bounds.bottom;
    }

    return <dialog ref={dialog} tabIndex={-1} className="settings-dialog" aria-label="设置"
        onClose={event => {
            if (event.currentTarget.open) return;
            onClose();
            setTimeout(() => {
                if (dialog.current && !dialog.current.open && document.activeElement === document.body) {
                    document.getElementById('message')?.focus({preventScroll: true});
                }
            });
        }}
        onCancel={event => {
            event.preventDefault();
            const field = document.activeElement;
            if (field instanceof HTMLInputElement && event.currentTarget.contains(field) && field.value
                && ['text', 'password', 'search', 'email', 'url', 'tel', 'number'].includes(field.type)) {
                field.blur();
            } else {
                event.currentTarget.close();
            }
        }}
        onPointerDown={event => {
            pointerDown.current = event.button === 0 && outside(event)
                ? {id: event.pointerId, x: event.clientX, y: event.clientY} : null;
        }}
        onPointerCancel={() => { pointerDown.current = null; }}
        onPointerUp={event => {
            const start = pointerDown.current;
            pointerDown.current = null;
            if (start?.id === event.pointerId && outside(event) && Math.hypot(start.x - event.clientX, start.y - event.clientY) < 6) {
                event.preventDefault();
                event.stopPropagation();
                event.currentTarget.close();
            }
        }}>
        <select className="settings-select" aria-label="设置栏目" value={current}
            onChange={event => select(event.target.value as SettingsSection)}>
            {pages.map(item => <option key={item.id} value={item.id}>{item.title}</option>)}
        </select>
        <div className="settings-layout">
            <nav className="settings-nav" aria-label="设置栏目">
                <div className="settings-caption">设置</div>
                {pages.map(item => <Fragment key={item.id}>
                    {item.group && <h3 className="settings-group">{item.group}</h3>}
                    <button className="settings-tab" type="button" aria-current={current === item.id ? 'page' : undefined}
                        onClick={() => select(item.id)}>{item.title}</button>
                </Fragment>)}
            </nav>
            <div className="settings-page" ref={page} role="region" aria-labelledby="settings-page-heading">
                <header className="settings-page-header">
                    <h2 id="settings-page-heading">{active.title}</h2>
                    <p>{active.description}</p>
                </header>
                <div className="settings-content">
                    {current === 'general' && <div className="settings-card">
                        <label className="settings-row">
                            <span className="settings-label"><strong>生成时追加消息</strong>
                                <small>当轮改向会沿用当前模型和思考强度。排队消息会等本轮结束后发送。按 {alternateShortcut(composerPreferences.enter)} 可临时切换一次。</small>
                            </span>
                            <select aria-label="生成时追加消息" value={composerPreferences.followUp}
                                onChange={event => onComposerChange({...composerPreferences, followUp: event.target.value as ComposerPreferences['followUp']})}>
                                <option value="STEER">当轮改向</option>
                                <option value="QUEUE">排队发送</option>
                            </select>
                        </label>
                        <label className="settings-row">
                            <span className="settings-label"><strong>发送快捷键</strong><small>仅保存在此浏览器，Shift+Enter 始终换行。</small></span>
                            <select aria-label="发送快捷键" value={composerPreferences.enter}
                                onChange={event => onComposerChange({...composerPreferences, enter: event.target.value as ComposerPreferences['enter']})}>
                                <option value="enter">Enter</option>
                                <option value="multiline">多行时用 {modifiedEnter}</option>
                                <option value="always">始终用 {modifiedEnter}</option>
                            </select>
                        </label>
                    </div>}
                    <RuntimeSettings active={section !== null} section={current} choice={choice ?? models[0]}/>
                    {section !== null && <Suspense fallback={<p role="status">正在打开设置…</p>}>
                        {current === 'account' && <AccountSettings session={session}/>}
                        {current === 'assistant' && <AssistantSettings assistant={assistant}/>}
                        {current === 'usage' && <UsageSettings/>}
                        {current === 'voice' && <VoiceSettings/>}
                        {current === 'connections' && <Connectors/>}
                        {current === 'memory' && <MemorySettings/>}
                    </Suspense>}
                    {current === 'appearance' && <AppearanceSettings appearance={appearance} onAppearanceChange={onAppearanceChange}/>}
                    {current === 'models' && <Models models={models} onModelsChange={onModelsChange} choice={choice} onSelectModel={onSelectModel}/>}
                    {current === 'audiences' && <DraftAudienceForm/>}
                </div>
            </div>
        </div>
        <button className="settings-close" type="button" aria-label="关闭" title="关闭（Esc）" onClick={() => dialog.current?.close()}>
            <Icon name="close"/>
        </button>
    </dialog>;
}
