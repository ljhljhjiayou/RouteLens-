import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vitest/config'
import { healthMiddleware, host, ports } from './local/health'

export default defineConfig(({ command, mode, isPreview }) => {
  const local = command === 'serve' && mode === 'integration' && !isPreview ? ports() : null
  return {
    plugins: [vue(), local && {
      name: 'routelens-local-health',
      configureServer(server) {
        server.middlewares.use(healthMiddleware(local.backend))
      },
    }],
    server: local ? { host, port: local.frontend, strictPort: true } : {},
    test: { environment: 'jsdom', include: ['tests/**/*.test.ts'] },
  }
})
