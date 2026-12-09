import {useRef, useState} from 'react';
import type {FormEvent} from 'react';
import {api, errorMessage} from './api';
import type {SearchPage} from './api';

export function HistorySearch({open, revision}: {
    open: (conversationId: string, messageId?: string | null) => void;
    revision: number;
}) {
    const [draft, setDraft] = useState('');
    const [result, setResult] = useState<{term: string; page: SearchPage; revision: number}>();
    const [loading, setLoading] = useState(false);
    const [error, setError] = useState('');
    const latest = useRef(0);

    async function search(term: string, more = false) {
        const request = ++latest.current;
        if (!term) {
            setResult(undefined);
            setLoading(false);
            setError('');
            return;
        }
        setLoading(true);
        setError('');
        if (!more) setResult(undefined);
        try {
            const params = new URLSearchParams({q: term});
            if (more && result?.page.next) {
                params.set('before', result.page.next.before);
                params.set('beforeId', result.page.next.beforeId);
            }
            const page = await api<SearchPage>(`/conversations/search?${params}`);
            if (request !== latest.current) return;
            setResult({term, revision, page: more && result ? {...page, hits: [...result.page.hits, ...page.hits]} : page});
        } catch (failure) {
            if (request === latest.current) setError(errorMessage(failure));
        } finally {
            if (request === latest.current) setLoading(false);
        }
    }

    function submit(event: FormEvent) {
        event.preventDefault();
        void search(draft.trim());
    }

    const matches = result?.revision === revision ? result : undefined;
    return <div className="history-search">
        <form onSubmit={submit}>
            <label className="sr-only" htmlFor="history-search">搜索聊天</label>
            <input id="history-search" type="search" placeholder="搜索聊天" value={draft}
                onChange={event => {setDraft(event.target.value); if (!event.target.value) void search('');}} maxLength={160}/>
            <button disabled={loading}>搜索</button>
        </form>
        {error && <p role="alert">{error}</p>}
        {loading && <p role="status">正在搜索…</p>}
        {matches && <div aria-label="搜索结果">
            {!matches.page.hits.length && <p>没有匹配的对话</p>}
            {matches.page.hits.map(hit => <button key={hit.conversationId} onClick={() => open(hit.conversationId, hit.messageId)}>
                <strong>{hit.title}{hit.archived ? ' · 已归档' : ''}</strong>
                <span>{hit.snippet}</span>
            </button>)}
            {matches.page.next && <button disabled={loading} onClick={() => void search(matches.term, true)}>更多结果</button>}
        </div>}
    </div>;
}
