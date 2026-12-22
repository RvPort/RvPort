import babel from '@rolldown/plugin-babel'
import react, { reactCompilerPreset } from '@vitejs/plugin-react'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { defineConfig, loadEnv } from 'vite'

const __dirname = path.dirname(fileURLToPath(import.meta.url))

// https://vite.dev/config/
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, __dirname, '')

  return {
    plugins: [react(), babel({ presets: [reactCompilerPreset()] })],
    build: {
      // 共享 CSS Module（三步流程面板与①页面共用 index.module.scss）被 rolldown 归到
      // FileReview chunk 的独立 css，第②③步首屏不加载导致面板裸样式。
      // 关闭 CSS 拆分：全站单 css 随入口加载，样式与 chunk 划分解耦（内网工具，体积可接受）。
      cssCodeSplit: false
    },
    resolve: {
      alias: {
        '@': path.resolve(__dirname, 'src')
      }
    },
    server: {
      port: 5173,
      open: true,
      proxy: {
        '/api': {
          target: env.VITE_API_PROXY_TARGET || 'http://127.0.0.1:8080',
          changeOrigin: true
        }
      }
    }
  }
})
