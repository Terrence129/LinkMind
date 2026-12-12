import {useLayoutEffect, useRef, useState} from 'react';
import type {PointerEvent} from 'react';
import type {AvailableModel, Choice} from './api';
import {DraftAudienceForm, RuntimeSettings} from './RuntimeSettings';
import {WechatSettings} from './Wechat';
import {Connectors} from './Connectors';
import {MemorySettings} from './MemorySettings';
import './settings.css';

export type Theme = 'system' | 'light' | 'dark';
export type SettingsSection = 'general' | 'appearance' | 'models' | 'context' | 'connections' | 'memory' | 'audiences';

type SettingsPage = {id: SettingsSection; title: string; description: string; group?: string};
const pages: SettingsPage[] = [
    {id: 'general', title: '通用', description: '设置每轮对话可以使用的时间、步骤和费用。'},
    {id: 'appearance', title: '外观', description: '选择 LinkMind 在此浏览器使用的主题。'},
    {id: 'models', title: '模型', description: '查看可用模型，并选择当前对话下一轮使用的模型。'},
    {id: 'context', title: '上下文', description: '设置当前模型的输出上限，以及长对话如何压缩较早的历史。'},
    {id: 'connections', title: '应用连接', group: '连接', description: '连接应用，管理账号、工具权限和持续关注的范围。'},
    {id: 'memory', title: '记忆', group: '数据', description: '查看私人助手对你的基本认识和当前有效的长期记忆。'},
    {id: 'audiences', title: '草稿受众', description: '登记名称后，可在私聊中指定允许写进草稿的内容。'},
];

const themeChoices: [Theme, string][] = [['system', '系统'], ['light', '浅色'], ['dark', '深色']];

function ThemeIcon({theme}: {theme: Theme}) {
    return <svg viewBox="0 0 24 24" aria-hidden="true">
        {theme === 'system' && <>
            <rect x="3" y="4" width="18" height="13" rx="2"/>
            <path d="M8 21h8m-4-4v4"/>
        </>}
        {theme === 'light' && <>
            <circle cx="12" cy="12" r="4"/>
            <path d="M12 2v2m0 16v2M2 12h2m16 0h2M5 5l1.5 1.5m11 11L19 19M5 19l1.5-1.5m11-11L19 5"/>
        </>}
        {theme === 'dark' && <path d="M20.6 15.3A8.8 8.8 0 0 1 8.7 3.4a9 9 0 1 0 11.9 11.9Z"/>}
    </svg>;
}

function Appearance({theme, onThemeChange}: {theme: Theme; onThemeChange: (theme: Theme) => void}) {
    return <section aria-labelledby="appearance-heading">
        <h3 id="appearance-heading">主题</h3>
        <div className="settings-card">
            <div className="settings-row">
                <div className="settings-label"><strong>配色</strong><small>“系统”跟随设备的浅色或深色设置</small></div>
                <div className="settings-segments" role="group" aria-label="主题">
                    {themeChoices.map(([value, label]) => <button className="settings-segment" key={value} type="button"
                        aria-label={label} title={label} aria-pressed={value === theme} onClick={() => onThemeChange(value)}>
                        <ThemeIcon theme={value}/>
                    </button>)}
                </div>
            </div>
        </div>
    </section>;
}

function Models({models, choice, onSelectModel}: {
    models: AvailableModel[]; choice?: Choice; onSelectModel?: (choice: Choice) => void;
}) {
    const defaults = models[0];
    const providers = new Map<string, AvailableModel[]>();
    for (const model of models) {
        const choices = providers.get(model.provider);
        if (choices) choices.push(model);
        else providers.set(model.provider, [model]);
    }
    const current = models.find(model => model.provider === choice?.provider && model.model === choice.model);
    if (!defaults) return <div className="settings-card"><p className="settings-empty">请在后端配置至少一个文本模型。</p></div>;

    return <>
        <div className="settings-model-hero">
            <span className="settings-provider large" aria-hidden="true">{defaults.provider.slice(0, 1)}</span>
            <div>
                <span>新对话默认模型</span>
                <strong>{defaults.model}</strong>
                <small>{defaults.provider}</small>
            </div>
        </div>
        <h3>可用模型</h3>
        {Array.from(providers, ([provider, options]) => {
            const selected = current?.provider === provider ? current : undefined;
            return <details className="settings-disclosure settings-model-connection" key={provider}>
                <summary>
                    <span className="settings-provider" aria-hidden="true">{provider.slice(0, 1)}</span>
                    <span className="settings-label"><strong>{provider}</strong>
                        <small>{selected ? `当前对话 · ${selected.model}` : `${options.length} 个模型`}</small>
                    </span>
                </summary>
                {onSelectModel ? <label className="settings-row settings-model-option">
                    <span className="settings-label"><strong>当前对话模型</strong>
                        {selected?.cloud && <small>将允许使用的对话内容发送给所选云模型。</small>}
                    </span>
                    <select aria-label={`${provider} 当前对话模型`} value={selected?.model ?? ''}
                        onChange={event => onSelectModel({provider, model: event.target.value})}>
                        <option value="" disabled>选择模型</option>
                        {options.map(model => <option key={model.model} value={model.model}>{model.model}</option>)}
                    </select>
                </label> : <ul className="settings-model-list">
                    {options.map(model => <li key={model.model}>{model.model}{model.cloud && ' · 云模型'}</li>)}
                </ul>}
            </details>;
        })}
    </>;
}

export function SettingsDialog({section, models, choice, onSelectModel, theme, onThemeChange, onClose}: {
    section: SettingsSection | null;
    models: AvailableModel[];
    choice?: Choice;
    onSelectModel?: (choice: Choice) => void;
    theme: Theme;
    onThemeChange: (theme: Theme) => void;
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
        onClose={event => { if (!event.currentTarget.open) onClose(); }}
        onCancel={event => {
            event.preventDefault();
            const field = document.activeElement;
            if (field instanceof HTMLInputElement && event.currentTarget.contains(field) && field.value
                && (field.type === 'text' || field.type === 'number')) {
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
                {pages.map(item => <div key={item.id} className="settings-nav-item">
                    {item.group && <div className="settings-group">{item.group}</div>}
                    <button className="settings-tab" type="button" aria-current={current === item.id ? 'page' : undefined}
                        onClick={() => select(item.id)}>{item.title}</button>
                </div>)}
            </nav>
            <div className="settings-page" ref={page} role="region" aria-labelledby="settings-page-heading">
                <header className="settings-page-header">
                    <h2 id="settings-page-heading">{active.title}</h2>
                    <p>{active.description}</p>
                </header>
                <div className="settings-content">
                    <RuntimeSettings active={section !== null} section={current} choice={choice ?? models[0]}/>
                    {current === 'appearance' && <Appearance theme={theme} onThemeChange={onThemeChange}/>}
                    {current === 'models' && <Models models={models} choice={choice} onSelectModel={onSelectModel}/>}
                    {current === 'connections' && section !== null && <Connectors>
                        <WechatSettings active choice={choice ?? models[0]}/>
                    </Connectors>}
                    {section !== null && current === 'memory' && <MemorySettings/>}
                    {current === 'audiences' && <DraftAudienceForm/>}
                </div>
            </div>
        </div>
        <button className="settings-close" type="button" aria-label="关闭" title="关闭（Esc）" onClick={() => dialog.current?.close()}>
            <svg viewBox="0 0 24 24" aria-hidden="true"><path d="M6 6l12 12M18 6 6 18"/></svg>
        </button>
    </dialog>;
}
