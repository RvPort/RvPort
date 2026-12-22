import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import { makeMigrationRun } from '../testFixtures'
import { useMigrationVersion } from '../useMigrationHistory'
import RunHistory from './RunHistory'

const api = vi.hoisted(() => ({
  workspace: vi.fn(),
  history: vi.fn(),
  file: vi.fn(),
  rollback: vi.fn()
}))
vi.mock('@/api/project/ai-migration', () => ({
  getAiMigrationHistory: api.history,
  getAiMigrationRepoFile: api.file,
  rollbackAiMigration: api.rollback
}))
vi.mock('@/api/project/source-workspace', () => ({ listSourceCommits: api.workspace }))
const entries = [
  {
    hash: 'head',
    shortHash: 'head',
    label: '运行成功',
    structured: true,
    current: true,
    time: '2026-11-30T09:00:00+08:00'
  },
  {
    hash: 'base',
    shortHash: 'base',
    label: '基线初始化',
    structured: true,
    current: false,
    time: '2026-11-30T08:00:00+08:00'
  }
]

beforeEach(() => {
  vi.resetAllMocks()
  api.history.mockResolvedValue(entries)
  api.file.mockResolvedValue('int main() {}')
  api.workspace.mockResolvedValue({ headCommit: 'project-head', workspaceVersion: 0 })
  api.rollback.mockResolvedValue({ state: 'COMPLETED', head: 'new-head', artifactTypes: [] })
})

function render(status: 'SUCCEEDED' | 'RUNNING' = 'SUCCEEDED', path = 'src/a.c') {
  function History() {
    const run = makeMigrationRun({ status })
    const version = useMigrationVersion('project-1', run)
    return <RunHistory projectId="project-1" run={run} initialPath={path} version={version} />
  }
  return renderWithQueryClient(<History />)
}

it('reads a selected source version and blocks unsafe paths', async () => {
  render('SUCCEEDED', '../secret')
  await userEvent.click(await screen.findByRole('combobox', { name: '历史提交' }))
  await userEvent.click(await screen.findByText('base · 基线初始化'))
  const reveal = await screen.findByRole('button', { name: '查看该版本文件' })
  expect(screen.queryByRole('textbox')).not.toBeInTheDocument()
  expect(api.file).not.toHaveBeenCalled()
  await userEvent.click(reveal)
  expect(await screen.findByText('请输入源码内的相对路径。')).toBeInTheDocument()
  expect(api.file).not.toHaveBeenCalled()
  const path = screen.getByLabelText('源码相对路径')
  await userEvent.clear(path)
  await userEvent.type(path, 'src/a.c')
  expect(await screen.findByText('int main() {}')).toBeInTheDocument()
  expect(api.file).toHaveBeenLastCalledWith(
    'run-1',
    'source/src/a.c',
    'base',
    expect.any(AbortSignal)
  )
})

it('requires confirmation, sends the selected commit and refreshes after rollback', async () => {
  render()
  await userEvent.click(await screen.findByRole('combobox', { name: '历史提交' }))
  await userEvent.click(await screen.findByText('base · 基线初始化'))
  await userEvent.click(screen.getByRole('button', { name: '回滚到此版本' }))
  expect(api.rollback).not.toHaveBeenCalled()
  expect(screen.getByRole('dialog')).toBeInTheDocument()
  expect(screen.getByText('所选提交：')).toBeInTheDocument()
  const restore = screen.getByRole('radio', { name: '恢复所选提交' })
  expect(restore).not.toBeChecked()
  expect(screen.getByRole('button', { name: /确认回滚$/ })).toBeDisabled()
  await userEvent.click(restore)
  await userEvent.click(await screen.findByRole('button', { name: /确认回滚$/ }))
  await waitFor(() =>
    expect(api.rollback).toHaveBeenCalledExactlyOnceWith(
      'run-1',
      {
        target: 'hard',
        commitHash: 'base',
        expectedProjectHeadCommit: 'project-head',
        expectedWorkspaceVersion: 0
      },
      expect.any(String)
    )
  )
  expect(await screen.findByText('回滚请求已完成，版本与产物已重新读取。')).toBeVisible()
  expect(api.history.mock.calls.length).toBeGreaterThan(1)
})

it('shows service failure without claiming success', async () => {
  api.rollback.mockRejectedValue(new Error('failed'))
  render()
  await userEvent.click(await screen.findByRole('button', { name: '丢弃未提交修改' }))
  expect(screen.getByRole('radio', { name: '恢复所选提交' })).toBeDisabled()
  expect(screen.getByRole('button', { name: /确认回滚$/ })).toBeDisabled()
  await userEvent.click(screen.getByRole('radio', { name: '丢弃未提交修改' }))
  await userEvent.click(await screen.findByRole('button', { name: /确认回滚$/ }))
  expect(await screen.findByText('未收到回滚结果，可重试同一请求。')).toBeInTheDocument()
  expect(screen.queryByText('回滚请求已完成，版本与产物已重新读取。')).not.toBeInTheDocument()
})

it('omits version controls when a running migration has no repository', async () => {
  api.history.mockRejectedValue(new Error('no repo'))
  render('RUNNING')
  await waitFor(() => expect(api.history).toHaveBeenCalled())
  expect(screen.queryByRole('region', { name: '运行版本历史' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '丢弃未提交修改' })).not.toBeInTheDocument()
})

it.each(['/etc/passwd', '\\etc\\passwd', 'C:\\secret', 'src//main.c', 'src/../main.c'])(
  'does not read an unsafe path %s',
  async (path) => {
    render('SUCCEEDED', path)
    await userEvent.click(await screen.findByRole('combobox', { name: '历史提交' }))
    await userEvent.click(await screen.findByText('base · 基线初始化'))
    await userEvent.click(await screen.findByRole('button', { name: '查看该版本文件' }))
    expect(await screen.findByText('请输入源码内的相对路径。')).toBeInTheDocument()
    expect(api.file).not.toHaveBeenCalled()
  }
)

async function openWorkingTreeRollback() {
  render()
  await userEvent.click(await screen.findByRole('button', { name: '丢弃未提交修改' }))
  await userEvent.click(screen.getByRole('radio', { name: '丢弃未提交修改' }))
  await userEvent.click(await screen.findByRole('button', { name: /确认回滚$/ }))
}

it('resumes the same operation after recovery or a lost response', async () => {
  api.rollback
    .mockResolvedValueOnce({ state: 'RECOVERY_REQUIRED', head: null })
    .mockRejectedValueOnce(new Error('connection lost'))
  await openWorkingTreeRollback()
  expect(await screen.findByText('回滚尚未完成，可重试同一请求以恢复操作。')).toBeInTheDocument()
  await userEvent.click(await screen.findByRole('button', { name: /重试同一请求$/ }))
  expect(await screen.findByText('未收到回滚结果，可重试同一请求。')).toBeInTheDocument()
  await userEvent.click(await screen.findByRole('button', { name: /重试同一请求$/ }))
  expect(await screen.findByText('回滚请求已完成，版本与产物已重新读取。')).toBeInTheDocument()
  const calls = api.rollback.mock.calls
  expect(calls).toHaveLength(3)
  expect(calls[0]).toEqual([
    'run-1',
    {
      target: 'working-tree',
      expectedProjectHeadCommit: 'project-head',
      expectedWorkspaceVersion: 0
    },
    expect.any(String)
  ])
  expect(calls[1]).toEqual(calls[0])
  expect(calls[2]).toEqual(calls[0])
})

it('requires a fresh confirmation after a version conflict', async () => {
  api.workspace.mockResolvedValueOnce({ headCommit: 'first', workspaceVersion: 1 })
  api.rollback.mockRejectedValueOnce({ isAxiosError: true, response: { status: 409 } })
  await openWorkingTreeRollback()
  expect(await screen.findByText('回滚请求被拒绝，请核对最新版本后重新确认。')).toBeInTheDocument()
  expect(await screen.findByText('project-')).toBeInTheDocument()
  expect(api.rollback).toHaveBeenCalledTimes(1)
  await userEvent.click(await screen.findByRole('button', { name: /确认回滚$/ }))
  const [first, second] = api.rollback.mock.calls
  expect(first[1].expectedProjectHeadCommit).toBe('first')
  expect(second[1].expectedProjectHeadCommit).toBe('project-head')
  expect(second[2]).not.toBe(first[2])
})

it('blocks rollback when the workspace cannot be read', async () => {
  api.workspace.mockRejectedValue(new Error('unavailable'))
  render()
  await userEvent.click(await screen.findByRole('button', { name: '丢弃未提交修改' }))
  await userEvent.click(screen.getByRole('radio', { name: '丢弃未提交修改' }))
  expect(await screen.findByText('无法确认项目源码版本。')).toBeInTheDocument()
  expect(screen.getByRole('button', { name: /确认回滚$/ })).toBeDisabled()
  expect(api.rollback).not.toHaveBeenCalled()
})

it('shows a failed receipt even when the HTTP request succeeds', async () => {
  api.rollback.mockResolvedValue({ state: 'FAILED', reasonCode: 'SOURCE_SESSION_EXPIRED' })
  await openWorkingTreeRollback()
  expect(await screen.findByText('回滚失败：SOURCE_SESSION_EXPIRED')).toBeInTheDocument()
  expect(screen.getByRole('dialog')).toBeInTheDocument()
})

it('explains unavailable history for completed legacy runs', async () => {
  api.history.mockRejectedValue({ isAxiosError: true, response: { status: 409 } })
  render()
  expect(await screen.findByText('此运行没有可用的版本历史。')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '丢弃未提交修改' })).not.toBeInTheDocument()
})

it('keeps version details collapsed and available during migration', async () => {
  render('RUNNING')
  const toggle = await screen.findByText('版本历史')
  expect(toggle.closest('details')).not.toHaveAttribute('open')
  await userEvent.click(toggle)
  expect(screen.getByRole('combobox', { name: '历史提交' })).toBeVisible()
  expect(screen.queryByRole('button', { name: '丢弃未提交修改' })).not.toBeInTheDocument()
})

it('refuses a new rollback when the run advances after the dialog opens', async () => {
  render()
  await userEvent.click(await screen.findByRole('button', { name: '丢弃未提交修改' }))
  await userEvent.click(screen.getByRole('radio', { name: '丢弃未提交修改' }))
  api.history.mockResolvedValue([{ ...entries[0], hash: 'new-head' }, entries[1]])
  await userEvent.click(await screen.findByRole('button', { name: /确认回滚$/ }))
  expect(await screen.findByText(/未提交回滚/)).toBeInTheDocument()
  expect(api.rollback).not.toHaveBeenCalled()
})
