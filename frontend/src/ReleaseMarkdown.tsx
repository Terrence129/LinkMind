import {PreviewImage} from './PreviewImage';
import {useEffect, useState} from 'react';
import Markdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import hljs from 'highlight.js/lib/core';
import java from 'highlight.js/lib/languages/java';
import sql from 'highlight.js/lib/languages/sql';
import json from 'highlight.js/lib/languages/json';
import diff from 'highlight.js/lib/languages/diff';
import 'highlight.js/styles/github-dark.css';
import type {Destination} from './Releases';

for (const [language, syntax] of Object.entries({java, sql, json, diff})) hljs.registerLanguage(language, syntax);
const targets = new Set(['memory','connections','models','activity']);

function Diagram({source}: {source: string}) {
    const [url, setUrl] = useState('');
    useEffect(() => {
        let active = true;
        void import('mermaid').then(async ({default: mermaid}) => {
            if (!active) return;
            mermaid.initialize({startOnLoad: false, securityLevel: 'strict', htmlLabels: false, suppressErrorRendering: true});
            const {svg} = await mermaid.render('diagram-' + crypto.randomUUID(), source);
            if (active) setUrl('data:image/svg+xml;charset=utf-8,' + encodeURIComponent(svg));
        }).catch(() => {if (active) setUrl('error');});
        return () => {active = false;};
    }, [source]);
    if (!url) return <p>正在绘图…</p>;
    return url === 'error' ? <pre>{source}</pre> : <figure><PreviewImage alt="技术关系图" src={url} name="技术关系图.svg"/>
        <details><summary>查看图表源码</summary><pre>{source}</pre></details></figure>;
}

function Code({source, language}: {source: string; language: string}) {
    const [label, setLabel] = useState('复制');
    if (language === 'mermaid') return <Diagram key={source} source={source}/>;
    const syntax = hljs.getLanguage(language);
    return <div className="release-code">
        <div>{language}<button onClick={() => void navigator.clipboard.writeText(source)
            .then(() => setLabel('已复制'), () => setLabel('复制失败'))}>{label}</button></div>
        <pre>{syntax ? <code dangerouslySetInnerHTML={{__html: hljs.highlight(source,{language}).value}}/> :
            <code>{source}</code>}</pre>
    </div>;
}

export default function ReleaseMarkdown({text, go}: {text: string; go: (destination: Destination) => void}) {
    return <Markdown skipHtml remarkPlugins={[remarkGfm]} components={{
        img: () => null,
        a: ({href, children}) => {
            const id = href?.slice(1);
            return href?.startsWith('#') && id && targets.has(id)
                ? <button className="release-link" onClick={() => go(id as Destination)}>{children} ↗</button> : <>{children}</>;
        },
        table: ({children}) => <div className="release-table"><table>{children}</table></div>,
        pre: ({children}) => <>{children}</>,
        code: ({className, children}) => className?.startsWith('language-')
            ? <Code source={String(children)} language={className.slice(9)}/> : <code>{children}</code>,
    }}>{text}</Markdown>;
}
