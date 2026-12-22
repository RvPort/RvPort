import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'

import type {
  MigrationAction,
  MigrationTool,
  MigrationTurn
} from '../../components/ExecutionTrace/migrationActivity'
import MigrationTurns from '../../components/ExecutionTrace/MigrationTurns'
import { projectQueryKeys } from '../../queryKeys'
import StageExecution from './StageExecution'
import StageSurface from './StageSurface'

const logColors = vi.hoisted(() => vi.fn(async () => undefined))
vi.mock('@/components/LogCodeBlock/colorizeLog', () => ({ colorizeLog: logColors }))

it('shows server milestones and updates the current output without opening the full log', async () => {
  const client = new QueryClient()
  const task = {
    createdAt: '2026-12-03T10:00:00Z',
    queuedAt: '2026-12-03T10:00:01Z',
    startedAt: '2026-12-03T10:00:02Z',
    message: '正在读取扫描输入'
  }
  const event = {
    id: 1,
    date: '2026-12-03T10:00:03Z',
    message: '正在分析源码',
    progress: 30
  }
  const key = projectQueryKeys.taskActivity('project', 'scan')
  client.setQueryData(projectQueryKeys.taskActivity('other-project', 'scan'), [event])
  const view = render(
    <StageExecution
      projectId="project"
      taskId="scan"
      status="RUNNING"
      title="知识库扫描正在执行"
      task={task}
    />,
    {
      wrapper: ({ children }) => (
        <QueryClientProvider client={client}>
          <StageSurface visible title="知识库扫描">
            {children}
          </StageSurface>
        </QueryClientProvider>
      )
    }
  )
  expect(screen.getByRole('log', { name: '执行过程' })).toHaveTextContent('正在读取扫描输入')
  const summary = screen.getByRole('button', { name: '任务准备' })
  const log = screen.getByRole('log', { name: '执行过程' })
  expect(summary.compareDocumentPosition(log) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  const heading = screen.getByRole('heading', { name: '知识库扫描正在执行' })
  const header = heading.closest('header')!
  expect(header).toContainElement(screen.getByRole('status'))
  expect(within(header).getByText(/^已运行/)).toBeVisible()
  expect(heading.querySelector('[data-icon="loading"]')).toBeTruthy()
  expect(screen.getByRole('heading', { name: '运行流程' })).toBeVisible()
  expect(summary).toHaveAttribute('aria-expanded', 'false')
  expect(screen.queryByRole('list', { name: '任务执行记录' })).not.toBeInTheDocument()
  expect(screen.queryByText(event.message)).not.toBeInTheDocument()
  act(() => client.setQueryData(key, [event]))
  expect(await screen.findByText(event.message)).toBeVisible()
  expect(screen.getByRole('status')).toHaveTextContent('30%')
  act(() => client.setQueryData(key, [event, { ...event, id: 2, message: '正在汇总结果' }]))
  const nextUpdate = await within(log).findByText('正在汇总结果')
  expect(
    within(log).getByText(event.message).compareDocumentPosition(nextUpdate) &
      Node.DOCUMENT_POSITION_FOLLOWING
  ).toBeTruthy()
  await userEvent.click(summary)
  const list = within(screen.getByRole('list', { name: '任务执行记录' }))
  expect(list.getAllByRole('listitem').map((row) => row.textContent)).toEqual([
    expect.stringContaining('任务已提交'),
    expect.stringContaining('任务已排队'),
    expect.stringContaining('开始执行任务')
  ])
  expect(list.queryByText(event.message)).not.toBeInTheDocument()
  expect(screen.queryByText('任务日志 scan')).not.toBeInTheDocument()
  const logAction = within(header).getByRole('link', { name: '查看原始日志' })
  expect(logAction).toHaveAttribute('target', '_blank')
  expect(logAction).toHaveAttribute('href', '/projects/project/tasks/scan/logs')
  expect(screen.getByRole('log')).not.toContainElement(logAction)
  expect(within(log).getAllByRole('time')).toHaveLength(2)
  act(() =>
    client.setQueryData(key, [
      event,
      { ...event, id: 2, date: '2026-12-03T10:00:05Z', message: '迟到的进度' }
    ])
  )
  view.rerender(
    <StageExecution
      projectId="project"
      taskId="scan"
      status="TIMEOUT"
      task={{ ...task, finishedAt: '2026-12-03T10:00:04Z' }}
      failure={{ title: '扫描超时', reason: '执行器响应超时', action: <button>重试</button> }}
    />
  )
  const failure = within(screen.getByRole('alert'))
  expect(screen.queryByRole('heading', { name: '运行流程' })).not.toBeInTheDocument()
  expect(failure.getByText('执行器响应超时')).toBeVisible()
  expect(failure.getByRole('button', { name: '重试' })).toBeVisible()
  expect(screen.queryByText('迟到的进度')).not.toBeInTheDocument()
  expect(screen.queryByText('运行中')).not.toBeInTheDocument()
})

it('follows new activity in the stage body and pauses while the reader scrolls back', async () => {
  const client = new QueryClient()
  render(
    <QueryClientProvider client={client}>
      <div style={{ overflowY: 'auto' }} data-testid="outer">
        <div style={{ overflowY: 'auto' }} data-testid="stage-body">
          <div>
            <StageExecution projectId="project" taskId="scan" status="RUNNING" />
          </div>
          <div>上一份报告</div>
        </div>
      </div>
    </QueryClientProvider>
  )
  const body = screen.getByTestId('stage-body')
  let height = 100
  let top = 0
  Object.defineProperties(body, {
    clientHeight: { value: 100 },
    scrollHeight: { get: () => height + 500 },
    scrollTop: {
      get: () => top,
      set: (value: number) => (top = Math.max(0, Math.min(value, body.scrollHeight - 100)))
    }
  })
  const transcript = screen.getByRole('region', { name: '执行动态' })
  vi.spyOn(transcript, 'getBoundingClientRect').mockImplementation(
    () => ({ bottom: height - top }) as DOMRect
  )
  const events: { id: number; date: string; message: string }[] = []
  async function publish(message: string) {
    height += 100
    events.push({ id: events.length + 1, date: '2026-12-07T05:29:00Z', message })
    act(() => client.setQueryData(projectQueryKeys.taskActivity('project', 'scan'), [...events]))
    await screen.findByText(message)
    await act(() => new Promise<void>((resolve) => requestAnimationFrame(() => resolve())))
  }
  await publish('准备扫描')
  await waitFor(() => expect(top).toBe(100))
  body.scrollTop = 20
  fireEvent.scroll(body)
  await publish('解析输入')
  expect(top).toBe(20)
  await userEvent.click(screen.getByRole('button', { name: '回到最新' }))
  expect(top).toBe(200)
  await publish('生成报告')
  await waitFor(() => expect(top).toBe(300))
  expect(screen.getByTestId('outer').scrollTop).toBe(0)
})

it('opens structured command details inline and previews the selected file diff without reading logs', async () => {
  const client = new QueryClient()
  const date = '2026-12-03T10:00:03Z'
  client.setQueryData(projectQueryKeys.taskActivity('project', 'migration'), [
    {
      id: 1,
      date,
      message: '先检查项目怎么构建。'
    },
    {
      id: 2,
      date,
      message: '构建命令未通过',
      detail: { kind: 'command', command: 'cmake --build out', output: '构建配置缺失', exitCode: 1 }
    },
    {
      id: 3,
      date,
      message: '更新构建配置',
      detail: {
        kind: 'file',
        path: 'CMakeLists.txt',
        patch: '--- a/CMakeLists.txt\n+++ b/CMakeLists.txt\n-old\n+new',
        additions: 1,
        deletions: 1
      }
    },
    {
      id: 4,
      date,
      message: '构建配置已更新。',
      detail: { kind: 'narration', text: '构建配置已更新。\n接下来补充使用说明。' }
    },
    {
      id: 5,
      date,
      message: '更新说明',
      detail: { kind: 'file', path: 'README.md', patch: '' }
    }
  ])
  const view = render(
    <QueryClientProvider client={client}>
      <StageExecution projectId="project" taskId="migration" status="RUNNING" />
    </QueryClientProvider>
  )
  const transcript = within(screen.getByRole('log', { name: '执行过程' }))
  const groups = transcript.getAllByRole('button')
  expect(groups.map((group) => group.textContent)).toEqual([
    '执行了 1 条命令，修改了 1 个文件',
    '修改了 1 个文件'
  ])
  const first = transcript.getByText('先检查项目怎么构建。')
  const next = transcript.getByText('构建配置已更新。 接下来补充使用说明。')
  expect(first.compareDocumentPosition(groups[0]) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(groups[0].compareDocumentPosition(next) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(next.compareDocumentPosition(groups[1]) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(first).toBeVisible()
  expect(next).toBeVisible()
  expect(screen.queryByText('构建命令未通过')).not.toBeInTheDocument()
  await userEvent.click(groups[0])
  const history = within(screen.getByRole('list', { name: '任务执行记录' }))
  const command = history.getByText('构建命令未通过')
  expect(command.closest('details')).not.toHaveAttribute('open')
  await userEvent.click(command)
  expect(command.closest('details')).toHaveAttribute('open')
  expect(history.getByText('Shell')).toBeVisible()
  expect(history.getByText('$ cmake --build out')).toBeVisible()
  expect(history.getByText('退出码 1')).toBeVisible()
  expect(history.getByText('失败')).toBeVisible()
  expect(history.getByText(/构建配置缺失/)).toBeVisible()

  const file = history.getByRole('button', { name: /CMakeLists\.txt/ })
  await userEvent.click(file)
  expect(file).toHaveAttribute('aria-pressed', 'true')
  const previewPanel = screen.getByRole('complementary', { name: '文件改动预览' })
  expect(previewPanel).toHaveFocus()
  const preview = within(previewPanel)
  expect(preview.getByText('+new')).toHaveAttribute('data-change', 'addition')
  expect(preview.getByText('-old')).toHaveAttribute('data-change', 'deletion')
  expect(preview.getByText('+++ b/CMakeLists.txt')).not.toHaveAttribute('data-change')
  await userEvent.click(groups[1])
  const readme = transcript.getByRole('button', { name: 'README.md' })
  await userEvent.click(readme)
  expect(screen.getByRole('complementary')).toBe(previewPanel)
  expect(file).toHaveAttribute('aria-pressed', 'false')
  expect(screen.getByText('此事件暂无代码差异')).toBeVisible()
  await userEvent.click(preview.getByRole('button', { name: '关闭预览' }))
  expect(readme).toHaveFocus()
  expect(screen.queryByRole('complementary')).not.toBeInTheDocument()
  expect(screen.queryByText('任务日志 migration')).not.toBeInTheDocument()
  await userEvent.click(readme)

  view.rerender(
    <QueryClientProvider client={client}>
      <StageExecution projectId="project" taskId="other" status="QUEUED" />
    </QueryClientProvider>
  )
  expect(screen.getByRole('status')).toHaveTextContent('任务排队中')
  expect(screen.queryByRole('complementary')).not.toBeInTheDocument()
  expect(screen.queryByRole('list', { name: '任务执行记录' })).not.toBeInTheDocument()
})

it('appends migration actions below preparation and keeps file reads separate from model text and edits', async () => {
  const client = new QueryClient()
  const date = '2026-12-07T03:19:40Z'
  const tool = (id: string, name: string, target: string): MigrationTool => ({
    id,
    kind: 'tool',
    name,
    target,
    args: {},
    output: '',
    done: false
  })
  const entries: MigrationAction[] = [
    { id: 'note', kind: 'message', role: 'assistant', text: '检查平台' },
    tool('read', 'read', '/tools/SKILL.md'),
    tool('bash', 'bash', 'ls')
  ]
  const display = (actions: MigrationAction[], extra: MigrationTurn[] = []) => (
    <QueryClientProvider client={client}>
      <StageExecution projectId="p" taskId="r" status="RUNNING" task={{ createdAt: date }}>
        <MigrationTurns
          active
          turns={[{ id: 1, explicit: true, ended: extra.length > 0, actions }, ...extra]}
        />
      </StageExecution>
    </QueryClientProvider>
  )
  const view = render(display(entries))
  const preparation = screen.getByRole('button', { name: '任务准备' })
  const log = screen.getByRole('log')
  expect(preparation.compareDocumentPosition(log) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  const note = within(log).getByRole('button', { name: /模型说明.*检查平台/ })
  const path = within(log).getByText('/tools/SKILL.md')
  expect(note.compareDocumentPosition(path) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  const command = within(log).getByRole('button', { name: /^执行命令.*ls/ })
  expect(path.compareDocumentPosition(command) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(logColors).not.toHaveBeenCalled()
  await userEvent.click(command)
  await waitFor(() => expect(logColors).toHaveBeenCalledWith('$ ls', 'shell', undefined))
  expect(within(log).getByText('暂无输出')).toBeVisible()
  expect(within(log).queryByText('成功')).not.toBeInTheDocument()
  const completed = { ...tool('bash', 'bash', 'ls'), done: true, failed: false }
  view.rerender(display([...entries.slice(0, 2), completed]))
  expect(within(log).getByText('无输出')).toBeVisible()
  expect(within(log).getByText('成功')).toBeVisible()
  expect(command).not.toHaveTextContent('已完成')
  const longCommand = 'printf long-output '.repeat(40).trim()
  view.rerender(display([{ ...completed, target: longCommand }]))
  expect(within(command).getByText(longCommand)).toHaveAttribute('title', longCommand)
  view.rerender(
    display([
      ...entries,
      {
        ...tool('change', 'edit', 'src/main.c'),
        done: true,
        patch: '+test'
      }
    ])
  )
  expect(command).toHaveAttribute('aria-expanded', 'true')
  const change = within(log).getByRole('button', { name: /编辑文件.*src\/main\.c/ })
  expect(command.compareDocumentPosition(change) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  await userEvent.click(change)
  const patch = within(log).getByLabelText('代码差异')
  expect(patch).toBeVisible()
  await waitFor(() => expect(logColors).toHaveBeenCalledWith('+test', 'diff', undefined))
  const args = within(log).getByLabelText('工具参数')
  expect(args).not.toBeVisible()
  await userEvent.click(within(log).getByText('工具参数'))
  expect(args).toBeVisible()
  view.rerender(
    display(
      [...entries, tool('read-again', 'read', '/app/manifest.json')].map((a) => ({
        ...a,
        done: true
      })),
      [
        {
          id: 2,
          explicit: true,
          ended: false,
          actions: [
            { ...entries[0], id: 'second-note' },
            { ...entries[0], id: 'third-note' },
            { ...entries[2], id: 'second-command' }
          ]
        }
      ]
    )
  )
  const first = within(log).getByRole('button', { name: /^已读取文件、运行了命令$/ })
  const second = within(log).getByRole('button', { name: /^正在执行命令 ls$/ })
  expect(first.compareDocumentPosition(second) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(command).toHaveAttribute('aria-expanded', 'true')
  await userEvent.click(first)
  expect(command).not.toBeVisible()
  expect(within(log).getAllByRole('button', { name: /模型说明.*检查平台/ })).toHaveLength(2)
  expect(within(log).getByRole('button', { name: /^执行命令.*ls/ })).toBeVisible()
  await userEvent.click(first)
  expect(command).toBeVisible()
  view.rerender(
    display([
      {
        ...tool('read', 'read', '/tools/SKILL.md'),
        args: { path: '/tools/SKILL.md' },
        output: '# Guide',
        done: true
      }
    ])
  )
  await userEvent.click(within(log).getByRole('button', { name: /读取文件.*\/tools\/SKILL.md/ }))
  expect(await within(log).findByRole('heading', { name: 'Guide' })).toBeVisible()
  await userEvent.click(within(log).getByText('源码'))
  await waitFor(() =>
    expect(logColors).toHaveBeenCalledWith('# Guide', 'plaintext', '/tools/SKILL.md')
  )
  expect(logColors).toHaveBeenCalledWith(
    JSON.stringify({ path: '/tools/SKILL.md' }, null, 2),
    'json',
    undefined
  )
  view.rerender(
    display([
      { ...tool('read', 'read', 'missing.c'), done: true, failed: true, output: '文件不存在' }
    ])
  )
  const failed = within(log).getByRole('button', { name: /读取文件.*失败.*文件不存在/ })
  if (failed.getAttribute('aria-expanded') !== 'true') await userEvent.click(failed)
  expect(within(log).getByLabelText('工具输出')).toHaveTextContent('文件不存在')
})

it('updates a collapsed live group as files and commands arrive, then shows its completed summary', async () => {
  const tool = (name: string, target: string, done = false): MigrationTool => ({
    id: target,
    kind: 'tool',
    name,
    target,
    done,
    args: {},
    output: ''
  })
  const display = (actions: MigrationTool[], ended = false) => (
    <MigrationTurns active turns={[{ id: 2, explicit: true, ended, actions }]} />
  )
  const read = tool('read', '/docs/1.md')
  const second = tool('read', '/docs/2.md')
  const shell = tool('bash', 'make test')
  const view = render(display([read]))
  const header = screen.getByRole('button', { name: /^正在读取文件 1.md$/ })
  expect(within(header).getByText('正在读取文件 1.md')).toHaveAttribute('data-active')
  await userEvent.click(header)
  view.rerender(display([{ ...read, done: true }, second]))
  expect(header).toHaveAccessibleName(/^正在读取文件 2.md$/)
  expect(header).toHaveAttribute('aria-expanded', 'false')
  view.rerender(display([read, second, shell]))
  expect(header).toHaveAccessibleName(/^正在读取文件、执行命令$/)
  view.rerender(
    display(
      [read, second, shell].map((a) => ({ ...a, done: true })),
      true
    )
  )
  expect(header).toHaveAccessibleName(/^已读取文件、运行了命令$/)
  expect(header.querySelector('[data-active]')).toBeNull()
})
