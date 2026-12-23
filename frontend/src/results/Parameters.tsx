import {useId, type KeyboardEvent} from 'react';
import type {ResultControl} from '../api';
import {numberDomain} from './values';

export function readParameter(c: ResultControl, text: string) {
    if (c.kind === 'number' || c.kind === 'range') return numberDomain(c)?.read(text)?.value;
    return c.choices?.includes(text) ? text : undefined;
}

export function Parameter({control, draft, change, locked}: {
    control: ResultControl; draft?: string; change: (text: string) => void; locked: boolean;
}) {
    const id = useId();
    const label = control.label || control.id;
    const domain = (control.kind === 'number' || control.kind === 'range') && numberDomain(control);
    const text = draft ?? (domain ? domain.initial : control.value ?? '');
    const invalid = draft != null && readParameter(control, text) == null;
    const description = invalid ? id + '-reason' : undefined;
    if (!control.enabled) return <div className="result-meta">{label} · {control.reason || '已锁定'}</div>;
    const index = domain ? domain.read(text)?.index : undefined;
    // Keep the native accessibility value in display units. If adjacent steps collapse
    // in a browser range input, the text field and exact step buttons still work.
    const slider = domain && (domain.initial || index != null) &&
        +domain.step > 4 * Number.EPSILON * Math.max(Math.abs(+domain.min), Math.abs(+domain.max));
    function move(e: KeyboardEvent<HTMLInputElement>) {
        if (!domain) return;
        if (!['Home', 'End', 'ArrowUp', 'ArrowDown'].includes(e.key)) return;
        e.preventDefault();
        const current = index ?? domain.read(domain.initial)?.index ?? 0;
        change(domain.at(e.key === 'Home' ? 0 : e.key === 'End' ? domain.count : current + (e.key === 'ArrowUp' ? 1 : -1)));
    }
    return <div className="result-parameter">
        <label htmlFor={id}>{label}{domain && domain.unit ? '（' + domain.unit + '）' : ''}
            {domain && domain.basisPoints && <small>每步 {domain.basisPoints} 基点</small>}
        </label>
        {domain ? <>
            {slider && <input type="range" min={domain.min} max={domain.at(domain.count)} step={domain.step}
                aria-label={label + '滑杆'} disabled={locked} aria-valuetext={index == null ? '待输入' : text + domain.unit}
                value={index == null ? domain.initial : domain.at(index)}
                onChange={event => {
                    const position = (event.target.valueAsNumber - Number(domain.min)) / Number(domain.step);
                    change(domain.at(Math.round(position)));
                }}/>}
            <div className="result-number">
                <button type="button" aria-label={'减小' + label} disabled={locked || index == null || index === 0}
                    onClick={() => change(domain.at((index ?? 0) - 1))}>−</button>
                <input type="text" id={id} inputMode="decimal" role="spinbutton" autoComplete="off" maxLength={72}
                    aria-valuemin={+domain.min} aria-valuemax={+domain.max} aria-valuenow={index == null ? undefined : +text}
                    aria-valuetext={index == null ? invalid ? '输入无效' : '待输入' : text + domain.unit}
                    aria-invalid={invalid} aria-describedby={description} disabled={locked}
                    value={text} onKeyDown={move} onChange={event => change(event.target.value)}/>
                <button type="button" aria-label={'增大' + label} disabled={locked || index == null || index === domain.count}
                    onClick={() => change(domain.at((index ?? 0) + 1))}>+</button>
            </div>
        </> : <select id={id} value={text} onChange={e => change(e.target.value)} disabled={locked}>
            {control.value == null && <option disabled value="">请选择</option>}
            {control.choices?.map(choice => <option key={choice}>{choice}</option>)}
        </select>}
        {invalid && <span id={description} className="result-error">{domain ?
            '范围 ' + domain.min + ' 至 ' + domain.max + domain.unit + '，每次变化 ' + domain.step + domain.unit :
            '请选择有效的时间范围。'}</span>}
    </div>;
}
