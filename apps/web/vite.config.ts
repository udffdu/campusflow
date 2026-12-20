import { gateway } from './gateway.mjs'
import { defineConfig } from 'vitest/config'
import vue from '@vitejs/plugin-vue'
export default defineConfig({
  plugins: [vue(),{
    name:'campusflow-api',
    configureServer(server){server.middlewares.use(gateway())}
  }],
  server: { port:5173,strictPort:true,cors:false },
  test: { environment: 'happy-dom', include: ['src/**/*.test.ts'], clearMocks: true },
})
