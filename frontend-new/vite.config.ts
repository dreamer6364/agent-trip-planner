import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { resolve } from 'path'
import { existsSync, readFileSync } from 'node:fs'

function loadRootEnv(key: string): string {
  const envPath = resolve(__dirname, '..', '.env')
  if (!existsSync(envPath)) return ''
  for (const line of readFileSync(envPath, 'utf8').split(/\r?\n/)) {
    const m = line.match(/^\s*([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)$/)
    if (m && m[1] === key) return m[2].trim()
  }
  return ''
}

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': resolve(__dirname, 'src'),
    },
  },
  server: {
    port: 3000,
    proxy: {
      '/api': {
        target: 'http://localhost:8086',
        changeOrigin: true,
      },
      '/ws': {
        target: 'ws://localhost:8086',
        ws: true,
      },
    },
  },
  define: {
    __VITE_AMAP_KEY__: JSON.stringify(process.env.VITE_AMAP_KEY || loadRootEnv('VITE_AMAP_KEY')),
    // 卫星图层会触发高德 JS API 额外的 Canvas getImageData 读回，部分浏览器会给出
    // willReadFrequently 性能警告。设为 false 时隐藏切换按钮并禁用卫星图层。
    __VITE_AMAP_ENABLE_SATELLITE__: JSON.stringify(
      (process.env.VITE_AMAP_ENABLE_SATELLITE || loadRootEnv('VITE_AMAP_ENABLE_SATELLITE') || 'true') === 'true'
    ),
  },
})
