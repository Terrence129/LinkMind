import {lazy, Suspense, useCallback, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {api, errorMessage} from './api';
import {Icon} from './WorkspaceControls';
import {usePolling} from './usePolling';
import './releases.css';

const ReleaseMarkdown = lazy(() => import('./ReleaseMarkdown'));
type Header = {version: string; date: string; title: string; summary: string; announce: boolean};
type Reading = {version: string; viewed: boolean; dismissed: boolean};
type Index = {versions: Header[]; readings: Reading[]; engineering: boolean};
type Chapter = {id: string; title: string; body: string};
export type Destination = 'connections' | 'models' | 'memory' | 'activity';

export function useReleases() {
    const index = usePolling<Index>('/releases', true, 300000);
    const [shown, show] = useState(false);
    const [failure, setFailure] = useState('');
    const latest = index.data?.versions[0];
    const state = index.data?.readings.find(r => r.version === latest?.version);
    const unread = latest && !state?.viewed;
    const mark = useCallback(async (version: string, action: 'read' | 'dismiss') => {
        try {
            await api('/releases/' + version + '/' + action, {method: 'PUT'});
            setFailure('');
            index.refresh();
        } catch (error) {
            setFailure('未能保存更新状态。' + errorMessage(error));
        }
    }, [index.refresh]);

    return {
        entry: <button className="nav-action release-entry" type="button" aria-haspopup="dialog"
            onClick={() => {show(true); index.refresh();}}>
            <Icon name="book"/>What's New
            <span>{latest?.version}</span>{unread && <i aria-label="有新版本"/>}
        </button>,
        intro: unread && latest.announce && !state && !shown ?
            <Introduction key={latest.version} release={latest} open={() => show(true)} mark={mark}/> : null,
        dialog: (go: (destination: Destination) => void, ask: (text: string) => void) => shown ?
            <ReleaseDialog index={index.data} error={failure || index.error} mark={mark}
                retry={index.refresh} go={go} ask={ask} close={() => show(false)}/> : null,
    };
}

function Introduction({release, open, mark}: {
    release: Header; open: () => void; mark: (version: string, action: 'dismiss') => Promise<void>;
}) {
    const [visible, setVisible] = useState(false);
    useEffect(() => {
        let active = true;
        function claim() {
            if (document.hidden) return;
            document.removeEventListener('visibilitychange', claim);
            void api<boolean>('/releases/' + release.version + '/introduction', {method: 'POST'})
                .then(ok => {if (active) setVisible(ok);}).catch(() => {});
        }
        document.addEventListener('visibilitychange', claim);
        claim();
        return () => {active = false; document.removeEventListener('visibilitychange', claim);};
    }, [release.version]);
    if (!visible) return null;
    return <aside className="release-intro" aria-label="助手升级介绍">
        <button type="button" className="icon-button" aria-label="关闭升级提醒"
            onClick={() => {setVisible(false); void mark(release.version, 'dismiss');}}>×</button>
        <strong>我已升级到 LinkMind {release.version}</strong>
        <p>{release.summary}</p>
        <button type="button" className="release-link" onClick={open}>看看这次更新 →</button>
    </aside>;
}

function ReleaseDialog({index, error, mark, retry, close, go, ask}: {
    index?: Index; error?: string; close: () => void; retry: () => void;
    mark: (version: string, action: 'read') => Promise<void>;
    go: (destination: Destination) => void; ask: (text: string) => void;
}) {
    const dialog = useRef<HTMLDialogElement>(null);
    const article = useRef<HTMLElement>(null);
    const [selected, select] = useState('');
    const [full, expand] = useState(false);
    const [technical, change] = useState(false);
    const [section, jump] = useState('');
    const [filter, search] = useState('');
    const version = index?.versions.find(v => v.version === selected) ?? index?.versions[0];
    const id = version?.version;
    const tech = technical && Boolean(index?.engineering);
    const path = '/releases/' + id;
    const notes = usePolling<{body: string}>(path, Boolean(id), 300000);
    const archive = usePolling<Chapter[]>(path + '/engineering', tech, 300000);
    const chapters = archive.data?.filter(c => (c.title + c.id + c.body).toLowerCase().includes(filter.trim().toLowerCase()));
    const chapter = chapters?.find(c => c.id === section) ?? chapters?.[0];
    const viewed = index?.readings.some(r => r.version === id && r.viewed);
    const [limit, setLimit] = useState(12);
    const content = tech ? chapter?.body : notes.data?.body;
    const issue = error || (tech ? archive.error : notes.error);

    useLayoutEffect(() => {
        const el = dialog.current!;
        el.showModal();
        return () => el.close();
    }, []);
    useEffect(() => {
        if (id && notes.data && !viewed) void mark(id, 'read');
    }, [id, notes.data, viewed, mark]);
    useLayoutEffect(() => {article.current?.scrollTo(0, 0);}, [id, tech, chapter?.id]);

    function switchView(value: boolean) {
        change(value);
        search('');
        jump('');
    }
    return <dialog className={'release-dialog' + (full ? ' expanded' : '')} ref={dialog} aria-labelledby="release-title"
        onCancel={close} onClick={e => {if (e.target === dialog.current) close();}}>
        <div className="release-shell">
            <header><strong id="release-title">What's New</strong>
                {index?.engineering && <div className="release-switch">
                    <button aria-pressed={!tech} onClick={() => switchView(false)}>产品更新</button>
                    <button aria-pressed={tech} onClick={() => switchView(true)}>技术档案</button>
                </div>}
                <button className="icon-button expand-release" aria-label={full ? '恢复窗口' : '全屏阅读'}
                    onClick={() => expand(!full)}>{full ? '↙' : '↗'}</button>
                <button className="icon-button" aria-label="关闭版本更新" onClick={close}>×</button>
            </header>
            <div className="release-grid">
                <nav aria-label={tech ? '技术章节' : '版本历史'}>
                    <select aria-label="选择版本" value={id ?? ''} onChange={e => {select(e.target.value); switchView(tech);}}>
                        {index?.versions.map(v => <option key={v.version} value={v.version}>v{v.version} · {v.date}</option>)}
                    </select>
                    {tech ? <>
                        <input type="search" aria-label="搜索本版技术档案" placeholder="搜索模块、类或方法"
                            value={filter} onChange={e => {search(e.target.value); jump('');}}/>
                        <select aria-label="选择技术章节" value={chapter?.id ?? ''} onChange={e => jump(e.target.value)}>
                            {chapters?.map(c => <option key={c.id} value={c.id}>{c.title}</option>)}
                        </select>
                        <div className="release-list">
                            {chapters?.map(c => <button key={c.id} aria-current={chapter?.id === c.id}
                                onClick={() => jump(c.id)}>{c.title}</button>)}
                        </div>
                    </> : <div className="release-list">
                        <small>版本历史</small>
                        {index?.versions.slice(0,limit).map(v =>
                            <button key={v.version} aria-current={id === v.version} onClick={() => select(v.version)}>
                                <b>v{v.version}</b>{v === index.versions[0] && <em>当前</em>}
                                <time>{v.date}</time>
                            </button>)}
                        {index && index.versions.length > limit && <button onClick={() => setLimit(n => n+12)}>查看更多</button>}
                    </div>}
                </nav>
                <article ref={article} tabIndex={0}>
                    {issue && <p role="alert">{issue} <button onClick={() => {retry(); notes.refresh(); archive.refresh();
                        if (id && !viewed && notes.data) void mark(id,'read');}}>重试</button></p>}
                    {tech && chapters?.length === 0 ? <p>本版没有匹配的章节。</p> :
                        content && version ? <>
                            <div className="release-meta">LinkMind {id} <span>·</span> {version.date}
                                {tech && <em>仅创建者</em>}</div>
                            <h1>{tech ? chapter?.title : version.title}</h1>
                            {!tech && <p className="release-summary">{version.summary}</p>}
                            <button type="button" className="release-ask" onClick={() => {
                                close();
                                ask(tech ? '请查阅 LinkMind ' + id + ' 的私人技术档案，带我走读「' + chapter?.title + '」这一章，结合源码解释。'
                                    : '请介绍 LinkMind ' + id + ' 的产品更新，告诉我有哪些新功能可以试用。');
                            }}><Icon name="assistant"/>让助手讲解{tech ? '这章' : '本版'}</button>
                            <Suspense fallback={<p>正在加载阅读器…</p>}>
                                <ReleaseMarkdown text={content} go={destination => {close(); go(destination);}}/>
                            </Suspense>
                        </> : !issue && <p role="status">正在读取版本记录…</p>}
                </article>
            </div>
        </div>
    </dialog>;
}
