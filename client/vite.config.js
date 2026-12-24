import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 默认对接本机 Spring Boot。也可以指定已包含媒体代理的 Nginx 入口。
const target = process.env.DOVIDEO_PROXY_TARGET || 'http://127.0.0.1:8080'
const proxy = {
  '/api/': { target, changeOrigin: true },
  '/dovideo-lab/videos/': { target, changeOrigin: true }
}

export default defineConfig({
  plugins: [vue()],
  server: { port: 5173, proxy },
  preview: { proxy }
})
