import { MemoryRouter, Route, Routes } from 'react-router'
import { fireEvent, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import TaskLogs from './index'
import { matchLines, readPage, searchHistory } from './logPages'

const api = vi.hoisted(() => ({ task: vi.fn(), page: vi.fn(), metadata: vi.fn(), live: vi.fn() }))
vi.mock('@/api/project/projects', () => ({ getProject: async () => ({ name: '示例项目' }) }))
vi.mock('@/api/project/build-validation', () => ({
  getProjectTask: api.task,
  getProjectTaskLogContent: api.page,
  getCombinedTaskLog: api.metadata,
  getProjectTaskLogDownloadUrl: (task: string, id: string) => '/' + task + '/' + id
}))
vi.mock('../StageDrawer/hooks/useTaskLogStream', () => ({ useTaskLogStream: api.live }))
vi.mock('@/components/MonacoEditor', () => ({
  default: ({
    value,
    wordWrap,
    revealLineNumber,
    lineNumberOffset
  }: {
    value: string
    wordWrap: string
    revealLineNumber?: number
    lineNumberOffset: number
  }) => (
    <pre data-wrap={wordWrap} data-first={lineNumberOffset} data-line={revealLineNumber}>
      {value}
    </pre>
  )
}))

const task = {
  id: 't1',
  projectId: 'p1',
  status: 'SUCCEEDED',
  type: 'AI_MIGRATION_VERIFY',
  createdAt: '2026-12-08T08:15:00Z'
}
const resource = { id: 'combined', projectId: 'p1', taskId: 't1', logType: 'COMBINED' }
function render(query = '') {
  return renderWithQueryClient(
    <MemoryRouter initialEntries={['/projects/p1/tasks/t1/logs' + query]}>
      <Routes>
        <Route path="/projects/:projectId/tasks/:taskId/logs" element={<TaskLogs />} />
      </Routes>
    </MemoryRouter>
  )
}
const user = () => userEvent.setup()
const button = (name: string) => screen.getByRole('button', { name })
function page(type: string, offset: number, lines: number) {
  const length = type === 'stderr' ? 0 : 256
  const end = length - offset,
    start = Math.max(0, end - lines)
  const content = Array.from(
    { length: end - start },
    (_, i) => 'line ' + (i + start + 1) + ([4, 120].includes(i + start + 1) ? ' Needle' : '')
  ).join('\n')
  return {
    logs: {
      [type]: {
        content,
        type,
        logId: type === 'merged' ? 'combined' : type,
        offset,
        totalLines: length,
        returnedLines: end - start,
        lines,
        hasMore: start > 0
      }
    }
  }
}
beforeEach(() => {
  vi.clearAllMocks()
  api.task.mockResolvedValue(task)
  api.live.mockReturnValue({ buffers: { merged: '', stdout: '', stderr: '' }, completed: false })
  api.metadata.mockResolvedValue({ items: [resource] })
  api.page.mockImplementation(async (_id, { type, offset, lines }) => page(type, offset, lines))
})
it('verifies the project before reading a task and recovers from an incorrect response', async () => {
  api.task.mockResolvedValueOnce({ ...task, projectId: 'p2' })
  render()
  expect(await screen.findByRole('alert')).toHaveTextContent('无法读取')
  expect(api.page).not.toHaveBeenCalled()
  expect(api.live).not.toHaveBeenCalled()
  await user().click(button('重试'))
  expect(await screen.findByText(/line 256/)).toBeVisible()
})
it('keeps the terminal tail in order, locates matching lines across pages, and shares the stream and line only', async () => {
  const u = user()
  const clipboard = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
  render()
  const text = await screen.findByText(/line 256/)
  expect(text).toHaveAttribute('data-first', '157')
  expect(api.live).toHaveBeenCalledWith(expect.objectContaining({ enabled: false }))
  expect(screen.getByRole('link', { name: '下载日志' })).toHaveAttribute('href', '/t1/combined')
  expect(button('自动换行')).toHaveAttribute('aria-pressed', 'true')
  await u.click(screen.getByLabelText('自动换行'))
  expect(button('自动换行')).toHaveAttribute('aria-pressed', 'false')
  expect(text).toHaveAttribute('data-wrap', 'off')
  await u.type(screen.getByRole('searchbox'), 'needle{Enter}')
  expect(await screen.findByText(/line 120 Needle/)).toHaveAttribute('data-line', '64')
  await u.click(button('下一条匹配'))
  expect(await screen.findByText(/line 4 Needle/)).toHaveAttribute('data-line', '4')
  await u.click(button('复制链接'))
  expect(clipboard).toHaveBeenCalledWith(expect.stringMatching(/\?stream=merged&line=4$/))
  await u.click(button('加载后续日志'))
  expect(await screen.findByText(/line 120 Needle/)).toHaveTextContent(
    /line 4 Needle.*line 120 Needle/
  )
  await u.click(button('回到最新'))
  expect(await screen.findByText(/line 256/)).toBeVisible()
  clipboard.mockRestore()
})
it('handles shared positions and invalid lines without losing the available content', async () => {
  const u = user()
  render('?stream=stdout&line=12')
  expect(await screen.findByText(/line 12 /)).toHaveAttribute('data-line', '12')
  expect(api.metadata).not.toHaveBeenCalled()
  fireEvent.change(screen.getByLabelText('跳转行号'), { target: { value: '152' } })
  await u.click(button('跳转'))
  expect(await screen.findByText(/line 152 /)).toHaveAttribute('data-line', '96')
  await u.click(button('标准错误'))
  expect(await screen.findByText('此通道暂无日志。')).toBeVisible()
})
it('does not download a snapshot using the stdout id', async () => {
  api.metadata.mockResolvedValue({ items: [] })
  render()
  expect(await screen.findByText(/末尾预览/)).toBeVisible()
  expect(screen.getByRole('button', { name: '合并预览' })).toHaveAttribute('aria-pressed', 'true')
  expect(screen.queryByRole('link', { name: '下载日志' })).toBeNull()
  await user().click(button('标准输出'))
  expect(await screen.findByRole('link', { name: '下载日志' })).toHaveAttribute(
    'href',
    '/t1/stdout'
  )
})
it('switches streams while live without opening history and then reads the saved content', async () => {
  api.task.mockResolvedValueOnce({ ...task, status: 'RUNNING' })
  api.live.mockImplementation(({ enabled }) => ({
    buffers: { merged: 'real time', stdout: 'building' },
    completed: false,
    truncated: enabled
  }))
  render()
  expect(await screen.findByText('real time')).toBeVisible()
  expect(screen.getByText(/早期实时日志/)).toBeVisible()
  await user().click(button('标准输出'))
  expect(screen.getByText('building')).toBeVisible()
  expect(api.page).not.toHaveBeenCalled()
  api.live.mock.calls.at(-1)?.[0].onCompleted()
  await waitFor(() => expect(screen.getByText(/line 256/)).toBeVisible())
  expect(screen.queryByText('building')).toBeNull()
})
it('offers a retry on read error and rejects missing or stalled pages', async () => {
  api.page.mockRejectedValueOnce(new Error('unavailable'))
  render('?stream=stdout&line=987')
  await screen.findByText(/日志加载失败/)
  await user().click(button('重试'))
  expect(await screen.findByText(/指定行号超出/)).toBeVisible()
  const signal = new AbortController().signal
  for (const logs of [
    {},
    { stdout: { type: 'stdout', offset: 0, hasMore: true, returnedLines: 0 } }
  ]) {
    api.page.mockResolvedValueOnce({ logs })
    await expect(readPage('t1', 'stdout', 0, 100, signal)).rejects.toThrow('日志分页无效')
  }
})
it('keeps blank line positions, cancels searches and rejects changed log identities', async () => {
  expect(matchLines('X\n\nx', 'x', 3)).toEqual([5, 3])
  const tail = await readPage('t1', 'stdout', 0, 100, new AbortController().signal)
  const controller = new AbortController()
  controller.abort()
  await expect(searchHistory('t1', tail, 'x', controller.signal)).rejects.toThrow()
  const second = page('stdout', 100, 1000)
  second.logs.stdout.logId = 'other'
  api.page.mockResolvedValueOnce(second)
  await expect(searchHistory('t1', tail, 'x', new AbortController().signal)).rejects.toThrow(
    '已更新'
  )
})

it('keeps project context, search and line shortcuts accessible in the light reader', async () => {
  const u = user()
  render()
  await screen.findByText(/line 256/)
  expect(screen.getByText('任务成功')).toBeVisible()
  expect(await screen.findByRole('link', { name: '示例项目' })).toHaveAttribute(
    'href',
    '/projects/p1/workflow'
  )
  fireEvent.keyDown(window, { key: 'f', ctrlKey: true })
  expect(screen.getByRole('searchbox')).toHaveFocus()
  fireEvent.keyDown(window, { key: 'g', metaKey: true })
  expect(screen.getByLabelText('跳转行号')).toHaveFocus()
  fireEvent.keyDown(window, { key: 'f', ctrlKey: true, shiftKey: true })
  expect(screen.getByLabelText('跳转行号')).toHaveFocus()
  await u.click(button('自动换行'))
  await u.click(button('标准输出'))
  expect(button('自动换行')).toHaveAttribute('aria-pressed', 'false')
  expect(button('标准输出')).toHaveAttribute('aria-pressed', 'true')
})

it('toggles AI JSON without changing original search, shared line or download, even across channels', async () => {
  const u = user()
  const clipboard = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue()
  const raw = '[STDOUT] {"message":"build\\nNeedle","count":2}\ntail'
  api.page.mockImplementation(async (_id, { type }) => ({
    logs: {
      [type]: {
        content: raw,
        type,
        logId: type,
        offset: 0,
        totalLines: 2,
        returnedLines: 2,
        lines: 100,
        hasMore: false
      }
    }
  }))
  render('?stream=stdout&line=2')
  const output = await screen.findByText(/Needle/)
  expect(button('格式化')).toHaveAttribute('aria-pressed', 'true')
  expect(screen.getByText('原始日志共 2 行')).toBeVisible()
  expect(output.textContent).toContain('build\n    Needle')
  expect(output).toHaveAttribute('data-line', '6')
  await u.type(screen.getByRole('searchbox'), 'needle{Enter}')
  await waitFor(() => expect(output).toHaveAttribute('data-line', '3'))
  await u.click(button('复制链接'))
  expect(clipboard).toHaveBeenCalledWith(expect.stringMatching(/\?stream=stdout&line=1$/))
  await u.click(button('格式化'))
  expect(output.textContent).toBe(raw)
  expect(output).toHaveAttribute('data-line', '1')
  expect(screen.getByRole('link', { name: '下载日志' })).toHaveAttribute('href', '/t1/stdout')
  expect(api.page).toHaveBeenCalledTimes(1)
  await u.click(button('标准错误'))
  expect((await screen.findByText(/Needle/)).textContent).toBe(raw)
  expect(button('格式化')).toHaveAttribute('aria-pressed', 'false')
})
it.each(['AI_MIGRATION', 'AI_MIGRATION_VERIFY', 'AI_MIGRATION_OPTIMIZE', 'X86_BUILD'])(
  'only formats live AI logs for %s',
  async (type) => {
    api.task.mockResolvedValue({ ...task, type, status: 'RUNNING' })
    const raw = '{"value":true}'
    api.live.mockReturnValue({ buffers: { merged: raw, stdout: '', stderr: '' }, completed: false })
    render()
    const output = await screen.findByText(/value/)
    if (type !== 'X86_BUILD') {
      expect(output.textContent).toBe('{\n  "value": true\n}')
      await user().click(button('格式化'))
    } else expect(screen.queryByRole('button', { name: '格式化' })).toBeNull()
    expect(output.textContent).toBe(raw)
    expect(api.page).not.toHaveBeenCalled()
  }
)
