import {useEffect, useState} from 'react';
import {api, errorMessage} from './api';

type Fact = {itemId: string; revision: number; statement: string};
type Overview = {
    background: Fact[];
    revisions: (Fact & {topicId?: string; topic?: string; quote?: string})[];
    nextAfterItemId?: string;
};

export function MemorySettings() {
    const [page, setPage] = useState<Overview>();
    const [error, setError] = useState('');
    const [cursors, setCursors] = useState<string[]>([]);
    useEffect(() => {
        const controller = new AbortController();
        const after = cursors.at(-1);
        api<Overview>('/memory/overview' + (after ? '?after=' + encodeURIComponent(after) : ''), {signal: controller.signal})
            .then(value => { if (!controller.signal.aborted) setPage(value); })
            .catch(reason => { if (!controller.signal.aborted) setError(errorMessage(reason)); });
        return () => controller.abort();
    }, [cursors]);

    function load(next: string[]) {
        setPage(undefined);
        setError('');
        setCursors(next);
    }

    if (error) return <div role="alert">{error} <button onClick={() => load([])}>重试</button></div>;
    if (!page) return <p role="status">正在读取记忆…</p>;
    const next = page.nextAfterItemId;
    const topics = new Map<string, Overview['revisions']>();
    for (const fact of page.revisions) {
        const topic = fact.topicId || '未归类';
        topics.set(topic, [...(topics.get(topic) ?? []), fact]);
    }
    return <div className="memory-overview">
        <h3>基本认识</h3>
        <p>本人私聊默认带上这些背景，只在相关时使用。群聊和对外草稿另按授权取用。</p>
        <div className="settings-card">
            {page.background.map(f => <div key={f.itemId} className="settings-row">{f.statement}</div>)}
            {!page.background.length && <p className="settings-empty">暂时没有默认背景</p>}
        </div>
        <h3>当前长期记忆</h3>
        <p>按本页主题显示。历史原话和未来才生效的安排可在私聊里另问。要纠正或忘记某件事，直接告诉私人助手。</p>
        {[...topics].map(([topic, facts]) => <section key={topic} className="settings-card">
            <h4>{facts[0]?.topic || '未归类'}</h4>
            {facts.map(f => <div className="settings-row" key={f.itemId}>
                <div className="settings-label">{f.statement}
                    {f.quote && <details><summary>查看依据</summary><small>{f.quote}</small></details>}
                </div>
            </div>)}
        </section>)}
        {!topics.size && <p className="settings-empty">当前没有更多有效记忆</p>}
        <footer>
            <button onClick={() => load([])}>刷新</button>
            {cursors.length > 0 && <button onClick={() => load(cursors.slice(0,-1))}>上一页</button>}
            {next && <button onClick={() => load([...cursors,next])}>下一页</button>}
        </footer>
    </div>;
}
