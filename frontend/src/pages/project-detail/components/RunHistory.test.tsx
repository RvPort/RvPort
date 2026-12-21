import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import { differenceText, inProgress, statusText } from '../utils/runStatus'
import { HistoryButton, RunHistory } from './RunHistory'

it('only reads on demand, retries failures and resets pages on filter changes', async () => {
  const user = userEvent.setup()
  const read = vi
    .fn()
    .mockRejectedValueOnce(new Error('offline'))
    .mockImplementation(async (page: number) => ({
      items: [{ id: String(page) }],
      total: 12,
      page,
      pageSize: 10
    }))
  function List({ status }: { status: string }) {
    return (
      <ConfigProvider theme={{ token: { motion: false } }}>
        <HistoryButton title="记录">
          <RunHistory source={{ url: '/history', filters: { status }, read }}>
            {(item) => <span>记录 {item.id}</span>}
          </RunHistory>
        </HistoryButton>
      </ConfigProvider>
    )
  }
  const view = renderWithQueryClient(<List status="FAILED" />)
  expect(read).not.toHaveBeenCalled()
  await user.click(screen.getByRole('button', { name: /记\s*录/ }))
  await user.click(await screen.findByRole('button', { name: '重新读取' }))
  await waitFor(() => expect(screen.getByText('记录 1')).toBeVisible())
  await user.click(document.querySelector('.ant-pagination-next button')!)
  expect(await screen.findByText('记录 2')).toBeVisible()
  view.rerender(<List status="SUCCEEDED" />)
  await waitFor(() => expect(read).toHaveBeenLastCalledWith(1, expect.any(AbortSignal)))
})
it('keeps terminal and active states distinct', () => {
  expect(differenceText('NOT_OBSERVED')).toBe('本次未发现')
  expect(differenceText('UNKNOWN')).toBe('UNKNOWN')
  expect(statusText('SKIPPED_ALREADY_SATISFIED')).toContain('已满足')
  expect(inProgress('RUNNING')).toBe(true)
  expect(inProgress('CANCELLED')).toBe(false)
  expect(statusText('SUCCEEDED_WITH_REANALYSIS_FAILED')).toContain('重新分析失败')
})
