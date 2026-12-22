import { act, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { AiMigrationVerification } from '@/types/project/ai-migration'

import { RUN_TIME } from '../testFixtures'
import StageResults, { StageHistoryEntry } from './StageResults'

const api = vi.hoisted(() => ({ increments: vi.fn(), content: vi.fn() }))
vi.mock('@/api/project/build-validation', () => ({
  getProjectTaskLogIncrements: api.increments,
  getProjectTaskLogContent: api.content
}))

const record: AiMigrationVerification = {
  id: 'v1',
  projectId: 'project',
  migrationRunId: 'run',
  taskId: 'verify-task',
  status: 'SUCCEEDED',
  summary: null,
  createdAt: RUN_TIME,
  startedAt: RUN_TIME,
  finishedAt: RUN_TIME,
  artifacts: []
}

function chunk(latestEventId: number, ...events: unknown[]) {
  const stdout = {
    content: events.map((e) => '[STDOUT] ' + JSON.stringify(e) + '\n').join(''),
    returnedEvents: events.length
  }
  return {
    latestEventId,
    hasMore: false,
    logs: { merged: stdout, stdout, stderr: { content: '', returnedEvents: 0 } }
  }
}
const first = chunk(
  3,
  { type: 'turn_start' },
  {
    type: 'message_update',
    assistantMessageEvent: { type: 'text_delta', delta: '开始检查编译参数' }
  },
  {
    type: 'tool_execution_start',
    toolCallId: 'test',
    toolName: 'bash',
    args: { command: 'make check' }
  }
)
const last = chunk(
  5,
  {
    type: 'tool_execution_end',
    toolCallId: 'test',
    result: { content: [{ type: 'text', text: 'all tests passed' }] }
  },
  { type: 'turn_end' }
)
const sources: Source[] = []
class Source extends EventTarget {
  close = vi.fn()
  readonly url: string
  constructor(url: string) {
    super()
    this.url = url
    sources.push(this)
  }
  notify(type: string, taskId: string, latestEventId: number) {
    this.dispatchEvent(new MessageEvent(type, { data: JSON.stringify({ taskId, latestEventId }) }))
  }
}
beforeEach(() => {
  vi.stubGlobal('EventSource', Source)
  api.content.mockResolvedValue({ logs: {} })
})
afterEach(() => {
  sources.length = 0
  vi.unstubAllGlobals()
})

it.each(['AI 构建验证', 'AI 性能优化'] as const)(
  'streams %s and preserves expanded actions through completion',
  async (name) => {
    const taskId = name === 'AI 构建验证' ? 'verify-task' : 'optimize-task'
    const refresh = vi.fn()
    const stage = (active: boolean) => (
      <StageResults
        name={name}
        label="结果"
        record={{
          ...record,
          taskId,
          status: active ? 'RUNNING' : 'SUCCEEDED',
          finishedAt: active ? null : RUN_TIME
        }}
        downloads={[]}
        onRefresh={refresh}
      >
        结论内容
      </StageResults>
    )
    api.increments
      .mockResolvedValueOnce(first)
      .mockResolvedValueOnce(last)
      .mockResolvedValue(chunk(5))
    const view = renderWithQueryClient(stage(true))
    expect(await screen.findByText('开始检查编译参数')).toBeVisible()
    const source = sources.at(-1)!
    expect(source.url).toBe('/api/tasks/' + taskId + '/log-notifications?afterEventId=0')
    await userEvent.click(screen.getByRole('button', { name: /^执行命令.*make check/ }))
    act(() => source.notify('task.log.updated', 'wrong-task', 4))
    expect(api.increments).toHaveBeenCalledTimes(1)
    act(() => source.notify('task.log.updated', taskId, 5))
    expect(await screen.findByText(/all tests passed/)).toBeVisible()
    expect(api.increments).toHaveBeenLastCalledWith(taskId, { afterEventId: 3, limit: 500 })
    act(() => source.notify('task.log.completed', taskId, 5))
    await waitFor(() => expect(refresh).toHaveBeenCalledTimes(1))
    expect(source.close).toHaveBeenCalled()
    view.rerender(stage(false))
    expect(screen.getByText('结论内容')).toBeVisible()
    await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
    expect(screen.getByText(/all tests passed/)).toBeVisible()
    expect(api.content).not.toHaveBeenCalled()
    expect(screen.getByRole('link', { name: '查看完整日志' })).toHaveAttribute(
      'href',
      '/projects/project/tasks/' + taskId + '/logs'
    )
  }
)

it('loads a finished record only on demand, with incremental fallback and retry', async () => {
  api.increments
    .mockRejectedValueOnce(new Error('failed'))
    .mockResolvedValueOnce({ ...first, hasMore: true })
    .mockResolvedValueOnce(last)
  renderWithQueryClient(
    <StageResults
      name="AI 构建验证"
      label="验证通过"
      record={record}
      downloads={[]}
      onRefresh={vi.fn()}
    />
  )
  expect(api.content).not.toHaveBeenCalled()
  await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
  expect(await screen.findByText('执行日志读取失败')).toBeVisible()
  expect(screen.getByRole('link', { name: '查看诊断日志' })).toHaveAttribute('target', '_blank')
  await userEvent.click(screen.getByRole('button', { name: /^重\s*试$/ }))
  expect(await screen.findByText('开始检查编译参数')).toBeVisible()
  await waitFor(() =>
    expect(api.increments).toHaveBeenLastCalledWith('verify-task', { afterEventId: 3, limit: 500 })
  )
  expect(api.content).toHaveBeenCalledTimes(1)
})
it('isolates old attempts and provides diagnostics for empty failed logs', async () => {
  api.increments.mockResolvedValue(chunk(0))
  renderWithQueryClient(
    <StageHistoryEntry
      name="AI 性能优化"
      label="优化失败"
      record={{ ...record, taskId: 'old', status: 'FAILED' }}
    >
      历史条目
    </StageHistoryEntry>
  )
  await userEvent.click(screen.getByText(/优化失败/))
  expect(api.content).not.toHaveBeenCalled()
  await userEvent.click(screen.getByText('执行记录'))
  expect(await screen.findByText(/暂无可展示的执行过程/)).toBeVisible()
  expect(screen.getByRole('link', { name: '查看诊断日志' })).toHaveAttribute(
    'href',
    '/projects/project/tasks/old/logs'
  )
})
