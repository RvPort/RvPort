import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'

import { feedback } from '@/utils/feedback'

import ArtifactDownload from './ArtifactDownload'
vi.mock('@/utils/feedback', () => ({ feedback: { error: vi.fn() } }))
afterEach(() => {
  vi.unstubAllGlobals()
})
it.each([
  [403, '权限'],
  [410, '过期'],
  [500, '重试']
] as const)('keeps the view and reports failed downloads (%s)', async (status, text) => {
  const fetcher = vi.fn().mockResolvedValue({ ok: false, status })
  vi.stubGlobal('fetch', fetcher)
  render(<ArtifactDownload href="/api/sample">下载</ArtifactDownload>)
  await userEvent.click(screen.getByRole('link'))
  expect(fetcher).toHaveBeenCalledWith('/api/sample', expect.objectContaining({ method: 'HEAD' }))
  expect(feedback.error).toHaveBeenCalledWith(expect.stringContaining(text))
})
it('ignores stale responses and lets the browser stream the current artifact', async () => {
  let reply!: (value: unknown) => void
  vi.stubGlobal(
    'fetch',
    vi
      .fn()
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            reply = resolve
          })
      )
      .mockResolvedValue({ ok: true })
  )
  const click = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
  const view = render(<ArtifactDownload href="/a">下载</ArtifactDownload>)
  await userEvent.click(screen.getByRole('link'))
  view.rerender(<ArtifactDownload href="/b">下载</ArtifactDownload>)
  reply({ ok: true })
  await userEvent.click(screen.getByRole('link'))
  await waitFor(() => expect(click).toHaveBeenCalledTimes(1))
})
