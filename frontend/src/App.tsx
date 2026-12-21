import { useSyncExternalStore } from 'react'
import { RouterProvider } from 'react-router/dom'
import { QueryClientProvider } from '@tanstack/react-query'
import { ConfigProvider } from 'antd'
import zhCN from 'antd/locale/zh_CN'

import FeedbackBridge from '@/components/FeedbackBridge'
import { queryClient } from '@/queryClient'
import router from '@/router'
import { antdTheme } from '@/theme'

import '@/styles/global.scss'

const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)')
function subscribe(callback: () => void) {
  reducedMotion?.addEventListener('change', callback)
  return () => reducedMotion?.removeEventListener('change', callback)
}
const stillTheme = { ...antdTheme, token: { ...antdTheme.token, motion: false } }
export default function App() {
  const reduce = useSyncExternalStore(subscribe, () => reducedMotion?.matches ?? false)
  return (
    <ConfigProvider variant="outlined" locale={zhCN} theme={reduce ? stillTheme : antdTheme}>
      <FeedbackBridge />
      <QueryClientProvider client={queryClient}>
        <RouterProvider router={router} />
      </QueryClientProvider>
    </ConfigProvider>
  )
}
