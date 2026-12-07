import { defineConfig } from 'vite';

export default defineConfig({
    server: {
        host: '127.0.0.1',
        port: 5173,
        strictPort: true,
        proxy: {
            '/api': {
                target: `http://127.0.0.1:${process.env.LINKMIND_HTTP_PORT || '8080'}`,
                timeout: 7000,
            },
        },
    },
    preview: {
        host: '127.0.0.1',
    },
});
