import {isValidElement, useRef, useState, type ReactNode} from 'react';
import Markdown, {type Components} from 'react-markdown';
import remarkGfm from 'remark-gfm';
import {quoteOffsets} from './QuoteSelection';
import {CopyButton, Icon} from './WorkspaceControls';
import './message-markdown.css';

// Keep the parser's original code and quote nodes while the reply streams.
function CodeBlock({children}: {children?: ReactNode}) {
    const pre = useRef<HTMLPreElement>(null);
    const [wrap, setWrap] = useState(false);
    const language = isValidElement<{className?: string}>(children) ? children.props.className?.replace(/^language-/, '') : '';
    const title = wrap ? '取消自动换行' : '自动换行';
    return <div className={wrap ? 'message-code wrap' : 'message-code'}>
        <div className="code-bar">
            <span>{language}</span>
            <span className="code-tools">
                <button type="button" className="icon-button" title={title} aria-label={title}
                    aria-pressed={wrap} onClick={() => setWrap(!wrap)}><Icon name="wrap"/></button>
                <CopyButton label="复制代码" text={() => pre.current!.textContent!.replace(/\n$/, '')}/>
            </span>
        </div>
        <pre ref={pre}>{children}</pre>
    </div>;
}

const components: Components = {
    pre: CodeBlock,
    a: ({href, children, title}) => {
        if (!href || !URL.canParse(href)) return <>{children}</>;
        const url = new URL(href);
        if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password) return <>{children}</>;
        return <a href={url.href} title={title} target="_blank" rel="noopener noreferrer">{children}</a>;
    },
    // Opening a conversation must not send requests to image hosts.
    img: ({alt}) => <>{alt || '[图片]'}</>,
    table: ({children}) => <div className="message-table"><table>{children}</table></div>,
};

// A result never inherits GFM autolinks, images, quote offsets or code actions.
export function ResultMarkdown({text}: {text: string}) {
    return <Markdown skipHtml unwrapDisallowed
        allowedElements={['p', 'strong', 'em', 'br', 'ul', 'ol', 'li', 'blockquote', 'code']}
        components={{code: ({children}) => <code>{children}</code>}}>{text}</Markdown>;
}

export default function MessageMarkdown({text, link}: {text: string; link?: Components['a']}) {
    return <Markdown remarkPlugins={[remarkGfm]} rehypePlugins={[quoteOffsets]}
        components={link ? {...components, a: link} : components}>{text}</Markdown>;
}
