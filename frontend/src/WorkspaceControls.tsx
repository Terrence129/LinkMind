import {useId, useLayoutEffect, useRef, useState} from 'react';
import type {KeyboardEvent} from 'react';

// Workspace glyphs adapted from FreeHand's Web app (MIT, see ../LICENSE.FreeHand).
const icons = {
    side: 'M4 5h16v14H4zM9.5 5v14',
    menu: 'M4 7h16M4 12h16M4 17h16',
    more: 'M5 12h.01M12 12h.01M19 12h.01',
    moreVertical: 'M12 5h.01M12 12h.01M12 19h.01',
    plus: 'M12 5v14M5 12h14',
    search: 'M17.5 11a6.5 6.5 0 1 1-13 0 6.5 6.5 0 0 1 13 0zM20 20l-4.4-4.4',
    gear: 'M10.2 5.3l.4-2.4h2.8l.4 2.4 1.7.7 1.9-1.4 2 2L18 8.5l.7 1.7 2.4.4v2.8l-2.4.4-.7 1.7 1.4 1.9-2 2-1.9-1.4-1.7.7-.4 2.4h-2.8l-.4-2.4-1.7-.7-1.9 1.4-2-2L6 15.5l-.7-1.7-2.4-.4v-2.8l2.4-.4.7-1.7-1.4-1.9 2-2L8.5 6zM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0z',
    assistant: 'M4 6h16v10H9l-5 4zM8 11h.01M12 11h.01M16 11h.01',
    activity: 'M4 5h16v14H4zM4 13h4l2 3h4l2-3h4',
    archive: 'M4 4h16v5H4zM6 9v11h12V9M10 13h4',
    trash: 'M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3',
    send: 'M12 19V5M5 12l7-7 7 7',
    stop: 'M8.5 8.5h7v7h-7z',
    down: 'M7 10l5 5 5-5',
    arrowDown: 'M12 5v14m-6-6 6 6 6-6',
    chevron: 'M9 6l6 6-6 6',
    check: 'M5 12.5l4.5 4.5L19 7.5',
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

export function useAnchoredPopup({preferAbove = false, alignment = 'end'}: {
    preferAbove?: boolean; alignment?: 'end' | 'center';
} = {}) {
    const id = useId();
    const anchor = useRef<HTMLButtonElement>(null);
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
