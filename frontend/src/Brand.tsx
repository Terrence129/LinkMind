import {useLayoutEffect, useRef, useState} from 'react';
import mark from './mark.svg?no-inline';
import './brand.css';

export function Brand({writing = false}: {writing?: boolean}) {
    return <svg className="brand" role="img" aria-label="LinkMind" viewBox="0 0 950 230">
        <g className={writing ? 'writing' : undefined}>
            <use href={mark + '#mark'} y="5" width="220" height="220"/>
            <text x="248" y="174" textLength="690" lengthAdjust="spacingAndGlyphs">LinkMind</text>
        </g>
    </svg>;
}

// FreeHand Web splash.js / welcome-motion.js (MIT), adapted to the LinkMind mark.
function firstVisit() {
    if (matchMedia('(prefers-reduced-motion: reduce)').matches) return false;
    try {
        if (sessionStorage.getItem('linkmind.splashed')) return false;
        sessionStorage.setItem('linkmind.splashed', '1');
    } catch { /* Storage is optional. */ }
    return true;
}

export function Splash() {
    const [open, setOpen] = useState(firstVisit);
    const layer = useRef<HTMLDivElement>(null);
    useLayoutEffect(() => {
        const overlay = layer.current;
        if (!overlay) return;
        const logo = overlay.querySelector('svg')!;
        const fly = () => {
            window.clearTimeout(timer);
            window.removeEventListener('keydown', fly);
            overlay.style.pointerEvents = 'none';
            for (const motion of logo.getAnimations({subtree: true})) motion.finish();
            const from = logo.getBoundingClientRect();
            const to = document.querySelector('.sidebar:not([inert]) .brand, .sign-in header .brand')?.getBoundingClientRect();
            const target = to?.width && to.right > 0
                ? {transform: `translate(${to.left - from.left}px,${to.top - from.top}px) scale(${to.width / from.width})`}
                : {opacity: 0, transform: 'scale(.94)'};
            overlay.animate([{backgroundColor: 'var(--bg)'}, {backgroundColor: 'transparent'}],
                {duration: 850, easing: 'ease-out', fill: 'forwards'});
            logo.animate([{}, target], {duration: 850, easing: 'cubic-bezier(.65,0,.35,1)'}).onfinish = () => setOpen(false);
        };
        const timer = window.setTimeout(fly, 3300);
        const fallback = window.setTimeout(() => setOpen(false), 9000);
        overlay.addEventListener('pointerdown', fly, {once: true});
        window.addEventListener('keydown', fly);
        return () => {
            window.clearTimeout(timer);
            window.clearTimeout(fallback);
            window.removeEventListener('keydown', fly);
        };
    }, [open]);
    return open ? <div ref={layer} className="splash" aria-hidden="true"><Brand writing/></div> : null;
}
