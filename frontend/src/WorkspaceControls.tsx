import {useEffect, useId, useLayoutEffect, useRef, useState} from 'react';
import type {KeyboardEvent} from 'react';

// Workspace glyphs adapted from FreeHand's Web app (MIT, see ../LICENSE.FreeHand).
const icons = {
    // Lucide paths from OpenClaw's icon-data-tools.ts (see LICENSE.OpenClaw and LICENSE.Lucide).
    eye: 'M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0M15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0',
    eyeOff: 'M10.733 5.076a10.744 10.744 0 0 1 11.205 6.575 1 1 0 0 1 0 .696 10.747 10.747 0 0 1-1.444 2.49M14.084 14.158a3 3 0 0 1-4.242-4.242M17.479 17.499a10.75 10.75 0 0 1-15.417-5.151 1 1 0 0 1 0-.696 10.75 10.75 0 0 1 4.446-5.143M2 2l20 20',
    side: 'M4 5h16v14H4zM9.5 5v14',
    menu: 'M4 7h16M4 12h16M4 17h16',
    more: 'M5 12h.01M12 12h.01M19 12h.01',
    moreVertical: 'M12 5h.01M12 12h.01M12 19h.01',
    plus: 'M12 5v14M5 12h14',
    search: 'M17.5 11a6.5 6.5 0 1 1-13 0 6.5 6.5 0 0 1 13 0zM20 20l-4.4-4.4',
    close: 'M6 6l12 12M18 6 6 18',
    external: 'M6 18 18 6M7 6h11v11',
    globe: 'M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0M3 12h18M12 3c-5 5-5 13 0 18 5-5 5-13 0-18Z',
    gear: 'M10.2 5.3l.4-2.4h2.8l.4 2.4 1.7.7 1.9-1.4 2 2L18 8.5l.7 1.7 2.4.4v2.8l-2.4.4-.7 1.7 1.4 1.9-2 2-1.9-1.4-1.7.7-.4 2.4h-2.8l-.4-2.4-1.7-.7-1.9 1.4-2-2L6 15.5l-.7-1.7-2.4-.4v-2.8l2.4-.4.7-1.7-1.4-1.9 2-2L8.5 6zM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0z',
    assistant: 'M4 6h16v10H9l-5 4zM8 11h.01M12 11h.01M16 11h.01',
    channel: 'M8 7h8M6 9v6m12-6v6M8 17h8M4 4h4v5H4zM16 4h4v5h-4zM4 15h4v5H4zM16 15h4v5h-4z',
    group: 'M13 8a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0ZM3 20v-1a6.5 5 0 0 1 13 0v1M16 5a3.5 3.5 0 0 1 0 6.5M18 15a5 5 0 0 1 3 4.5',
    back: 'M20 12H4m6-6-6 6 6 6',
    person: 'M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM4 21v-1a8 6 0 0 1 16 0v1',
    sliders: 'M4 7h3m4 0h9M4 17h9m4 0h3M11 7a2 2 0 1 1-4 0 2 2 0 0 1 4 0ZM17 17a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z',
    activity: 'M4 5h16v14H4zM4 13h4l2 3h4l2-3h4',
    archive: 'M4 4h16v5H4zM6 9v11h12V9M10 13h4',
    trash: 'M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3',
    send: 'M12 19V5M5 12l7-7 7 7',
    stop: 'M8.5 8.5h7v7h-7z',
    down: 'M7 10l5 5 5-5',
    arrowDown: 'M12 5v14m-6-6 6 6 6-6',
    chevron: 'M9 6l6 6-6 6',
    check: 'M5 12.5l4.5 4.5L19 7.5',
    copy: 'M9 9h10v10H9zM5 15V5h10',
    wrap: 'M4 6h16M4 11h12a4 4 0 0 1 0 8h-4m3-3-3 3 3 3M4 16h3',
    reply: 'M10 5 4 11l6 6M4 11h9a7 7 0 0 1 7 7',
    forward: 'm14 5 6 6-6 6m6-6h-9a7 7 0 0 0-7 7',
    favorite: 'M6 4h12v16l-6-4-6 4z',
    select: 'M4 4h16v16H4zM8 12l3 3 5-6',
    pencil: 'M4 20l4.5-1 10-10a2.1 2.1 0 0 0-3-3l-10 10L4 20zM14 7l3 3',
    rewind: 'M4.5 9.5A8 8 0 1 1 6 16.5M4 4.5v5h5',
    quote: 'M5 5h6v6H8c0 2-1 3-3 4m8-10h6v6h-3c0 2-1 3-3 4',
    book: 'M5 19a2 2 0 0 1 2-2h12M7 3h12v18H7a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z',
} as const;

export function Icon({name}: {name: keyof typeof icons}) {
    return <svg className="workspace-icon" aria-hidden="true" viewBox="0 0 24 24">
        <path d={icons[name]} strokeWidth={name === 'more' || name === 'moreVertical' ? 2.6 : undefined}/>
    </svg>;
}

export function CopyButton({label, text}: {label: string; text: () => string}) {
    const [result, setResult] = useState<'copied' | 'failed'>();
    useEffect(() => {
        if (!result) return;
        const timer = window.setTimeout(() => setResult(undefined), result === 'copied' ? 1600 : 4000);
        return () => window.clearTimeout(timer);
    }, [result]);

    async function copy() {
        try {
            await navigator.clipboard.writeText(text());
            setResult('copied');
        } catch {
            setResult('failed');
        }
    }

    const title = result === 'copied' ? '已复制' : label;
    return <>
        <button type="button" className={result === 'copied' ? 'icon-button copied' : 'icon-button'}
            aria-label={title} title={title} onClick={copy}>
            <Icon name={result === 'copied' ? 'check' : 'copy'}/>
        </button>
        <span aria-live="polite" className={result === 'failed' ? 'copy-error' : 'sr-only'}>
            {result === 'failed' ? '复制失败，请手动选中正文复制' : result === 'copied' ? title : ''}
        </span>
    </>;
}

export function useAnchoredPopup<T extends HTMLElement = HTMLButtonElement>({preferAbove = false, alignment = 'end'}: {
    preferAbove?: boolean; alignment?: 'end' | 'center';
} = {}) {
    const id = useId();
    const anchor = useRef<T>(null);
    const popup = useRef<HTMLDivElement>(null);
    const [open, setOpen] = useState(false);

    function place() {
        if (!anchor.current || !popup.current) return;
        const trigger = anchor.current.getBoundingClientRect();
        const box = popup.current;
        const viewport = window.visualViewport;
        const leftEdge = (viewport?.offsetLeft ?? 0) + 8;
        const rightEdge = leftEdge + (viewport?.width ?? innerWidth) - 16;
        const topEdge = (viewport?.offsetTop ?? 0) + 8;
        const bottomEdge = topEdge + (viewport?.height ?? innerHeight) - 16;
        const gap = 6;
        const roomAbove = trigger.top - gap - topEdge;
        const roomBelow = bottomEdge - trigger.bottom - gap;
        box.style.setProperty('--popup-room', `${Math.max(roomAbove, roomBelow)}px`);
        const {offsetWidth: width, offsetHeight: height} = box;
        const above = preferAbove ? roomAbove >= height || roomAbove >= roomBelow
            : roomBelow < height && roomAbove > roomBelow;
        const preferredLeft = alignment === 'center' ? trigger.left + (trigger.width - width) / 2 : trigger.right - width;
        const left = Math.max(leftEdge, Math.min(preferredLeft, rightEdge - width));
        const top = above ? Math.max(topEdge, trigger.top - height - gap) : trigger.bottom + gap;
        box.style.left = `${left}px`;
        box.style.top = `${top}px`;
        box.style.transformOrigin = `${Math.min(width, Math.max(0, trigger.right - left))}px ${above ? 'bottom' : 'top'}`;
    }

    function show(focus?: HTMLElement | null) {
        if (!popup.current || popup.current.matches(':popover-open')) return;
        popup.current.showPopover();
        place();
        setOpen(true);
        focus?.focus({preventScroll: true});
    }

    function close(returnFocus = false) {
        if (popup.current?.matches(':popover-open')) popup.current.hidePopover();
        setOpen(false);
        if (returnFocus) anchor.current?.focus({preventScroll: true});
    }

    useLayoutEffect(() => {
        if (!open || !popup.current) return;
        const observer = new ResizeObserver(place);
        observer.observe(popup.current);
        const viewport = window.visualViewport;
        window.addEventListener('resize', place);
        window.addEventListener('scroll', place, true);
        viewport?.addEventListener('resize', place);
        viewport?.addEventListener('scroll', place);
        return () => {
            observer.disconnect();
            window.removeEventListener('resize', place);
            window.removeEventListener('scroll', place, true);
            viewport?.removeEventListener('resize', place);
            viewport?.removeEventListener('scroll', place);
        };
    }, [open, alignment, preferAbove]);

    return {id, anchor, popup, open, show, close,
        sync: () => setOpen(Boolean(popup.current?.matches(':popover-open')))};
}

export type MenuAction = {label: string; icon: keyof typeof icons; danger?: boolean; run: () => void};

export function ActionMenu({label, actions, className = '', vertical = false}: {
    label: string; actions: MenuAction[]; className?: string; vertical?: boolean;
}) {
    const menu = useAnchoredPopup();
    function items() {
        return Array.from(menu.popup.current?.querySelectorAll<HTMLButtonElement>('[role="menuitem"]') ?? []);
    }
    function move(event: KeyboardEvent<HTMLDivElement>) {
        if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) return;
        event.preventDefault();
        const options = items();
        const index = options.findIndex(item => item === document.activeElement);
        const next = event.key === 'Home' ? 0 : event.key === 'End' ? options.length - 1
            : (index + (event.key === 'ArrowDown' ? 1 : options.length - 1)) % options.length;
        options[next]?.focus();
    }
    return <>
        <button ref={menu.anchor} type="button" className={`icon-button ${className}`} aria-label={label} title={label}
            aria-haspopup="menu" aria-controls={menu.id} aria-expanded={menu.open} onClick={() => {
                if (menu.open) menu.close();
                else menu.show(items()[0]);
            }}><Icon name={vertical ? 'moreVertical' : 'more'}/></button>
        <div id={menu.id} ref={menu.popup} popover="auto" role="menu" aria-label={label}
            className="anchored-popup action-menu" onToggle={menu.sync} onKeyDown={move}>
            {actions.map(action => <button key={action.label} type="button" role="menuitem" tabIndex={-1}
                className={action.danger ? 'danger' : undefined} onClick={() => {menu.close(true); action.run();}}>
                <Icon name={action.icon}/>{action.label}
            </button>)}
        </div>
    </>;
}
