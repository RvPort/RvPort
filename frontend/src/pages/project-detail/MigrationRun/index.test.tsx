import { MemoryRouter, useLocation } from 'react-router'
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { AxiosError } from 'axios'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { ProjectOverview, ProjectWorkflowStageStatus } from '@/types/project'

import { ProjectOverviewContext } from '../ProjectOverviewContext'
import { projectQueryKeys } from '../queryKeys'
import ManualRepair from '../StageDrawer/ManualRepair'
import MigrationRun from '.'
import { makeMigrationRun, makeMigrationTask, samplePatch, sampleResult } from './testFixtures'

const api = vi.hoisted(() => ({
  run: vi.fn(),
  runs: vi.fn(),
  artifact: vi.fn(),
  task: vi.fn(),
  increments: vi.fn(),
  content: vi.fn(),
  manualCommits: vi.fn(),
  cancel: vi.fn(),
  history: vi.fn(),
  historyFile: vi.fn(),
  editor: vi.fn(),
  file: vi.fn(),
  save: vi.fn()
}))
vi.mock('@/api/project/ai-migration', () => ({
  getAiMigrationRun: api.run,
  getProjectAiMigrations: api.runs,
  getAiMigrationHistory: api.history,
  getAiMigrationManualCommits: api.manualCommits,
  getAiMigrationRepoFile: api.historyFile,
  getAiMigrationEditor: api.editor,
  getAiMigrationEditorFile: api.file,
  saveAiMigrationEdits: api.save,
  getAiMigrationManualPatchUrl: (id: string, commit: string) =>
    `/api/ai-migrations/${id}/editor/commits/${commit}/patch?download=true`,
  getAiMigrationArtifactContent: api.artifact,
  getAiMigrationArtifactDownloadUrl: (id: string, kind: string, version: number) =>
    `/api/ai-migrations/${id}/artifacts/${kind}/download?artifactVersion=${version}`
}))
vi.mock('@/api/project/build-validation', () => ({
  getProjectTask: api.task,
  getProjectTaskLogContent: api.content,
  getProjectTaskLogIncrements: api.increments
}))
vi.mock('@/api/project/task', () => ({ cancelProjectTask: api.cancel }))
vi.mock('@/components/MonacoEditor/configureMonaco', () => ({}))
vi.mock('@/components/MonacoEditor', () => ({
  default: ({
    value,
    onChange,
    readOnly
  }: {
    value: string
    onChange: (value: string) => void
    readOnly: boolean
  }) => (
    <textarea
      aria-label="源码编辑器"
      value={value}
      readOnly={readOnly}
      onChange={(event) => onChange(event.target.value)}
    />
  )
}))
vi.mock('@monaco-editor/react', () => ({
  DiffEditor: ({
    modified,
    original,
    language,
    theme,
    options
  }: {
    modified: string
    original: string
    language: string
    theme: string
    options: { readOnly: boolean; renderSideBySide: boolean }
  }) => (
    <div
      data-testid="migration-monaco"
      data-readonly={options.readOnly}
      data-language={language}
      data-theme={theme}
    >
      <pre>{original}</pre>
      <pre>{modified}</pre>
    </div>
  )
}))
vi.mock('../StageDrawer/components/TaskLogPanel', () => ({
  TaskLogPanel: ({ taskId }: { taskId: string }) => <div>日志 {taskId}</div>
}))

const artifacts = [
  { id: 'artifact-diff', artifactType: 'MIGRATION_DIFF_V1' },
  { id: 'artifact-result', artifactType: 'MIGRATION_RESULT_V1' }
]
const completed = () =>
  makeMigrationRun({
    status: 'SUCCEEDED',
    doneCount: 1,
    falsePositiveCount: 1,
    summary: { artifactVersion: 1 },
    artifacts
  })
const render = (search = '', workflowStages?: ProjectWorkflowStageStatus[], readOnly = false) =>
  renderWithQueryClient(
    <MemoryRouter initialEntries={[`/projects/project-1/workflow/manual/runs/run-1${search}`]}>
      <MigrationRun
        projectId="project-1"
        runId="run-1"
        activeSourceId="source-1"
        readOnly={readOnly}
        workflowStages={workflowStages}
      />
    </MemoryRouter>
  )

async function openDownloads() {
  await userEvent.click(await screen.findByRole('button', { name: '下载产物' }))
  return within(await screen.findByRole('menu'))
}

beforeEach(() => {
  vi.restoreAllMocks()
  vi.resetAllMocks()
  api.content.mockResolvedValue({ logs: {} })
  const empty = { content: '', returnedEvents: 0 }
  api.increments.mockResolvedValue({
    latestEventId: 0,
    hasMore: false,
    logs: { merged: empty, stdout: empty, stderr: empty }
  })
  api.manualCommits.mockResolvedValue([])
  api.task.mockResolvedValue(makeMigrationTask())
  api.runs.mockResolvedValue({ items: [completed()], page: 0, total: 1, pageSize: 20 })
  api.run.mockResolvedValue(completed())
  api.history.mockResolvedValue([
    { hash: 'head', shortHash: 'head', reason: 'stage-end-success', label: '运行成功', structured: true, current: true }
  ])
  api.artifact.mockImplementation(async (_, kind) => ({
    kind,
    content: kind === 'diff' ? samplePatch : sampleResult,
    truncated: false
  }))
})

it.each(['', '?view=review'])(
  'opens terminal activity on %s with one tail request',
  async (view) => {
    api.task.mockResolvedValue(makeMigrationTask({ status: 'SUCCEEDED' }))
    const snapshot = {
      type: 'agent_end',
      messages: [
        { role: 'user', content: '开始' },
        { role: 'assistant', content: [{ type: 'text', text: '检查结束' }], stopReason: 'stop' }
      ]
    }
    api.content.mockResolvedValue({
      logs: { stdout: { hasMore: false, content: JSON.stringify(snapshot) } }
    })
    api.history.mockRejectedValue(new Error('历史提交不可用'))
    render(view)
    await userEvent.click(await screen.findByRole('button', { name: /AI 迁移.*已完成/ }))
    expect(await screen.findByRole('button', { name: /模型说明.*检查结束/ })).toBeInTheDocument()
    expect(api.content).toHaveBeenCalledExactlyOnceWith(
      'task-1',
      { type: 'stdout', lines: 20, offset: 0 },
      { signal: expect.any(AbortSignal), suppressErrorToast: true }
    )
    expect(api.history).toHaveBeenCalledTimes(1)
    expect(api.increments).not.toHaveBeenCalled()
    expect(screen.queryByRole('button', { name: /查看.*日志/ })).not.toBeInTheDocument()
  }
)

it.each([false, true])(
  'loads late review history while preserving manual scroll (%s)',
  async (readingEarlier) => {
    api.task.mockResolvedValue(makeMigrationTask({ status: 'SUCCEEDED' }))
    const content = JSON.stringify({
      type: 'agent_end',
      messages: [
        { role: 'user', content: '开始' },
        { role: 'assistant', content: [{ type: 'text', text: '迁移结束' }], stopReason: 'stop' }
      ]
    })
    let finish!: () => void
    api.content.mockImplementation(
      () =>
        new Promise((resolve) => {
          finish = () => resolve({ logs: { stdout: { content, hasMore: false } } })
        })
    )
    render('?view=review')
    await screen.findByRole('region', { name: '文件审阅' })
    await waitFor(() => expect(api.content).toHaveBeenCalled())
    const activity = screen.getByRole('region', { name: '运行流程' })
    await userEvent.click(within(activity).getByRole('button', { name: /AI 迁移.*已完成/ }))
    Object.defineProperties(activity, {
      clientHeight: { value: 200 },
      scrollHeight: { get: () => (activity.textContent?.includes('迁移结束') ? 800 : 400) }
    })
    activity.scrollTop = readingEarlier ? 60 : 200
    fireEvent.scroll(activity)
    await act(async () => finish())
    await within(activity).findByRole('button', { name: /模型说明.*迁移结束/ })
    expect(activity.scrollTop).toBe(readingEarlier ? 60 : 600)
  }
)

it('shows version history on entry and refreshes the commits when the workspace is ready', async () => {
  api.run.mockResolvedValue(makeMigrationRun())
  api.history.mockRejectedValue({ isAxiosError: true, response: { status: 409 } })
  const { queryClient } = render()
  await waitFor(() => expect(api.history).toHaveBeenCalledWith('run-1', expect.any(AbortSignal)))
  expect(screen.queryByRole('region', { name: '运行版本历史' })).not.toBeInTheDocument()
  expect(
    screen.queryByRole('button', { name: /查看版本历史|收起版本历史/ })
  ).not.toBeInTheDocument()

  api.run.mockResolvedValue(completed())
  api.history.mockResolvedValue([
    { hash: 'head', shortHash: 'head', label: '运行成功', structured: true, current: true },
    { hash: 'base', shortHash: 'base', label: '基线初始化', structured: true, current: false }
  ])
  api.historyFile.mockResolvedValue('int baseline;')
  await act(() =>
    queryClient.invalidateQueries({
      queryKey: projectQueryKeys.aiMigrationRun('project-1', 'run-1'),
      exact: true
    })
  )
  const history = await screen.findByRole('region', { name: '运行版本历史' })
  const version = await within(history).findByRole('combobox', { name: '历史提交' })
  expect(within(history).queryByRole('button', { name: '查看该版本文件' })).not.toBeInTheDocument()
  await userEvent.click(version)
  await userEvent.click(await screen.findByText('base · 基线初始化'))
  await userEvent.click(within(history).getByRole('button', { name: '查看该版本文件' }))
  expect(await screen.findByText('int baseline;')).toBeInTheDocument()
})

it('enables the full source and patch series downloads only when the run publishes them', async () => {
  api.run.mockResolvedValue(completed())
  const page = render()
  await waitFor(() => expect(screen.getByRole('button', { name: '下载产物' })).toBeEnabled())
  const downloads = await openDownloads()
  expect(downloads.getByRole('menuitem', { name: '下载完整源码' })).toHaveAttribute(
    'aria-disabled',
    'true'
  )
  expect(downloads.getByRole('menuitem', { name: '下载补丁序列' })).toHaveAttribute(
    'aria-disabled',
    'true'
  )
  api.run.mockResolvedValue({
    ...completed(),
    summary: { artifactVersion: 3 },
    artifacts: [
      ...artifacts,
      { id: 'diff-v3', artifactType: 'MIGRATION_DIFF_V3' },
      { id: 'source-v3', artifactType: 'MIGRATION_SOURCE_V3' },
      { id: 'series-v3', artifactType: 'MIGRATION_PATCH_SERIES_V3' }
    ]
  })
  await act(() =>
    page.queryClient.invalidateQueries({
      queryKey: projectQueryKeys.aiMigrationRun('project-1', 'run-1')
    })
  )
  expect(await downloads.findByRole('link', { name: '下载完整源码' })).toHaveAttribute(
    'href',
    '/api/ai-migrations/run-1/artifacts/source/download?artifactVersion=3'
  )
  expect(downloads.getByRole('link', { name: '下载补丁序列' })).toHaveAttribute(
    'href',
    '/api/ai-migrations/run-1/artifacts/patch-series/download?artifactVersion=3'
  )
  expect(await downloads.findByRole('link', { name: '下载补丁' })).toHaveAttribute(
    'href',
    '/api/ai-migrations/run-1/artifacts/diff/download?artifactVersion=3'
  )
  expect(downloads.getByRole('link', { name: '下载逐条结论' })).toHaveAttribute(
    'href',
    '/api/ai-migrations/run-1/artifacts/result/download?artifactVersion=3'
  )
  expect(api.artifact).toHaveBeenCalledWith('run-1', 'diff', 3)
})

it('does not fall back when the published version is missing its patch and source', async () => {
  api.run.mockResolvedValue({
    ...completed(),
    summary: { artifactVersion: 2 },
    artifacts: [
      ...artifacts,
      { id: 'source-v1', artifactType: 'MIGRATION_SOURCE_V1' },
      { id: 'unversioned-diff', artifactType: 'MIGRATION_DIFF' }
    ]
  })
  render()
  expect(await screen.findByText('暂未找到补丁')).toBeVisible()
  await waitFor(() => expect(api.artifact).toHaveBeenCalledWith('run-1', 'result', 2))
  expect(api.artifact).toHaveBeenCalledTimes(1)
  expect(screen.queryByRole('button', { name: '编辑修复结果' })).not.toBeInTheDocument()
})

it('shows active migration progress when there is no associated KB scan', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ scanRunId: null }))
  api.task.mockResolvedValue(makeMigrationTask({ message: '正在生成迁移补丁' }))
  render()
  const activity = await screen.findByRole('region', { name: '运行流程' })
  expect(await within(activity).findByText('正在生成迁移补丁')).toBeVisible()
  const header = within(activity).getByText('运行流程').closest('header')!
  expect(within(header).queryByRole('button', { name: /查看.*日志/ })).not.toBeInTheDocument()
  const execution = within(activity).getByRole('region', { name: '执行动态' })
  expect(within(execution).queryByRole('button', { name: '查看原始日志' })).not.toBeInTheDocument()
  expect(within(activity).queryByText(/关联扫描/)).not.toBeInTheDocument()
})

it.each(['RUNNING', 'SUCCEEDED'] as const)(
  'offers diagnostics for an unfinished tool only after the %s task ends',
  async (status) => {
    api.run.mockResolvedValue(makeMigrationRun({ status }))
    api.task.mockResolvedValue(makeMigrationTask({ status }))
    const event = {
      type: 'tool_execution_start',
      toolCallId: 'cmd-1',
      toolName: 'bash',
      args: { command: 'make check' }
    }
    const stdout = { content: '[STDOUT] ' + JSON.stringify(event) + '\n', returnedEvents: 1 }
    api.increments.mockResolvedValue({
      latestEventId: 1,
      hasMore: false,
      logs: { stdout, merged: stdout, stderr: { content: '', returnedEvents: 0 } }
    })
    render()
    if (status === 'SUCCEEDED') {
      await userEvent.click(await screen.findByRole('button', { name: /AI 迁移.*已完成/ }))
    }
    await userEvent.click(await screen.findByRole('button', { name: /^执行命令.*make check/ }))
    const command = await screen.findByLabelText('Shell 命令')
    expect(command).toBeVisible()
    expect(command).toHaveTextContent('$ make check')
    expect(api.content).toHaveBeenCalledTimes(status === 'RUNNING' ? 0 : 1)
    expect(Boolean(screen.queryByRole('button', { name: '查看诊断日志' }))).toBe(
      status === 'SUCCEEDED'
    )
  }
)

it.each(['FAILED', 'TIMEOUT', 'CANCELLED'] as const)(
  'offers diagnostic logs for %s',
  async (status) => {
    api.run.mockResolvedValue(makeMigrationRun({ status }))
    api.task.mockResolvedValue(makeMigrationTask({ status }))
    render()
    expect(await screen.findByRole('button', { name: '查看诊断日志' })).toBeVisible()
  }
)

it('uses historical logs if the run has ended and task details cannot be read', async () => {
  api.run.mockResolvedValue(completed())
  api.task.mockRejectedValue(new Error('offline'))
  render()
  await userEvent.click(await screen.findByRole('button', { name: /AI 迁移.*已完成/ }))
  expect(await screen.findByText('任务详情读取失败')).toBeVisible()
  await waitFor(() =>
    expect(api.content).toHaveBeenCalledWith(
      'task-1',
      { type: 'stdout', lines: 20, offset: 0 },
      expect.anything()
    )
  )
})

it('keeps tool failures visible after folding a recovered turn', async () => {
  api.run.mockResolvedValue(completed())
  api.task.mockResolvedValue(makeMigrationTask({ status: 'SUCCEEDED' }))
  const events = [
    { type: 'turn_start' },
    { type: 'tool_execution_start', toolCallId: 'a', toolName: 'bash', args: { command: 'make' } },
    {
      type: 'tool_execution_end',
      toolCallId: 'a',
      isError: true,
      result: { content: [{ type: 'text', text: 'build error' }] }
    },
    { type: 'turn_end' },
    { type: 'turn_start' },
    { type: 'turn_end' }
  ]
  const stdout = {
    content: events.map((e) => JSON.stringify(e)).join('\n'),
    returnedEvents: events.length
  }
  api.increments.mockResolvedValue({
    latestEventId: 6,
    hasMore: false,
    logs: { stdout, merged: stdout, stderr: { content: '', returnedEvents: 0 } }
  })
  render()
  await userEvent.click(await screen.findByRole('button', { name: /AI 迁移.*已完成/ }))
  const turn = await screen.findByRole('button', { name: /^执行命令\s*1 项工具失败$/ })
  await userEvent.click(turn)
  expect(turn).toHaveAttribute('aria-expanded', 'false')
  expect(turn).toHaveTextContent('1 项工具失败')
  expect(screen.getByRole('button', { name: '无活动' })).not.toHaveTextContent('工具失败')
  await userEvent.click(turn)
  expect(screen.getByRole('button', { name: /执行命令.*build error/ })).toBeVisible()
})

it('opens diagnostics for partially readable stdout and returns to the same flow', async () => {
  const stdout = {
    content:
      '{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"准备检查"}}\n{broken\n',
    returnedEvents: 2
  }
  api.run.mockResolvedValue(makeMigrationRun())
  api.increments.mockResolvedValue({
    latestEventId: 2,
    hasMore: false,
    logs: { stdout, merged: stdout, stderr: { content: '', returnedEvents: 0 } }
  })
  renderWithQueryClient(
    <MemoryRouter initialEntries={['/projects/project-1/workflow/manual/runs/run-1']}>
      <ManualRepair projectId="project-1" migrationRunId="run-1" visible onClose={vi.fn()} />
    </MemoryRouter>
  )
  expect(await screen.findByRole('button', { name: /模型说明.*准备检查/ })).toBeVisible()
  const trigger = screen.getByRole('button', { name: '查看诊断日志' })
  await userEvent.click(trigger)
  const detail = await screen.findByRole('region', { name: '诊断日志' })
  expect(await within(detail).findByText('日志 task-1')).toBeVisible()
  await userEvent.click(screen.getByRole('button', { name: '返回执行概览' }))
  expect(trigger).toHaveFocus()
  expect(screen.getByRole('button', { name: /模型说明.*准备检查/ })).toBeVisible()
})

it('limits editing to the selected current successful commit', async () => {
  api.run.mockResolvedValue({
    ...completed(),
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.history.mockResolvedValue([
    { hash: 'head', shortHash: 'head', current: true, reason: 'stage-end-success', structured: true, label: '运行成功' },
    { hash: 'base', shortHash: 'base', current: false, reason: 'first-init', structured: true, label: '基线初始化' }
  ])
  render()
  expect(await screen.findByRole('button', { name: '编辑修复结果' })).toBeVisible()
  await userEvent.click(screen.getByLabelText('历史提交'))
  await userEvent.click(await screen.findByText('base · 基线初始化'))
  expect(screen.queryByRole('button', { name: '编辑修复结果' })).not.toBeInTheDocument()
})

it.each([
  ['optimize-apply', '性能优化落盘'],
  ['editor-save', null],
  ['agent-finish', null]
])('keeps the editor available after stage completion reason=%s', async (reason, label) => {
  // 方案 B：编辑对象是项目当前源码状态——走完验证/优化后的完成态同样可编辑
  api.run.mockResolvedValue({
    ...completed(),
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.history.mockResolvedValue([
    {
      hash: 'head',
      shortHash: 'head',
      current: true,
      reason,
      structured: true,
      label: label ?? reason
    }
  ])
  render()
  expect(await screen.findByRole('button', { name: '编辑修复结果' })).toBeVisible()
})

it.each([
  [true, 'stage-end-success', 'run-1'],
  [false, 'agent-start', 'run-1'],
  [false, 'stage-end-success', 'newer-run']
])('guards editor URLs for history=%s and reason=%s latest=%s', async (fromMigrationHistory, reason, latestId) => {
  api.runs.mockResolvedValue({ items: [{ ...completed(), id: latestId }], page: 0, total: 1, pageSize: 20 })
  api.run.mockResolvedValue({
    ...completed(),
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.history.mockResolvedValue([{ hash: 'head', shortHash: 'head', current: true, reason }])
  renderWithQueryClient(
    <MemoryRouter initialEntries={[{ pathname: '/', search: '?view=editor', state: { fromMigrationHistory } }]}>
      <MigrationRun projectId="project-1" runId="run-1" />
    </MemoryRouter>
  )
  expect(await screen.findByLabelText('历史提交')).toBeVisible()
  if (latestId === 'newer-run') await waitFor(() => expect(api.runs).toHaveBeenCalled())
  expect(screen.queryByRole('button', { name: '编辑修复结果' })).not.toBeInTheDocument()
  expect(api.editor).not.toHaveBeenCalled()
})

it.each([true, false])('offers an existing patch only for a manual head (%s)', async (manual) => {
  api.run.mockResolvedValue({
    ...completed(),
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.editor.mockResolvedValue({ head: 'current', aiCommit: 'agent', files: [] })
  api.manualCommits.mockResolvedValue(manual ? [{ hash: 'current' }] : [])
  render('?view=editor')
  await waitFor(() =>
    expect(api.manualCommits).toHaveBeenCalledWith('run-1', expect.any(AbortSignal))
  )
  if (manual) expect(await screen.findByRole('link', { name: '下载人工补丁' })).toBeVisible()
  else expect(screen.queryByRole('link', { name: '下载人工补丁' })).not.toBeInTheDocument()
})

it('updates in place on completion and keeps the activity and focus', async () => {
  api.run.mockResolvedValue(makeMigrationRun())
  api.task.mockResolvedValue(makeMigrationTask({ message: '正在生成迁移补丁' }))
  const { queryClient } = render()
  const activity = await screen.findByRole('region', { name: '运行流程' })
  expect(await within(activity).findByText('正在生成迁移补丁')).toBeVisible()
  expect(within(activity).queryByText('开始执行任务')).not.toBeInTheDocument()
  await userEvent.click(within(activity).getByRole('button', { name: '任务准备' }))
  expect(within(activity).getByText('开始执行任务')).toBeVisible()
  expect(within(activity).getByText('任务已提交')).toBeVisible()
  expect(within(activity).queryByText(/scan-1|关联扫描/)).not.toBeInTheDocument()
  const execution = within(activity).getByRole('region', { name: '执行动态' })
  const liveReply = within(execution).getByRole('status')
  expect(within(execution).getByRole('log')).toHaveTextContent('正在生成迁移补丁')
  expect(within(activity).getByText('任务已排队')).toBeVisible()
  expect(within(activity).queryByText('AI 迁移完成')).not.toBeInTheDocument()
  expect(liveReply).toHaveTextContent('运行中')
  expect(liveReply).not.toHaveTextContent('0%')
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  expect(screen.queryByRole('complementary', { name: '文件列表' })).not.toBeInTheDocument()
  activity.focus()
  activity.scrollTop = 40
  expect(screen.queryByRole('button', { name: '下载产物' })).not.toBeInTheDocument()
  expect(api.artifact).not.toHaveBeenCalled()
  api.run.mockResolvedValue(completed())
  const finishedAt = '2026-11-26T09:17:00+08:00'
  api.task.mockResolvedValue(makeMigrationTask({ status: 'SUCCEEDED', finishedAt }))
  await act(() =>
    queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations('project-1') })
  )
  const card = await screen.findByRole('region', { name: '迁移变更' })
  expect(card.compareDocumentPosition(activity) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(within(card).getByText('2 个文件有改动')).toBeVisible()
  const fileEntry = within(card).getByRole('button', { name: 'a/main.c' })
  expect(within(fileEntry).getByText('main.c')).toBeVisible()
  expect(within(fileEntry).getByText('a/')).toBeVisible()
  expect(fileEntry).toHaveAttribute('title', 'a/main.c')
  expect(within(card).getByText('2 条结论')).toBeVisible()
  expect(within(card).getByText('+2')).toBeVisible()
  expect(within(card).getByText('−2')).toBeVisible()
  const completedStep = within(activity).getByRole('button', { name: /AI 迁移.*已完成/ })
  expect(completedStep).toHaveAttribute('aria-expanded', 'false')
  expect(completedStep.querySelector('time')).toHaveAttribute('datetime', finishedAt)
  expect(within(activity).queryByText('AI 迁移完成')).not.toBeInTheDocument()
  expect(api.content).not.toHaveBeenCalled()
  expect(within(activity).queryByText('运行中')).not.toBeInTheDocument()
  expect(screen.queryByTestId('migration-monaco')).not.toBeInTheDocument()
  expect(activity).toHaveFocus()
  expect(screen.getByRole('region', { name: '运行流程' })).toBe(activity)
  expect(activity.scrollTop).toBe(40)
  const downloads = await openDownloads()
  expect(downloads.getByRole('link', { name: '下载补丁' })).toHaveAttribute(
    'href',
    '/api/ai-migrations/run-1/artifacts/diff/download?artifactVersion=1'
  )
})

it('keeps earlier activity in view until the user returns to the latest record', async () => {
  api.run.mockResolvedValue(makeMigrationRun())
  api.task.mockResolvedValue(makeMigrationTask({ message: '正在读取源码' }))
  const { queryClient } = render()
  const activity = await screen.findByRole('region', { name: '运行流程' })
  await within(activity).findByText('正在读取源码')
  let height = 500
  let top = 300
  Object.defineProperties(activity, {
    clientHeight: { value: 200 },
    scrollHeight: { get: () => height },
    scrollTop: {
      get: () => top,
      set: (value: number) => (top = Math.min(value, height - activity.clientHeight))
    }
  })

  const publish = async (message: string) => {
    height += 80
    api.task.mockResolvedValue(makeMigrationTask({ message }))
    await act(() =>
      queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations('project-1') })
    )
    await within(activity).findByText(message)
  }

  await publish('正在读取构建配置')
  await waitFor(() => expect(activity.scrollTop).toBe(380))
  expect(screen.queryByRole('button', { name: '回到最新' })).not.toBeInTheDocument()

  activity.scrollTop = 60
  fireEvent.scroll(activity)
  expect(await screen.findByRole('button', { name: '回到最新' })).toBeVisible()
  expect(screen.queryByText('有新记录')).not.toBeInTheDocument()

  await publish('正在生成迁移补丁')
  expect(
    screen.getByRole('button', { name: '回到最新' }).querySelectorAll('[aria-hidden="true"] > i')
  ).toHaveLength(3)
  expect(activity.scrollTop).toBe(60)

  await userEvent.click(screen.getByRole('button', { name: '回到最新' }))
  expect(activity.scrollTop).toBe(460)
  expect(activity).toHaveFocus()
  expect(screen.queryByText('有新记录')).not.toBeInTheDocument()

  await publish('正在发布迁移产物')
  await waitFor(() => expect(activity.scrollTop).toBe(540))
  expect(screen.queryByRole('button', { name: '回到最新' })).not.toBeInTheDocument()
})

it('groups the migration record and validation links into collapsible workflow steps', async () => {
  render('', [
    { id: 'build', status: 'DONE' },
    { id: 'test', status: 'PENDING', canStart: true }
  ])
  expect(await screen.findByRole('heading', { name: 'AI 迁移完成' })).toBeVisible()
  expect(screen.getByText('1 条已迁移，1 条无需迁移')).toBeVisible()
  expect(screen.queryByText('运行信息')).not.toBeInTheDocument()
  expect(screen.getByRole('link', { name: '性能优化' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/performance-optimization'
  )
  const flow = within(screen.getByRole('region', { name: '运行流程' }))
  expect(flow.getByText('2 / 3 完成')).toBeVisible()
  const migration = flow.getByRole('button', { name: /AI 迁移\s*已完成/ })
  expect(flow.getAllByText(/^[123]\.$/).map((label) => label.textContent)).toEqual([
    '1.',
    '2.',
    '3.'
  ])
  expect(migration).toHaveAttribute('aria-expanded', 'false')
  expect(flow.queryByRole('button', { name: '任务准备' })).not.toBeInTheDocument()
  expect(flow.getByRole('button', { name: /构建验证\s*已完成/ })).toBeVisible()
  await userEvent.click(migration)
  expect(flow.getByRole('button', { name: '任务准备' })).toBeVisible()
  expect(flow.queryByText('AI 迁移完成')).not.toBeInTheDocument()
  expect(
    within(flow.getByText('运行流程').closest('header')!).queryByRole('button', {
      name: /查看.*日志/
    })
  ).not.toBeInTheDocument()
  const build = flow.getByRole('button', { name: /构建验证\s*已完成/ })
  expect(build).toHaveAttribute('aria-expanded', 'false')
  expect(flow.queryByRole('link', { name: '前往构建验证' })).not.toBeInTheDocument()
  await userEvent.click(build)
  const buildPanel = within(document.getElementById(build.getAttribute('aria-controls')!)!)
  expect(buildPanel.getByRole('link', { name: '前往构建验证' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/build'
  )
  expect(buildPanel.getByText('使用项目当前启用的源码')).toBeVisible()
  await userEvent.click(flow.getByRole('button', { name: /自动化测试\s*就绪/ }))
  expect(flow.getByRole('link', { name: '前往自动化测试' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/test'
  )
  await userEvent.click(await screen.findByRole('button', { name: '查看审查' }))
  const review = within(screen.getByRole('region', { name: '文件审阅' }))
  expect(flow.getByRole('link', { name: '前往自动化测试' })).toBeVisible()
  const path = await review.findByText('a/main.c')
  const actions = review.getByRole('group', { name: '文件审阅内容' })
  expect(path.closest('header')).toContainElement(actions)
})

it('keeps project verification links in a historical run without assigning it current stage results', async () => {
  api.run.mockResolvedValue({ ...completed(), sourceRevisionId: 'historical-source' })
  render('?view=review', [
    { id: 'build', status: 'DONE' },
    { id: 'test', status: 'PENDING', canStart: true }
  ])
  expect(await screen.findByText('历史源码')).toBeVisible()
  await screen.findByRole('region', { name: '文件审阅' })
  const activity = screen.getByRole('region', { name: '运行流程' })
  Object.defineProperties(activity, {
    clientHeight: { value: 200 },
    scrollHeight: { value: 500 }
  })
  const step = within(activity).getByRole('button', { name: /AI 迁移/ }).parentElement!
  vi.spyOn(step, 'getBoundingClientRect').mockImplementation(
    () => ({ bottom: 420 - activity.scrollTop }) as DOMRect
  )
  fireEvent.scroll(activity)
  expect(
    screen.getByRole('button', { name: '回到最新' }).querySelector('[data-icon="arrow-down"]')
  ).toBeTruthy()
  activity.scrollTop = 220
  fireEvent.scroll(activity)
  await userEvent.click(screen.getByRole('button', { name: '回到最新' }))
  expect(activity.scrollTop).toBe(300)
  activity.scrollTop = 295
  fireEvent.scroll(activity)
  expect(screen.queryByRole('button', { name: '回到最新' })).not.toBeInTheDocument()
  const flow = within(activity)
  expect(flow.queryByText('2 / 3 完成')).not.toBeInTheDocument()
  for (const [title, stage] of [
    ['构建验证', 'build'],
    ['自动化测试', 'test']
  ]) {
    const step = flow.getByRole('button', { name: title })
    expect(step).toHaveAttribute('aria-expanded', 'false')
    await userEvent.click(step)
    const panel = within(document.getElementById(step.getAttribute('aria-controls')!)!)
    expect(panel.getByText('使用项目当前分析基线')).toBeVisible()
    expect(panel.getByRole('link', { name: `查看项目${title}` })).toHaveAttribute(
      'href',
      `/projects/project-1/workflow/${stage}`
    )
  }
  expect(screen.queryByRole('link', { name: '性能优化' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '编辑修复结果' })).not.toBeInTheDocument()
})

it('opens the inline result overview before file review and editing', async () => {
  function Location() {
    const { pathname, search } = useLocation()
    return (
      <output aria-label="当前路由">
        {pathname}
        {search}
      </output>
    )
  }
  api.run.mockResolvedValue({
    ...completed(),
    sourceRevisionId: 'source-1',
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  renderWithQueryClient(
    <MemoryRouter initialEntries={['/projects/project-1/workflow/manual']}>
      <MigrationRun projectId="project-1" runId="run-1" activeSourceId="source-1" inlineReview />
      <Location />
    </MemoryRouter>
  )
  const changes = within(await screen.findByRole('region', { name: '迁移变更' }))
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  await userEvent.click(changes.getByRole('button', { name: 'b/main.c' }))
  expect(await screen.findByTestId('migration-monaco')).toHaveTextContent('b_new')
  await userEvent.click(screen.getByRole('button', { name: '返回运行概览' }))
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  expect(screen.getByLabelText('当前路由')).toHaveTextContent('/projects/project-1/workflow/manual')
  await userEvent.click(screen.getByRole('button', { name: '查看审查' }))
  expect(await screen.findByRole('region', { name: '文件审阅' })).toBeVisible()
  const tree = within(screen.getByRole('complementary', { name: '文件列表' }))
  expect(tree.getByTitle('a/main.c')).toBeVisible()
  expect(tree.getByTitle('b/main.c')).toBeVisible()
  await userEvent.click(await screen.findByRole('button', { name: '编辑修复结果' }))
  expect(screen.getByLabelText('当前路由')).toHaveTextContent(
    '/projects/project-1/workflow/manual/runs/run-1?view=editor'
  )
})

it('searches full paths, distinguishes same-name files and preserves the view while switching files', async () => {
  const user = userEvent.setup()
  render('?view=review')
  expect(await screen.findByTestId('migration-monaco')).toHaveTextContent('a_new')
  expect(screen.getByTestId('migration-monaco')).toHaveAttribute('data-theme', 'github-light')
  expect(screen.getByTestId('migration-monaco')).toHaveAttribute('data-language', 'cpp')
  expect(screen.getByTestId('migration-monaco')).toHaveAttribute('data-readonly', 'true')
  await user.click(screen.getByText('并排', { exact: true }))
  expect(screen.getByRole('region', { name: '并排代码差异' })).toBeInTheDocument()
  const filter = screen.getByRole('searchbox', { name: '搜索源码文件' })
  await user.type(filter, 'b/main.c{Enter}')
  const directory = within(screen.getByRole('complementary', { name: '文件列表' }))
  await user.click(await directory.findByTitle('b/main.c'))
  expect(await screen.findByRole('button', { name: 'b/main.c' })).toHaveAttribute(
    'aria-current',
    'true'
  )
  expect(screen.getByTestId('migration-monaco')).toHaveTextContent('b_new')
  expect(screen.getByRole('region', { name: '并排代码差异' })).toBeInTheDocument()
  await user.click(await screen.findByText('逐条结论（1）'))
  expect(screen.getByText('此分支已支持 RISC-V')).toBeInTheDocument()
  await user.clear(filter)
  await user.type(filter, 'a/main.c{Enter}')
  await user.click(await screen.findByRole('button', { name: 'a/main.c' }))
  expect(await screen.findByText('改用可移植的位操作')).toBeInTheDocument()
})

it('uses a collapsible file picker and only the single-column diff at narrow widths', async () => {
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(
    DOMRect.fromRect({ width: 680 })
  )
  render('?view=review')
  expect(await screen.findByRole('region', { name: '单列代码差异' })).toBeInTheDocument()
  expect(screen.queryByRole('searchbox', { name: '搜索源码文件' })).not.toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '选择文件' }))
  expect(screen.getByRole('searchbox', { name: '搜索源码文件' })).toBeVisible()
  expect(screen.queryByText('并排', { exact: true })).not.toBeInTheDocument()
})

it('enables downloads independently and lets the user retry artifact errors', async () => {
  api.artifact.mockImplementation(async (_, kind) => {
    if (kind === 'result') throw new Error('network')
    return { kind, content: '', truncated: false }
  })
  render()
  expect(await screen.findByText('本次未修改源码')).toBeInTheDocument()
  expect(await screen.findByText('逐条结论读取失败')).toBeInTheDocument()
  const downloads = await openDownloads()
  expect(downloads.getByRole('link', { name: '下载补丁' })).toBeInTheDocument()
  expect(downloads.getByRole('menuitem', { name: '下载逐条结论' })).toHaveAttribute(
    'aria-disabled',
    'true'
  )
  api.artifact.mockResolvedValue({ kind: 'result', content: sampleResult, truncated: false })
  await userEvent.click(screen.getByRole('button', { name: /^重\s*试$/ }))
  await userEvent.click(await screen.findByRole('button', { name: '查看结论' }))
  expect(await screen.findByText('改用可移植的位操作')).toBeInTheDocument()
  expect((await openDownloads()).getByRole('link', { name: '下载逐条结论' })).toBeInTheDocument()
  const files = within(screen.getByRole('complementary', { name: '文件列表' }))
  await userEvent.click(files.getByText(/未关联文件的结论/))
  expect(await screen.findByText('需核对目标依赖版本')).toBeInTheDocument()
  expect(screen.queryByText(/条待处理/)).not.toBeInTheDocument()
})

it('handles missing, truncated and forbidden artifacts', async () => {
  api.run.mockResolvedValueOnce(completed()).mockResolvedValue(completed())
  api.artifact.mockImplementation(async (_, kind) => {
    if (kind === 'diff') throw Object.assign(new AxiosError(), { response: { status: 403 } })
    return { kind, content: sampleResult.slice(0, 50), truncated: true }
  })
  const { queryClient } = render()
  expect(await screen.findByText('没有权限读取补丁')).toBeInTheDocument()
  expect(await screen.findByText('逐条结论预览已截断，可在概览下载完整文件。')).toBeInTheDocument()
  const downloads = await openDownloads()
  expect(downloads.getByRole('menuitem', { name: '下载补丁' })).toHaveAttribute(
    'aria-disabled',
    'true'
  )
  expect(downloads.getByRole('link', { name: '下载逐条结论' })).toBeInTheDocument()
  api.run.mockResolvedValue(makeMigrationRun({ status: 'SUCCEEDED' }))
  await act(() =>
    queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations('project-1') })
  )
  expect(await screen.findByText('暂未找到逐条结论')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '下载产物' })).not.toBeInTheDocument()
})

it('opens a specific file from the expanded card and returns to the same reading position', async () => {
  const user = userEvent.setup()
  const patch = ['a', 'b', 'c', 'd']
    .map((folder) =>
      samplePatch.split('diff -ruN baseline/b')[0].trimEnd().replaceAll('/a/', `/${folder}/`)
    )
    .join('\n')
  api.artifact.mockImplementation(async (_, kind) => ({
    kind,
    content: kind === 'diff' ? patch : sampleResult,
    truncated: false
  }))
  render()
  const activity = await screen.findByRole('region', { name: '运行流程' })
  const card = within(await screen.findByRole('region', { name: '迁移变更' }))
  expect(card.getAllByRole('listitem')).toHaveLength(3)
  await user.click(card.getByRole('button', { name: '再显示 1 个文件' }))
  Object.defineProperties(activity, {
    clientHeight: { value: 200 },
    scrollHeight: { value: 800 }
  })
  activity.scrollTop = 90
  const opener = card.getByRole('button', { name: 'd/main.c' })
  await user.click(opener)
  const review = await screen.findByRole('region', { name: '文件审阅' })
  expect(review).toHaveFocus()
  expect(activity.scrollTop).toBe(600)
  activity.scrollTop = 120
  fireEvent.scroll(activity)
  expect(within(review).getByTitle('d/main.c')).toBeVisible()
  const directory = within(screen.getByRole('complementary', { name: '文件列表' }))
  expect(directory.getByTitle('d/main.c')).toHaveAttribute('aria-current', 'true')
  expect(within(review).queryByRole('button', { name: '返回运行概览' })).not.toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: '返回运行概览' }))
  expect(activity.scrollTop).toBe(90)
  expect(opener).toHaveFocus()
  await user.click(card.getByRole('button', { name: '查看审查' }))
  expect(activity.scrollTop).toBe(600)
  expect(
    within(await screen.findByRole('region', { name: '文件审阅' })).getByTitle('d/main.c')
  ).toBeVisible()
})

it('keeps queued and syncing runs in the timeline until artifacts arrive', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'QUEUED' }))
  api.task.mockResolvedValue(makeMigrationTask({ status: 'QUEUED', startedAt: null }))
  const { queryClient } = render()
  expect(await screen.findByText('任务排队中')).toBeVisible()
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  api.task.mockResolvedValue(makeMigrationTask({ status: 'SUCCEEDED' }))
  await act(() =>
    queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations('project-1') })
  )
  expect(await screen.findByText('正在同步本次迁移的产物…')).toBeVisible()
  expect(screen.queryByRole('button', { name: '查看审查' })).not.toBeInTheDocument()
  api.run.mockResolvedValue(completed())
  await act(() =>
    queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations('project-1') })
  )
  expect(await screen.findByRole('button', { name: '查看审查' })).toBeVisible()
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
})

it('does not load a foreign project artifact or task', async () => {
  api.run.mockResolvedValue(
    makeMigrationRun({ projectId: 'other', status: 'SUCCEEDED', artifacts })
  )
  render()
  expect(await screen.findByText('此运行不属于当前项目')).toBeInTheDocument()
  expect(api.task).not.toHaveBeenCalled()
  expect(api.artifact).not.toHaveBeenCalled()
})

it('keeps the timeout state and original source while allowing a new run', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ sourceRevisionId: 'old', status: 'TIMEOUT' }))
  api.task.mockResolvedValue(makeMigrationTask({ status: 'RUNNING', errorMessage: '执行器超时' }))
  render()
  expect(await screen.findByText('历史源码')).toBeInTheDocument()
  expect(
    await within(screen.getByRole('region', { name: '迁移结果说明' })).findByText('执行器超时')
  ).toBeVisible()
  expect(screen.getByRole('link', { name: '重新发起迁移' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/manual'
  )
  expect(screen.queryByRole('button', { name: '下载产物' })).not.toBeInTheDocument()
  expect(api.content).not.toHaveBeenCalled()
  expect(screen.queryByRole('button', { name: /构建验证|自动化测试/ })).not.toBeInTheDocument()
})

it('counts pending conclusions and offers navigation to the exact report and regeneration', async () => {
  api.run.mockResolvedValue({
    ...completed(),
    reportId: 'input-report',
    doneCount: 0,
    falsePositiveCount: 1,
    pendingCount: 2
  })
  render()
  expect(await screen.findByText('0 条已迁移，1 条无需迁移，2 条待处理')).toBeVisible()
  expect(await screen.findByText('3 条结论')).toBeVisible()
  expect(screen.getByRole('link', { name: '查看本次输入报告' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report?reportId=input-report'
  )
  expect(screen.getByRole('link', { name: '重新生成评估' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report?regenerate=1'
  )
})

it('cancels only after confirmation and shows the task terminal state', async () => {
  const user = userEvent.setup()
  api.run.mockResolvedValue(makeMigrationRun({ status: 'RUNNING' }))
  api.task.mockResolvedValue(makeMigrationTask({ status: 'RUNNING' }))
  api.cancel.mockImplementation(async () => {
    const cancelled = makeMigrationTask({ status: 'CANCELLED' })
    api.task.mockResolvedValue(cancelled)
    return cancelled
  })
  render('', undefined, true)
  expect(await screen.findByText('只读结果')).toBeVisible()
  await user.click(await screen.findByRole('button', { name: '中断迁移' }))
  expect(api.cancel).not.toHaveBeenCalled()
  await user.click(await screen.findByRole('button', { name: '确认中断' }))
  expect(await screen.findByRole('heading', { name: '正在确认中断结果' })).toBeVisible()
  expect(api.cancel).toHaveBeenCalledWith('task-1', { suppressErrorToast: true })
  expect(screen.queryByRole('button', { name: '中断迁移' })).not.toBeInTheDocument()
})

it('keeps historical source runs read-only even when their task is still active', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'RUNNING', sourceRevisionId: 'old-source' }))
  api.task.mockResolvedValue(makeMigrationTask({ status: 'RUNNING' }))
  render()
  expect(await screen.findByText('历史源码')).toBeVisible()
  expect(screen.queryByRole('button', { name: '中断迁移' })).not.toBeInTheDocument()
})

it('keeps a running task available after cancellation is denied', async () => {
  const user = userEvent.setup()
  api.run.mockResolvedValue(makeMigrationRun({ status: 'RUNNING' }))
  api.task.mockResolvedValue(makeMigrationTask({ status: 'RUNNING' }))
  api.cancel.mockRejectedValue({ isAxiosError: true, response: { status: 403 } })
  render()
  await user.click(await screen.findByRole('button', { name: '中断迁移' }))
  await user.click(await screen.findByRole('button', { name: '确认中断' }))
  expect(await screen.findByText('没有权限中断此迁移。')).toBeVisible()
  expect(within(screen.getByRole('region', { name: '执行动态' })).getByText('运行中')).toBeVisible()
  expect(await screen.findByRole('button', { name: '中断迁移' })).toBeEnabled()
})

it('offers the assessment recovery action for a stale migration input', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'FAILED' }))
  api.task.mockResolvedValue(
    makeMigrationTask({ status: 'FAILED', errorCode: 'AI_MIGRATION_REPORT_STALE' })
  )
  render()
  expect(await screen.findByRole('link', { name: '重新生成评估' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report?regenerate=1'
  )
})

it('uses the drawer header for editor navigation and returns to the originating file review', async () => {
  const base = 'a'.repeat(40)
  api.run.mockResolvedValue({
    ...completed(),
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.editor.mockResolvedValue({ head: base, aiCommit: base, files: ['main.c'] })
  api.file.mockResolvedValue('int main();')
  renderWithQueryClient(
    <MemoryRouter initialEntries={['/projects/project-1/workflow/manual/runs/run-1?view=review']}>
      <ProjectOverviewContext.Provider
        value={{
          data: { currentContext: { activeSourceRevision: { id: 'source-1' } } } as ProjectOverview,
          isError: false,
          isLoading: false,
          isFetching: false,
          refetch: vi.fn()
        }}
      >
        <ManualRepair projectId="project-1" migrationRunId="run-1" visible onClose={vi.fn()} />
      </ProjectOverviewContext.Provider>
    </MemoryRouter>
  )
  const reviewDrawer = await screen.findByRole('dialog', { name: /迁移修复 · 文件审阅/ })
  expect(within(reviewDrawer).getByRole('button', { name: '返回运行概览' })).toBeVisible()
  const projectActions = within(reviewDrawer).getByRole('navigation', { name: '迁移相关操作' })
  expect(reviewDrawer.querySelector('.ant-drawer-header')).toContainElement(projectActions)
  expect(within(projectActions).getByRole('link', { name: '查看当前评估' })).toBeVisible()
  await userEvent.click(await screen.findByRole('button', { name: '编辑修复结果' }))
  const editor = within(await screen.findByRole('region', { name: 'Web IDE' }))
  const back = await screen.findByRole('button', { name: '返回迁移结果' })
  expect(editor.queryByText('编辑修复结果')).not.toBeInTheDocument()
  expect(editor.queryByRole('button', { name: '返回迁移结果' })).not.toBeInTheDocument()
  expect(await editor.findByTitle(base)).toHaveTextContent('aaaaaaaa')
  expect(editor.getByRole('term')).toHaveTextContent('编辑基准')
  await userEvent.click(back)
  expect(await screen.findByRole('region', { name: '文件审阅' })).toBeVisible()
  expect(screen.queryByRole('button', { name: '返回迁移结果' })).not.toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '返回运行概览' }))
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  expect(await screen.findByRole('dialog', { name: 'AI 迁移流程' })).toBeVisible()
})

it('opens a full source workspace for an empty AI patch and saves an independent multi-file commit', async () => {
  const user = userEvent.setup()
  const base = 'a'.repeat(40)
  const commit = 'b'.repeat(40)
  api.run.mockResolvedValue({
    ...completed(),
    doneCount: 0,
    falsePositiveCount: 8,
    artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
  })
  api.artifact.mockImplementation(async (_, kind) => ({
    kind,
    content: kind === 'diff' ? '' : sampleResult,
    truncated: false
  }))
  api.editor.mockResolvedValue({ head: base, aiCommit: base, files: ['lib/main.c', 'lib/util.c'] })
  api.file.mockImplementation(async (_, __, path) => `/* ${path} */\n`)
  api.save.mockResolvedValue({ baseCommit: base, commit })
  render()

  const summary = within(await screen.findByRole('region', { name: '迁移变更' }))
  expect(summary.getByText('本次未修改源码')).toBeInTheDocument()
  expect(summary.getByText('8 条结论')).toBeInTheDocument()
  expect(screen.getByText('8 条均无需迁移')).toBeVisible()
  expect(screen.getByRole('link', { name: '查看当前评估' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report'
  )
  expect(summary.getByRole('button', { name: '查看结论' })).toBeVisible()
  await user.click(await screen.findByRole('button', { name: '编辑修复结果' }))
  const first = await screen.findByRole('textbox', { name: '源码编辑器' })
  expect(first).toHaveValue('/* lib/main.c */\n')
  fireEvent.change(first, { target: { value: 'int main(void) { return 0; }\n' } })
  const editor = screen.getByRole('region', { name: 'Web IDE' })
  const directory = within(editor).getByRole('navigation', { name: '源码目录树' })
  const folder = within(directory).getByRole('button', { name: 'lib' })
  expect(folder).toHaveAttribute('aria-expanded', 'true')
  await user.click(folder)
  expect(within(directory).queryByTitle('lib/util.c')).not.toBeInTheDocument()
  await user.click(folder)
  await user.click(within(directory).getByTitle('lib/util.c'))
  await waitFor(() =>
    expect(screen.getByRole('textbox', { name: '源码编辑器' })).toHaveValue('/* lib/util.c */\n')
  )
  fireEvent.change(screen.getByRole('textbox', { name: '源码编辑器' }), {
    target: { value: 'int x;\n' }
  })
  await user.click(within(directory).getByTitle('lib/main.c'))
  await waitFor(() =>
    expect(screen.getByRole('textbox', { name: '源码编辑器' })).toHaveValue(
      'int main(void) { return 0; }\n'
    )
  )
  await user.click(within(editor).getByRole('button', { name: '保存为修复提交' }))
  expect(await screen.findByText('已保存人工修复提交 bbbbbbbb')).toBeInTheDocument()
  expect(api.save).toHaveBeenCalledWith('run-1', base, [
    { path: 'lib/main.c', content: 'int main(void) { return 0; }\n' },
    { path: 'lib/util.c', content: 'int x;\n' }
  ])
  expect(within(editor).getByRole('link', { name: '下载人工补丁' })).toHaveAttribute(
    'href',
    `/api/ai-migrations/run-1/editor/commits/${commit}/patch?download=true`
  )
})

it('uses the review area for conclusions when there are no associated files', async () => {
  const result = JSON.stringify({
    ...JSON.parse(sampleResult),
    expectedCount: 1,
    missingCount: 0,
    entries: [
      { id: 'rule-1', status: 'NO_WORK_NEEDED', files: [], reason: 'NO_WORK_NEEDED: 属于通用测试' }
    ]
  })
  api.artifact.mockImplementation(async (_, kind) => ({
    kind,
    content: kind === 'diff' ? '' : result,
    truncated: false
  }))
  render('?view=review')
  const review = within(await screen.findByRole('region', { name: '文件审阅' }))
  expect(await review.findByText('属于通用测试')).toBeVisible()
  expect(review.getByText('逐条结论', { exact: true })).toBeVisible()
  expect(review.queryByRole('button', { name: '代码差异' })).not.toBeInTheDocument()
  const directory = within(screen.getByRole('complementary', { name: '文件列表' }))
  expect(directory.getByText('未关联文件的结论（1）').closest('button')).toHaveAttribute(
    'aria-current',
    'true'
  )
})

it.each([true, false])(
  'retains the Web IDE draft on conflict (includes latest revision: %s)',
  async (withDetails) => {
    const user = userEvent.setup()
    const base = 'a'.repeat(40)
    const latest = 'c'.repeat(40)
    api.run.mockResolvedValue({
      ...completed(),
      artifacts: [...artifacts, { id: 'source', artifactType: 'MIGRATION_SOURCE_V1' }]
    })
    api.editor
      .mockResolvedValueOnce({ head: base, aiCommit: base, files: ['main.c'] })
      .mockResolvedValue({ head: latest, aiCommit: base, files: ['main.c'] })
    api.file.mockResolvedValue('int a;\n')
    api.save.mockRejectedValue({
      isAxiosError: true,
      response: {
        data: {
          code: 'AI_MIGRATION_EDITOR_CONFLICT',
          details: withDetails ? { currentCommit: latest } : undefined
        }
      }
    })
    render('?view=editor')
    const source = await screen.findByRole('textbox', { name: '源码编辑器' })
    fireEvent.change(source, { target: { value: 'int draft;\n' } })
    await user.click(screen.getByRole('button', { name: '保存为修复提交' }))
    expect(await screen.findByRole('button', { name: '比对最新版本' })).toBeInTheDocument()
    expect(source).toHaveValue('int draft;\n')
  }
)

it('shows a missing migration input as the primary failure with details collapsed', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'FAILED' }))
  api.task.mockResolvedValue(
    makeMigrationTask({
      status: 'FAILED',
      errorCode: 'AI_MIGRATION_NO_ENTRIES',
      errorMessage: '当前报告没有可迁移条目 / No projectable entries'
    })
  )
  api.history.mockResolvedValue([])
  render('?view=review')

  expect(await screen.findByRole('heading', { name: 'AI 迁移未完成' })).toBeVisible()
  expect(await screen.findByRole('link', { name: '前往评估报告' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report'
  )
  expect(screen.queryByRole('link', { name: '重新发起迁移' })).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: '运行版本历史' })).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: '文件审阅' })).not.toBeInTheDocument()
  const details = within(screen.getByRole('region', { name: '运行详情' }))
  expect(details.getByRole('list', { name: '任务执行记录' })).toBeVisible()
  expect(details.getByRole('alert')).toContainElement(
    details.getByRole('link', { name: '前往评估报告' })
  )
})

it('does not offer to retry a permanent execution failure', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'FAILED' }))
  api.task.mockResolvedValue(
    makeMigrationTask({
      status: 'FAILED',
      errorCode: 'AI_MIGRATION_NOT_RETRYABLE',
      errorMessage: '迁移执行器不可用 / Migration executor unavailable'
    })
  )
  render()
  expect(await screen.findByText('迁移执行器不可用')).toBeVisible()
  expect(screen.queryByRole('link', { name: '重新发起迁移' })).not.toBeInTheDocument()
})

it('shows the running input snapshot and no completed-run actions', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ reportId: 'report-1', itemCount: 8 }))
  api.task.mockResolvedValue(makeMigrationTask())
  render()

  expect(await screen.findByRole('heading', { name: '正在执行 AI 迁移' })).toBeVisible()
  const inputs = within(screen.getByLabelText('本次迁移输入'))
  expect(inputs.getByText('8 条迁移任务项')).toBeVisible()
  expect(inputs.getByText('report-1')).toBeVisible()
  expect(screen.queryByRole('link', { name: '重新生成评估' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '编辑修复结果' })).not.toBeInTheDocument()
})

it('keeps the file tree beside the diff and expands the flow on demand at intermediate widths', async () => {
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(
    DOMRect.fromRect({ width: 960 })
  )
  render('?view=review')
  const summary = await screen.findByRole('button', { name: /运行流程 · AI 迁移已完成/ })
  expect(summary).toHaveAttribute('aria-expanded', 'false')
  expect(screen.getByRole('complementary', { name: '文件列表' })).toBeVisible()
  expect(screen.queryByRole('region', { name: '运行流程' })).toBeNull()
  await userEvent.click(summary)
  expect(screen.getByRole('region', { name: '运行流程' })).toBeVisible()
})

it('offers only current assessment navigation for a historical result missing a report id', async () => {
  render('', undefined, true)
  expect(await screen.findByRole('link', { name: '查看当前评估' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report'
  )
  expect(screen.queryByRole('link', { name: '重新生成评估' })).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: '查看本次输入报告' })).not.toBeInTheDocument()
})

it('waits for report writeback before offering regeneration', async () => {
  api.run.mockResolvedValue({
    ...completed(),
    summary: { artifactVersion: 1, migrationProjectionState: 'PENDING' }
  })
  render()
  const refresh = await screen.findByRole('button', { name: '刷新状态' })
  expect(screen.queryByRole('link', { name: '重新生成评估' })).not.toBeInTheDocument()
  api.run.mockResolvedValue({
    ...completed(),
    summary: { artifactVersion: 1, migrationProjectionState: 'APPLIED' }
  })
  await userEvent.click(refresh)
  expect(await screen.findByRole('link', { name: '重新生成评估' })).toBeVisible()
})

it('explains recorded changes and offers a new migration after a confirmed cancellation', async () => {
  api.run.mockResolvedValue(makeMigrationRun({ status: 'CANCELLED' }))
  render()
  expect(await screen.findByText(/本次运行没有可下载的制品/)).toBeVisible()
  expect(screen.getByRole('link', { name: '重新发起迁移' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/manual'
  )
})
