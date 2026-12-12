import {useEffect, useRef, useState} from 'react';
import type {KeyboardEvent} from 'react';
import type {AvailableModel, Choice} from './api';
import {effortLabel} from './Reasoning';
import {Icon, useAnchoredPopup} from './WorkspaceControls';

export function ModelControl({models, choice, disabled, effort, select, changeEffort, focusComposer}: {
    models: AvailableModel[];
    choice?: AvailableModel;
    disabled: boolean;
    effort: string;
    select: (choice: Choice) => void;
    changeEffort: (effort: string) => void;
    focusComposer: () => void;
}) {
    const menu = useAnchoredPopup({preferAbove: true});
    const search = useRef<HTMLInputElement>(null);
    const [query, setQuery] = useState('');
    const [highlight, setHighlight] = useState(0);
    const matching = models.filter(model => `${model.model} ${model.provider}`.toLowerCase().includes(query.trim().toLowerCase()));
    const active = Math.min(highlight, matching.length - 1);
    const chosen = (model: Choice) => model.model === choice?.model && model.provider === choice.provider;
    const idFor = (index: number) => `${menu.id}-model-${index}`;

    useEffect(() => {
        if (menu.open && disabled) menu.close();
    }, [menu.open, disabled]);

    function pick(model: Choice) {
        select(model);
        menu.close();
        focusComposer();
    }

    function move(event: KeyboardEvent<HTMLInputElement>) {
        if (event.nativeEvent.isComposing || event.keyCode === 229) return;
        if (event.key === 'Enter') {
            event.preventDefault();
            if (matching[active]) pick(matching[active]);
        } else if (matching.length && ['ArrowDown', 'ArrowUp'].includes(event.key)) {
            event.preventDefault();
            const next = (active + (event.key === 'ArrowDown' ? 1 : matching.length - 1)) % matching.length;
            setHighlight(next);
            document.getElementById(idFor(next))?.scrollIntoView({block: 'nearest'});
        }
    }

    return <>
        <button type="button" className="composer-model" ref={menu.anchor} aria-label="模型与思考强度"
            aria-controls={menu.id} aria-expanded={menu.open} aria-haspopup="dialog" disabled={disabled || !models.length}
            aria-describedby={choice?.cloud ? 'model-disclosure' : undefined}
            title={choice ? `${choice.provider} · ${choice.model}` : '未配置模型'} onClick={() => {
                if (menu.open) menu.close();
                else {
                    setQuery('');
                    setHighlight(Math.max(0, models.findIndex(chosen)));
                    menu.show(search.current);
                    requestAnimationFrame(() => menu.popup.current?.querySelector('[aria-selected="true"]')?.scrollIntoView({block: 'nearest'}));
                }
            }}>
            <span className="model-name">{choice?.model ?? '未配置模型'}</span>
            {effort && <span className="model-effort">{effortLabel(effort)}</span>}
            <Icon name="down"/>
        </button>
        <div className="anchored-popup model-popup" id={menu.id} role="dialog" aria-label="选择模型与思考强度"
            ref={menu.popup} popover="auto" onToggle={menu.sync}>
            <input ref={search} type="search" placeholder="搜索模型" role="combobox" aria-label="搜索模型"
                aria-autocomplete="list" aria-controls={`${menu.id}-list`} aria-expanded={menu.open}
                aria-activedescendant={active >= 0 ? idFor(active) : undefined} autoComplete="off" value={query}
                onChange={event => {setQuery(event.target.value); setHighlight(0);}} onKeyDown={move}/>
            <div id={`${menu.id}-list`} className="model-options" role="listbox" aria-label="可用模型">
                {matching.length ? <h3>全部模型</h3> : <p role="status">没有匹配的模型</p>}
                {matching.map((model, index) => <button type="button" key={`${model.provider}:${model.model}`}
                    id={idFor(index)} role="option" aria-label={`${model.provider} · ${model.model}`} tabIndex={-1}
                    aria-selected={chosen(model)} data-highlighted={active === index} title={model.model}
                    onPointerMove={() => setHighlight(index)} onClick={() => pick(model)}>
                    <span>{model.model}</span>{chosen(model) && <Icon name="check"/>}<small>{model.provider}</small>
                </button>)}
            </div>
            {!!choice?.reasoningEfforts?.length && <div className="model-efforts">
                <span>思考强度</span>
                <div role="group" aria-label="思考强度">
                    {['', ...choice.reasoningEfforts].map(value => <button key={value} type="button"
                        aria-pressed={value === effort} data-effort={value} onClick={() => {
                            changeEffort(value);
                            menu.close();
                            focusComposer();
                        }}>{effortLabel(value)}</button>)}
                </div>
            </div>}
        </div>
    </>;
}
