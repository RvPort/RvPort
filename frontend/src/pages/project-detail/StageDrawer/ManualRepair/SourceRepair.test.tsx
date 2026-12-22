import { fireEvent, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import SourceRepair from './SourceRepair'

const api = vi.hoisted(() => ({
  beginRepair: vi.fn(),
  abortRepair: vi.fn(),
  submitRepair: vi.fn(),
  listSourceCommitFiles: vi.fn()
}))
vi.mock('@/api/project/source-workspace', () => api)
vi.mock('@/utils/feedback', () => ({ feedback: { success: vi.fn(), error: vi.fn() } }))

const base = { expectedHeadCommit: 'abcdef12', expectedWorkspaceVersion: 5, confirmationId: 'list' }
async function setup() {
  const close = vi.fn()
  const user = userEvent.setup()
  const session = {
    sessionId: 'lease',
    baseCommit: base.expectedHeadCommit,
    workspaceVersion: 6,
    expiresAt: new Date(Date.now() + 900000).toISOString()
  }
  api.listSourceCommitFiles.mockResolvedValue({ items: [], total: 0 })
  api.beginRepair.mockResolvedValue(session)
  api.submitRepair
    .mockRejectedValueOnce(new Error('提交超时'))
    .mockResolvedValue({ status: 'PUBLISHED', commit: 'fedcba98' })
  renderWithQueryClient(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <SourceRepair close={close} projectId="p" base={base} />
    </ConfigProvider>
  )
  await user.type(await screen.findByPlaceholderText('新增文件相对路径'), 'a.c')
  await user.click(screen.getByRole('button', { name: /新\s*增/ }))
  fireEvent.change(await screen.findByLabelText('源码内容'), { target: { value: 'int a;' } })
  expect(screen.getByRole('button', { name: '提交修复' })).toBeDisabled()
  await user.type(screen.getByLabelText('修复说明'), 'Fix')
  expect(api.beginRepair).not.toHaveBeenCalled()
  async function submit() {
    await user.click(await screen.findByRole('button', { name: '提交修复' }))
    await user.click(await screen.findByRole('button', { name: /OK|确\s*定/ }))
  }
  await submit()
  await screen.findByText(/提交超时/)
  expect(screen.getByLabelText('源码内容')).toHaveValue('int a;')
  expect(close).not.toHaveBeenCalled()
  return { user, session, close, submit }
}
it('opens a lease only on submission and replays the same write after timeout', async () => {
  const { session, close, submit } = await setup()
  await submit()
  await waitFor(() => expect(close).toHaveBeenCalledOnce())
  expect(api.beginRepair).toHaveBeenCalledExactlyOnceWith('p', base, expect.any(String))
  const key = api.submitRepair.mock.calls[0][4]
  expect(api.submitRepair).toHaveBeenCalledTimes(2)
  expect(api.submitRepair).toHaveBeenLastCalledWith(
    'p',
    session,
    'Fix',
    [expect.objectContaining({ path: 'a.c', expectedAbsent: true, content: 'int a;' })],
    key
  )
  expect(api.abortRepair).not.toHaveBeenCalled()
})
it('aborts the claimed lease only after explicit discard', async () => {
  const { close, user } = await setup()
  await user.click(screen.getByRole('button', { name: /取\s*消/ }))
  expect(api.abortRepair).not.toHaveBeenCalled()
  await user.click(await screen.findByRole('button', { name: '放弃修复' }))
  await waitFor(() => expect(close).toHaveBeenCalledOnce())
  expect(api.abortRepair).toHaveBeenCalledExactlyOnceWith('p', 'lease', expect.any(String))
})
