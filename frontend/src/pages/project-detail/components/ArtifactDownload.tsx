import { type ReactNode, useEffect, useRef } from 'react'

import { feedback } from '@/utils/feedback'

function downloadError(status: number) {
  if (status === 401 || status === 403) return '登录已过期或没有产物下载权限。'
  if (status === 404 || status === 410) return '产物不存在或已过期，请刷新后重试。'
  return '无法下载产物，请稍后重试。'
}
// HEAD 只检查响应头，文件流仍由浏览器管理。
export default function ArtifactDownload({
  href,
  children
}: {
  href: string
  children: ReactNode
}) {
  const current = useRef<AbortController>(undefined)
  useEffect(
    () => () => {
      current.current?.abort()
      current.current = undefined
    },
    [href]
  )
  async function download() {
    if (current.current) return
    const controller = new AbortController()
    current.current = controller
    try {
      const response = await fetch(href, {
        method: 'HEAD',
        signal: controller.signal,
        redirect: 'manual'
      })
      if (controller.signal.aborted) return
      if (!response.ok && response.status !== 405) {
        feedback.error(downloadError(response.status))
        return
      }
      const link = document.createElement('a')
      link.href = href
      link.download = ''
      link.click()
    } catch {
      if (!controller.signal.aborted) feedback.error(downloadError(0))
    } finally {
      if (current.current === controller) current.current = undefined
    }
  }
  return (
    <a
      href={href}
      onClick={(event) => {
        event.preventDefault()
        void download()
      }}
    >
      {children}
    </a>
  )
}
