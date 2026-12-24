import { evaluationProxy } from './local/evaluation'
import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vitest/config'
import { healthMiddleware, host, ports } from './local/health'

export default defineConfig(({ command, mode, isPreview }) => {
  const local = command === 'serve' && mode === 'integration' && !isPreview ? ports() : null
  return {
    // Vue 共享块名可能带 .vue，后端只提供单扩展名的静态文件。
    build: { rollupOptions: { output: { chunkFileNames: 'assets/chunk-[hash].js' } } },
    plugins: [vue(), {
      name: 'routelens-local-evaluation',
      configureServer(server) {
        server.middlewares.use(evaluationProxy(
          Number(process.env.RL_LIVE_PORT ?? 8080), Number(process.env.RL_DEMO_PORT ?? 18084),
        ))
      },
    }, local && {
      name: 'routelens-local-health',
      configureServer(server) {
        server.middlewares.use(healthMiddleware(local.backend))
      },
    }],
    server: {
      ...(local ? { host, port: local.frontend, strictPort: true } : {}),
      headers: { 'Content-Security-Policy': "frame-ancestors 'none'; form-action 'none'" },
    },
    test: { environment: 'jsdom', include: ['tests/**/*.test.ts'] },
  }
})
