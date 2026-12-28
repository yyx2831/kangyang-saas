import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// /api 全部代理到后端 38080：开发与预览都走同一份配置，避免"dev 能跑、preview 404"
const proxy = {
  '/api': {
    target: 'http://127.0.0.1:38080',
    changeOrigin: true,
  },
}

export default defineConfig({
  plugins: [vue()],
  // host 显式给 0.0.0.0：默认 localhost 在本机会只监听 [::1]，127.0.0.1 打不开（实测踩过）
  server: { host: '0.0.0.0', port: 5173, strictPort: true, proxy },
  preview: { host: '0.0.0.0', port: 4173, strictPort: true, proxy },
  build: { chunkSizeWarningLimit: 1200 },
})
