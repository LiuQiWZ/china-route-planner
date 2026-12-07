import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig({
  plugins: [vue()],
  server: { proxy: { '/api': process.env.ROUTE_API_TARGET || 'http://127.0.0.1:18080' } },
  preview: { proxy: { '/api': process.env.ROUTE_API_TARGET || 'http://127.0.0.1:18080' } },
})
