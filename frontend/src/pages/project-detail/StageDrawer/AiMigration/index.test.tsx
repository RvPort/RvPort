import { type ReactNode, useRef } from 'react'
import { MemoryRouter, useLocation, useNavigationType } from 'react-router'
import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { AxiosError } from 'axios'
import { beforeEach, expect, it, vi } from 'vitest'

import { createAgentRuntime, createModelProfile } from '@/test/model-profile-fixtures'
import { renderWithQueryClient } from '@/test/test-utils'
import type { ProjectOverview } from '@/types/project'

import { makeMigrationRun } from '../../MigrationRun/testFixtures'
import { ProjectOverviewContext } from '../../ProjectOverviewContext'
import { projectQueryKeys } from '../../queryKeys'
import AiMigration from '.'

const api = vi.hoisted(() => ({
  assignments: vi.fn(),
  scans: vi.fn(),
  report: vi.fn(),
  readiness: vi.fn(),
  create: vi.fn(),
  runs: vi.fn(),
  artifact: vi.fn()
}))
vi.mock('@/api/admin/models', () => ({ getModelStageAssignments: api.assignments }))
vi.mock('@/api/project/knowledge-base', () => ({ getProjectKnowledgeBaseScans: api.scans }))
vi.mock('@/api/project/assessment-review', () => ({
  getAssessmentLatest: api.report
}))
vi.mock('@/api/project/workflow', () => ({ getProjectStageReadiness: api.readiness }))
vi.mock('@/api/project/ai-migration', () => ({
  createProjectAiMigration: api.create,
  getProjectAiMigrations: api.runs,
  getAiMigrationArtifactContent: api.artifact
}))

vi.mock('../../MigrationRun', () => ({
  default: ({
    runId,
    inlineReview,
    baselineNotice,
    preparation,
    readOnly
  }: {
    runId: string
    preparation?: ReactNode
    baselineNotice?: ReactNode
    inlineReview?: boolean
    readOnly?: boolean
  }) => (
    <div data-inline={inlineReview} data-locked={readOnly}>
      修复运行 {runId}
      {baselineNotice}
      {preparation}
    </div>
  )
}))

const sourceId = 'source-1'
const projectId = 'project-1'

function migrationReadiness(reasonCode: string, selectedCount: number, projectableCount: number) {
  return {
    prerequisites: [
      {
        key: 'REPORT',
        status: projectableCount > 0 ? 'SATISFIED' : 'MISSING',
        referenceId: 'report-1',
        reasonCode,
        details: { selectedCount, projectableCount, blockedCount: selectedCount - projectableCount }
      }
    ]
  }
}

const entryPath = '/projects/project-1/workflow/manual'
const progressPath = `${entryPath}/runs/run-1`

function RouteLocation() {
  const { pathname, search } = useLocation()
  return (
    <output aria-label="当前路由">
      {useNavigationType()} {pathname}
      {search}
    </output>
  )
}

function MigrationEntry(props: React.ComponentProps<typeof AiMigration>) {
  const refresh = useRef<(() => void) | null>(null)
  return (
    <>
      <button type="button" onClick={() => refresh.current?.()}>
        刷新
      </button>
      <AiMigration {...props} refreshRef={refresh} />
    </>
  )
}

function render(
  visible = true,
  sourceWorkspace?: ProjectOverview['sourceWorkspace'],
  initialHistory = false
) {
  let showHistory = initialHistory
  const onOpenRun = vi.fn()
  const onStageChange = vi.fn()
  const refetch = vi.fn()
  const view = (open: boolean) => (
    <MemoryRouter initialEntries={[entryPath + (initialHistory ? '?view=history' : '')]}>
      <RouteLocation />
      <ProjectOverviewContext.Provider
        value={{
          projectId,
          data: {
            currentContext: { activeSourceRevision: { id: sourceId } },
            sourceWorkspace
          } as ProjectOverview,
          isLoading: false,
          isFetching: false,
          isError: false,
          refetch
        }}
      >
        <MigrationEntry
          projectId={projectId}
          visible={open}
          history={showHistory}
          onOpenRun={onOpenRun}
          onStageChange={sourceWorkspace ? onStageChange : undefined}
        />
      </ProjectOverviewContext.Provider>
    </MemoryRouter>
  )
  const page = renderWithQueryClient(view(visible))
  return {
    ...page,
    onOpenRun,
    onStageChange,
    show: (open: boolean) => page.rerender(view(open)),
    openHistory: () => {
      showHistory = true
      page.rerender(view(true))
    }
  }
}

beforeEach(() => {
  vi.resetAllMocks()
  api.assignments.mockResolvedValue([
    {
      stage: 'AI_MIGRATION',
      modelProfile: createModelProfile({ wireApi: 'CHAT' }),
      agentRuntime: createAgentRuntime()
    }
  ])
  api.report.mockResolvedValue({
    currentReport: { reportId: 'report-1', sourceRevisionId: sourceId }
  })
  api.readiness.mockResolvedValue(migrationReadiness('REPORT_READY', 3, 2))
  api.runs.mockResolvedValue({ items: [], total: 0, page: 0, pageSize: 20 })
})

it('directs pending source commits to baseline confirmation even when the previous report was eligible', async () => {
  api.runs.mockResolvedValue({
    items: [makeMigrationRun({ status: 'SUCCEEDED' })],
    total: 1,
    page: 0,
    pageSize: 20
  })
  const page = render(true, {
    state: 'BASELINE_PENDING',
    baselineCommit: '1234567890abcdef'
  } as ProjectOverview['sourceWorkspace'])
  const notice = await screen.findByText('已生成新的源码提交，需确认新的分析基线。')
  const next = within(notice).getByRole('button', { name: '前往源码管理' })
  expect(screen.queryByRole('heading', { name: '最近一次成功修复' })).not.toBeInTheDocument()
  expect(next).toBeVisible()
  expect(screen.queryByText('迁移输入与执行配置')).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: '迁移输入' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '发起迁移' })).not.toBeInTheDocument()
  const result = screen.getByRole('region', { name: '最近一次成功修复' })
  expect(within(result).queryByText('只读')).not.toBeInTheDocument()
  expect(await within(result).findByText('修复运行 run-1')).toHaveAttribute('data-inline', 'true')
  expect(within(result).getByText('修复运行 run-1')).toHaveAttribute('data-locked', 'false')
  await userEvent.click(next)
  expect(page.onStageChange).toHaveBeenCalledWith('assets')
  expect(api.create).not.toHaveBeenCalled()
})

it('keeps old-baseline fixes in history and sends the confirmed baseline to assessment', async () => {
  api.report.mockResolvedValue({ currentReport: null })
  api.runs.mockResolvedValue({
    items: [
      makeMigrationRun({
        id: 'old-run',
        sourceRevisionId: 'source-old',
        status: 'SUCCEEDED',
        summary: { artifactVersion: 1 },
        artifacts: [{ id: 'diff-1', artifactType: 'MIGRATION_DIFF_V1' }]
      })
    ],
    total: 1,
    page: 0,
    pageSize: 20
  })
  const page = render(true, {
    state: 'READY',
    initialCommit: 'old-commit',
    baselineCommit: 'new-commit'
  } as ProjectOverview['sourceWorkspace'])

  expect(await screen.findByText('新基线待评估')).toBeVisible()
  expect(screen.queryByRole('region', { name: '最近一次成功修复' })).not.toBeInTheDocument()
  expect(screen.queryByText('修复运行 old-run')).not.toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '前往评估报告' }))
  expect(page.onStageChange).toHaveBeenCalledWith('report')
  expect(api.create).not.toHaveBeenCalled()
  page.openHistory()
  expect((await screen.findByRole('link', { name: '查看结果' })).getAttribute('href')).toContain(
    'old-run'
  )
})

it('shows a successful repair for the current baseline after confirmation', async () => {
  api.runs.mockResolvedValue({
    items: [makeMigrationRun({ status: 'SUCCEEDED', sourceRevisionId: sourceId })],
    total: 1,
    page: 0,
    pageSize: 20
  })
  render(true, {
    state: 'READY',
    initialCommit: 'old-commit',
    baselineCommit: 'new-commit',
    baselineRevisionId: sourceId
  } as ProjectOverview['sourceWorkspace'])
  expect(await screen.findByText('修复运行 run-1')).toHaveAttribute('data-inline', 'true')
})

it('loads one shared first page only when the repair panel is visible', async () => {
  api.runs.mockResolvedValue({ items: [makeMigrationRun()], total: 1, page: 0, pageSize: 20 })
  const page = render(false)
  const refresh = () =>
    act(() =>
      page.queryClient.invalidateQueries({ queryKey: projectQueryKeys.aiMigrations(projectId) })
    )

  await refresh()
  expect(api.runs).not.toHaveBeenCalled()
  page.show(true)
  await waitFor(() =>
    expect(screen.getByLabelText('当前路由')).toHaveTextContent(`REPLACE ${progressPath}`)
  )
  expect(api.runs).toHaveBeenCalledTimes(1)
  await refresh()
  expect(api.runs).toHaveBeenCalledTimes(2)

  page.show(false)
  await refresh()
  expect(api.runs).toHaveBeenCalledTimes(2)
})

it.each(['PENDING', 'QUEUED', 'RUNNING'] as const)(
  'opens migration progress for %s',
  async (status) => {
    api.runs.mockResolvedValue({
      items: [
        makeMigrationRun({ status }),
        makeMigrationRun({ id: 'old-run', status: 'SUCCEEDED' })
      ],
      total: 2,
      page: 0,
      pageSize: 20
    })
    const { onOpenRun } = render()
    await waitFor(() =>
      expect(screen.getByLabelText('当前路由')).toHaveTextContent(`REPLACE ${progressPath}`)
    )
    expect(screen.queryByRole('button', { name: '查看进度' })).not.toBeInTheDocument()
    expect(screen.queryByRole('region', { name: '最近一次成功修复' })).not.toBeInTheDocument()
    expect(onOpenRun).not.toHaveBeenCalled()
    expect(api.create).not.toHaveBeenCalled()
  }
)

it('keeps an explicitly opened history on the history route while a migration is running', async () => {
  api.runs.mockResolvedValue({ items: [makeMigrationRun()], total: 1, page: 0, pageSize: 20 })
  render(true, undefined, true)
  expect(await screen.findByRole('link', { name: '查看进度' })).toHaveAttribute(
    'href',
    progressPath
  )
  expect(screen.getByLabelText('当前路由')).toHaveTextContent(`POP ${entryPath}?view=history`)
})

it('distinguishes an unreadable model binding from history failure and retries only the history', async () => {
  api.assignments.mockRejectedValue(new Error('model service unavailable'))
  api.runs
    .mockRejectedValueOnce(new Error('migration history unavailable'))
    .mockResolvedValue({ items: [], total: 0, page: 0, pageSize: 20 })
  const page = render()

  const bindings = screen.getByRole('region', { name: '执行配置' })
  expect(await within(bindings).findAllByText('读取失败')).toHaveLength(2)
  expect(within(bindings).queryByText('未绑定')).not.toBeInTheDocument()
  expect(await screen.findByText('无法读取迁移模型和 Agent 配置，请刷新后重试。')).toBeVisible()
  expect(screen.getByRole('button', { name: '发起迁移' })).toBeDisabled()

  page.openHistory()
  const history = screen.getByRole('region', { name: '迁移运行历史' })
  expect(await within(history).findByText('迁移运行记录读取失败。')).toBeVisible()
  await userEvent.click(within(history).getByRole('button', { name: /^重\s*试$/ }))
  expect(await within(history).findByText('还没有发起过 AI 迁移')).toBeVisible()
  expect(api.runs).toHaveBeenCalledTimes(2)
  expect(api.assignments).toHaveBeenCalledTimes(1)
  expect(api.assignments).toHaveBeenCalledWith(
    expect.objectContaining({ suppressErrorToast: true })
  )
})

it('does not poll the list while a migration is running', async () => {
  vi.useFakeTimers()
  api.runs.mockResolvedValue({ items: [makeMigrationRun()], total: 1, page: 0, pageSize: 20 })
  const page = render()
  try {
    await act(() => vi.advanceTimersByTimeAsync(1))
    expect(screen.getByLabelText('当前路由')).toHaveTextContent(`REPLACE ${progressPath}`)
    await act(() => vi.advanceTimersByTimeAsync(30_000))
    expect(api.runs).toHaveBeenCalledTimes(1)
  } finally {
    page.unmount()
    page.queryClient.clear()
    vi.useRealTimers()
  }
})

it('keeps the most recent result for this source available without blocking a new migration', async () => {
  api.runs.mockResolvedValue({
    items: [
      makeMigrationRun({ id: 'other', sourceRevisionId: 'old' }),
      makeMigrationRun({ id: 'completed', status: 'SUCCEEDED', scanRunId: null })
    ],
    total: 2,
    page: 0,
    pageSize: 20
  })
  const page = render()
  await waitFor(() => expect(screen.getByRole('button', { name: '发起迁移' })).toBeEnabled())
  expect(screen.queryByRole('region', { name: '迁移运行历史' })).not.toBeInTheDocument()
  page.openHistory()
  const summary = await screen.findByText('当前源码最近运行')
  const history = screen.getByRole('region', { name: '迁移运行历史' })
  expect(within(history).queryByText(/scan-1|关联扫描/)).not.toBeInTheDocument()
  expect(screen.getAllByRole('link', { name: '查看结果' })).toHaveLength(1)
  expect(within(summary.closest('li')!).getByTitle('completed')).toBeVisible()
  expect(within(summary.closest('li')!).getByText(/发布状态未知/)).toBeVisible()
  expect(within(summary.closest('li')!).getByRole('link', { name: '查看结果' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/manual/runs/completed'
  )
  expect(screen.queryByRole('button', { name: '发起迁移' })).not.toBeInTheDocument()
})

it('opens the run from the task resource and locks repeated submissions', async () => {
  let resolve!: (value: unknown) => void
  api.create.mockReturnValue(
    new Promise((complete) => {
      resolve = complete
    })
  )
  const { onOpenRun } = render()
  const start = screen.getByRole('button', { name: '发起迁移' })
  await waitFor(() => expect(start).toBeEnabled())
  await userEvent.dblClick(start)
  expect(api.create).toHaveBeenCalledExactlyOnceWith(projectId)
  resolve({ id: 'task-1', projectId, resource: { type: 'ai_migration_run', id: 'run-1' } })
  await waitFor(() => expect(onOpenRun).toHaveBeenCalledExactlyOnceWith('run-1'))
})

it('recovers a created run by task ID when the resource is missing', async () => {
  api.create.mockImplementation(async () => {
    api.runs.mockResolvedValue({ items: [makeMigrationRun()], total: 1, page: 0, pageSize: 20 })
    return { id: 'task-1', projectId, resource: {} }
  })
  const { onOpenRun } = render()
  const start = screen.getByRole('button', { name: '发起迁移' })
  await waitFor(() => expect(start).toBeEnabled())
  await userEvent.click(start)
  await waitFor(() => expect(onOpenRun).toHaveBeenCalledWith('run-1'))
})

it('checks an active run past other versions and retains older results in the history', async () => {
  const failed = makeMigrationRun({ id: 'failed', status: 'FAILED' })
  const success = makeMigrationRun({ id: 'success', status: 'SUCCEEDED' })
  api.runs.mockImplementation(async (_, page) =>
    page === 0
      ? { items: [failed, success], total: 21, page, pageSize: 20 }
      : { items: [makeMigrationRun()], total: 21, page, pageSize: 20 }
  )
  const { openHistory } = render()
  await waitFor(() =>
    expect(screen.getByLabelText('当前路由')).toHaveTextContent(`REPLACE ${progressPath}`)
  )
  openHistory()
  expect(await screen.findByRole('link', { name: '查看结果' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/manual/runs/success'
  )
})

it('opens and refreshes without querying KB scans and explains service-side lack of projectable entries', async () => {
  api.create.mockRejectedValue(
    Object.assign(new AxiosError(), {
      response: { status: 400, data: { error: { code: 'AI_MIGRATION_NO_ENTRIES' } } }
    })
  )
  render()
  const start = screen.getByRole('button', { name: '发起迁移' })
  await waitFor(() => expect(start).toBeEnabled())
  expect(screen.queryByText('知识库扫描')).not.toBeInTheDocument()
  expect(api.scans).not.toHaveBeenCalled()
  await userEvent.click(screen.getByRole('button', { name: /^刷\s*新$/ }))
  await waitFor(() => expect(api.report).toHaveBeenCalledTimes(2))
  await waitFor(() => expect(start).toBeEnabled())
  expect(api.scans).not.toHaveBeenCalled()
  await userEvent.click(start)
  expect(await screen.findByText('当前评估报告没有可迁移条目。')).toBeInTheDocument()
})

it('requires a current report and does not require a confirmed fix list', async () => {
  api.report.mockResolvedValueOnce({ currentReport: null })
  render()
  expect(await screen.findByText('当前源码尚未生成评估报告')).toBeVisible()
  expect(screen.queryByText('评估报告')).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: '查看报告' })).not.toBeInTheDocument()
  expect(screen.getByRole('button', { name: '发起迁移' })).toBeDisabled()
  await userEvent.click(screen.getByRole('button', { name: /^刷\s*新$/ }))
  await waitFor(() => expect(screen.getByRole('button', { name: '发起迁移' })).toBeEnabled())
  expect(screen.getByRole('link', { name: '查看报告' })).toHaveAttribute(
    'href',
    '/projects/project-1/workflow/report?reportId=report-1'
  )
})

it.each([
  ['AI_MIGRATION_REPORT_STALE', 3, '评估报告已过期，请重新生成后发起迁移。'],
  ['AI_MIGRATION_NO_ENTRIES', 0, '当前评估报告没有可迁移条目。']
] as const)('rejects unavailable report input %#', async (reasonCode, selectedCount, message) => {
  api.readiness.mockResolvedValue(migrationReadiness(reasonCode, selectedCount, 0))
  render()
  expect(await screen.findByText(message)).toBeVisible()
  expect(screen.getByRole('button', { name: '发起迁移' })).toBeDisabled()
  expect(api.create).not.toHaveBeenCalled()
})

it('shows why a previous report cannot be used when the current context is stale', async () => {
  api.report.mockResolvedValue({ currentReport: null, freshness: 'STALE' })
  render()
  expect(await screen.findByText('评估报告已过期，请重新生成后发起迁移。')).toBeVisible()
  expect(screen.getByRole('button', { name: '发起迁移' })).toBeDisabled()
  expect(api.create).not.toHaveBeenCalled()
})

it('starts from report fix items without a confirmed list after readiness allows it', async () => {
  api.report.mockResolvedValue({
    currentReport: { reportId: 'report-1', sourceRevisionId: sourceId, draftVersion: 1 },
    currentFixList: { available: false }
  })
  api.readiness.mockResolvedValueOnce(migrationReadiness('AI_MIGRATION_NO_ENTRIES', 8, 0))
  api.create.mockResolvedValue({
    id: 'task-1',
    projectId,
    resource: { type: 'ai_migration_run', id: 'run-1' }
  })
  render()
  expect(await screen.findByText(/8 条已在报告中排除/)).toBeVisible()
  const start = screen.getByRole('button', { name: '发起迁移' })
  expect(start).toBeDisabled()
  expect(api.create).not.toHaveBeenCalled()
  expect(api.readiness).toHaveBeenCalledWith(projectId, 'ai-migration')
  await userEvent.click(screen.getByRole('button', { name: /^刷\s*新$/ }))
  await waitFor(() => expect(start).toBeEnabled())
  await userEvent.click(start)
  expect(api.create).toHaveBeenCalledExactlyOnceWith(projectId)
})

it('links to account model configuration when the chosen protocol differs', async () => {
  api.assignments.mockResolvedValue([
    {
      stage: 'AI_MIGRATION',
      modelProfile: createModelProfile({ wireApi: 'RESPONSES' }),
      agentRuntime: createAgentRuntime()
    }
  ])
  render()
  expect(await screen.findByRole('link', { name: '前往模型配置' })).toHaveAttribute(
    'href',
    '/settings/models'
  )
  expect(screen.queryByRole('button', { name: '发起迁移' })).not.toBeInTheDocument()
})

it('prioritizes the runnable count and omits an empty exception count', async () => {
  api.readiness.mockResolvedValue(migrationReadiness('REPORT_READY', 8, 8))
  render()

  const count = await screen.findByRole('heading', { name: '8 条可迁移' })
  expect(
    within(count.closest('[role="status"]')!).getByRole('button', { name: '发起迁移' })
  ).toBeEnabled()
  expect(screen.queryByText(/已在报告中排除/)).not.toBeInTheDocument()
  const rail = within(screen.getByRole('complementary', { name: '迁移流程' }))
  const inputs = rail.getByRole('button', { name: '迁移输入' })
  const configuration = rail.getByRole('button', { name: '执行配置' })
  expect(inputs).toHaveAttribute('aria-expanded', 'true')
  expect(configuration).toHaveAttribute('aria-expanded', 'true')
  await userEvent.click(configuration)
  expect(rail.getByText('迁移模型')).not.toBeVisible()
  expect(rail.getByText('分析基线')).toBeVisible()
  expect(rail.getByRole('link', { name: '查看报告' })).toBeVisible()
  expect(rail.getByRole('region', { name: '执行配置' })).toHaveTextContent('迁移模型')
  expect(screen.queryByText('迁移输入与执行配置')).not.toBeInTheDocument()
  expect(screen.queryByText('还没有发起过 AI 迁移')).not.toBeInTheDocument()
})

it('allows submission when readiness reports an eligible source without item counts', async () => {
  api.readiness.mockResolvedValue({
    prerequisites: [
      {
        key: 'REPORT',
        status: 'SATISFIED',
        referenceId: null,
        reasonCode: 'REPORT_READY',
        details: { sourceCount: 1 }
      }
    ]
  })
  api.create.mockResolvedValue({
    id: 'task-1',
    projectId,
    resource: { type: 'ai_migration_run', id: 'run-1' }
  })
  const { onOpenRun } = render()
  expect(await screen.findByRole('heading', { name: '可以开始 AI 迁移' })).toBeVisible()
  expect(screen.queryByText(/条可迁移|已在报告中排除/)).not.toBeInTheDocument()
  const start = screen.getByRole('button', { name: '发起迁移' })
  await waitFor(() => expect(start).toBeEnabled())
  await userEvent.click(start)
  expect(onOpenRun).toHaveBeenCalledExactlyOnceWith('run-1')
})

it('shows upcoming capabilities in the workspace while keeping startup focused on configuration', () => {
  const page = render()
  const progress = screen.getByRole('list', { name: '迁移进度' })
  expect(within(progress).getByRole('listitem', { name: 'AI 迁移，待启动' })).toBeTruthy()
  expect(progress).toHaveTextContent('构建验证')
  expect(progress).toHaveTextContent('性能优化等待验证通过')
  expect(within(progress).queryByRole('button')).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: 'AI 构建验证' })).not.toBeInTheDocument()
  page.openHistory()
  expect(screen.queryByRole('list', { name: '迁移进度' })).not.toBeInTheDocument()
})
