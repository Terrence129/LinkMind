import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import type {RefObject} from 'react';
import {createPortal} from 'react-dom';
import type {Element as HastElement, Root} from 'hast';
import type {Quote} from './api';
import {Icon} from './WorkspaceControls';

// Markdown removes delimiters and replaces links with source chips. Preserve the parser's
// position for each literal text run, so identical phrases still point to distinct offsets.
export function quoteOffsets() {
    return (tree: Root, file: {value: unknown}) => {
        const source = String(file.value);
        function run(value: string, offset?: number): HastElement {
            return {type: 'element', tagName: 'span', properties: {'data-quote-offset': offset},
                children: [{type: 'text', value}]};
        }
        function mark(parent: HastElement | Root) {
            parent.children.forEach((node, i) => {
                if (node.type === 'element') return mark(node);
                if ((node.type !== 'text' && node.type !== 'raw') || !node.value) return;
                const position = node.position ?? (parent.type === 'element' && parent.tagName === 'code' ? parent.position : undefined);
                const start = position?.start.offset;
                if (start === undefined) return;
                const literal = source.slice(start, position?.end.offset);
                const index = literal.indexOf(node.value);
                if (index >= 0 && index === literal.lastIndexOf(node.value)) {
                    parent.children[i] = run(node.value, start + index);
                    return;
                }
                // Continuation lines in quotes and lists lose their Markdown prefix.
                // Match only within the corresponding source line, never across repeated phrases.
                const lines = node.value.split('\n');
                const original = literal.split('\n');
                if (lines.length !== original.length || lines.length < 2) return;
                let offset = start;
                parent.children[i] = {type: 'element', tagName: 'span', properties: {},
                    children: lines.map((line, n) => {
                        const raw = original[n];
                        const end = offset + raw.length;
                        offset = end + 1;
                        return run(line + (n < lines.length - 1 ? '\n' : ''), raw.endsWith(line) ? end - line.length : undefined);
                    })};
            });
        }
        mark(tree);
    };
}

function offsets(body: HTMLElement, range: Range) {
    // Range and the API both count UTF-16 code units.
    const runs = Array.from(body.querySelectorAll<HTMLElement>('[data-quote-offset]'))
        .filter(run => range.intersectsNode(run) && range.intersectsNode(run.firstChild!));
    const first = runs[0];
    const last = runs.at(-1);
    if (!first || !last) return null;
    const start = Number(first.dataset.quoteOffset) + (first.firstChild === range.startContainer ? range.startOffset : 0);
    const end = Number(last.dataset.quoteOffset) + (last.firstChild === range.endContainer ? range.endOffset : last.textContent!.length);
    return {start, end};
}

function readSelection(root: HTMLElement) {
    const selection = window.getSelection();
    if (!selection || selection.rangeCount !== 1 || selection.isCollapsed) return null;
    const range = selection.getRangeAt(0);
    const node = range.startContainer;
    const body = (node instanceof Element ? node : node.parentElement)?.closest<HTMLElement>('[data-quote-source]');
    if (!body || !root.contains(body) || !body.contains(range.endContainer) || !range.toString().trim()) return null;
    const ref = offsets(body, range);
    if (!ref || ref.end <= ref.start) return null;
    const rect = Array.from(range.getClientRects()).find(box => box.width && box.height);
    if (!rect) return null;
    return {rect, ref: {...ref, messageId: body.dataset.quoteSource!, revision: body.dataset.revision!}};
}

export function QuoteSelection({thread, onQuote}: {
    thread: RefObject<HTMLElement | null>;
    onQuote: (quote: Quote) => void;
}) {
    const [target, setTarget] = useState<ReturnType<typeof readSelection>>(null);
    const button = useRef<HTMLButtonElement>(null);
    useEffect(() => {
        const controller = new AbortController();
        const {signal} = controller;
        let dragging = false;
        function dismiss() { setTarget(null); }
        function update() {
            if (!dragging && thread.current) setTarget(readSelection(thread.current));
        }
        document.addEventListener('pointerdown', event => {
            if (button.current?.contains(event.target as Node)) return;
            dragging = true;
            dismiss();
        }, {signal});
        function release() {
            if (!dragging) return;
            dragging = false;
            update();
        }
        document.addEventListener('pointerup', release, {signal});
        document.addEventListener('pointercancel', release, {signal});
        document.addEventListener('selectionchange', update, {signal});
        document.addEventListener('keydown', event => { if (event.key === 'Escape') dismiss(); }, {signal});
        window.addEventListener('scroll', dismiss, {signal, capture: true});
        window.addEventListener('resize', dismiss, {signal});
        return () => controller.abort();
    }, [thread]);

    useLayoutEffect(() => {
        const element = button.current;
        if (!target || !element) return;
        const {rect} = target;
        const {offsetWidth: width, offsetHeight: height} = element;
        const x = rect.left + (rect.width - width) / 2;
        const y = rect.top >= height + 12 ? rect.top - height - 6 : rect.bottom + 6;
        element.style.left = Math.max(8, Math.min(x, innerWidth - width - 8)) + 'px';
        element.style.top = Math.max(8, Math.min(y, innerHeight - height - 8)) + 'px';
    }, [target]);

    if (!target) return null;
    return createPortal(<button ref={button} type="button" className="quote-selection"
        onMouseDown={event => event.preventDefault()} onClick={() => {
            onQuote(target.ref);
            window.getSelection()?.removeAllRanges();
            setTarget(null);
        }}><Icon name="quote"/>引用</button>, document.body);
}
