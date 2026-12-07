import { useEffect, useState } from 'react';
import { createRoot } from 'react-dom/client';
import './styles.css';

const connectionLabels = {
    checking: '正在检查连接',
    up: '连接正常',
    down: '连接不可用',
};

function ConversationPage() {
    const [connection, setConnection] = useState<keyof typeof connectionLabels>('checking');
    const [attempt, setAttempt] = useState(0);

    useEffect(() => {
        const controller = new AbortController();
        const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(8000)]);

        async function checkConnection() {
            try {
                const response = await fetch('/api/health', { signal, cache: 'no-store' });
                const available = response.status === 200 && (await response.json())?.status === 'up';
                if (!controller.signal.aborted) {
                    setConnection(available ? 'up' : 'down');
                }
            } catch {
                if (!controller.signal.aborted) {
                    setConnection('down');
                }
            }
        }

        void checkConnection();
        return () => controller.abort();
    }, [attempt]);

    function checkAgain() {
        setConnection('checking');
        setAttempt((previous) => previous + 1);
    }

    return (
        <>
            <header className="page-header">
                <div className="header-content">
                    <strong>LinkMind</strong>
                    <span className="connection" data-connection={connection} role="status">
                        {connectionLabels[connection]}
                    </span>
                </div>
            </header>
            <main>
                <h1>对话</h1>
                <section className="conversation" aria-label="对话记录">
                    <p>暂无消息</p>
                </section>
                <button type="button" onClick={checkAgain} disabled={connection === 'checking'}>
                    重新检查连接
                </button>
            </main>
        </>
    );
}

createRoot(document.getElementById('root')!).render(<ConversationPage />);
