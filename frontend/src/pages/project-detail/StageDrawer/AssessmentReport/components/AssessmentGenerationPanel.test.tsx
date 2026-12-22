import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import {
  createAssessmentLatest,
  createAssessmentReadiness,
  createAssessmentRun
} from '@/test/assessment-review-fixtures'
import { createEvaluationReport, createReportTask } from '@/test/evaluation-report-fixtures'
import { createAgentRuntime, createModelProfile } from '@/test/model-profile-fixtures'
import { renderWithQueryClient } from '@/test/test-utils'

import { assessmentReviewQueryKeys as keys } from '../../../assessmentReviewQueryKeys'
import AssessmentWorkspace from './AssessmentWorkspace'
import HistoricalAssessmentReport from './HistoricalAssessmentReport'

const api = vi.hoisted(() => ({
  getModelStageAssignments: vi.fn(),
  getAssessmentReadiness: vi.fn(),
  getAssessmentLatest: vi.fn(),
  getAssessmentInputPreview: vi.fn(),
  generateAssessment: vi.fn(),
  getProjectTask: vi.fn(),
  getProjectTaskLogContent: vi.fn(),
  getProjectTaskLogIncrements: vi.fn(),
  getProjectEvaluationReport: vi.fn(),
  getProjectEvaluationReports: vi.fn(),
  getAssessmentConfirmations: vi.fn()
}))
vi.mock('@/api/admin/models', () => ({ getModelStageAssignments: api.getModelStageAssignments }))
vi.mock('@/api/project/assessment-review', () => api)
vi.mock('@/api/project/build-validation', () => api)
vi.mock('@/api/project/assessment-report', () => ({
  getProjectEvaluationReport: api.getProjectEvaluationReport,
  getProjectEvaluationReports: api.getProjectEvaluationReports,
  getProjectEvaluationReportDownloadUrl: (id: string, format: string) =>
    `/api/reports/${id}/download?format=${format}`
}))

vi.mock('./AssessmentReviewBrowser', () => ({
  default: ({ readOnly, reportId }: { readOnly?: boolean; reportId: string }) => (
    <div aria-label="报告问题浏览" data-report-id={reportId} data-read-only={readOnly} />
  )
}))

const props = {
  projectId: 'p',
  live: true,
  onOpenSource: vi.fn(),
  onOpenKnowledgeBase: vi.fn(),
  onConfirmedChange: vi.fn(),
  onReportVisibleChange: vi.fn(),
  onFooterChange: vi.fn()
}
const render = () => renderWithQueryClient(<AssessmentWorkspace {...props} />)
function increment(content: string) {
  return {
    latestEventId: 5,
    hasMore: false,
    logs: { stdout: { content }, merged: { content }, stderr: { content: '' } }
  }
}

const trace = [
  '[STDOUT] {"type":"turn_start"}',
  '[STDOUT] {"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"检查候选项"}}',
  '[STDOUT] {"type":"tool_execution_start","toolCallId":"t","toolName":"bash","args":{"command":"ls src"}}',
  '[STDOUT] {"type":"tool_execution_end","toolCallId":"t","result":{"content":[{"type":"text","text":"example.c"}]}}',
  '[STDOUT] {"type":"turn_end"}',
  ''
].join('\n')

beforeEach(() => {
  vi.clearAllMocks()
  api.getProjectTaskLogContent.mockResolvedValue({ logs: {} })
  api.getProjectTaskLogIncrements.mockResolvedValue(increment(trace))
  api.getModelStageAssignments.mockResolvedValue([])
  window.localStorage.clear()
  api.getAssessmentReadiness.mockResolvedValue(createAssessmentReadiness())
  api.getAssessmentLatest.mockResolvedValue(createAssessmentLatest())
  api.getAssessmentInputPreview.mockResolvedValue({
    items: [],
    total: 0,
    page: 1,
    pageSize: 5,
    hasMore: false
  })
  api.generateAssessment.mockResolvedValue({
    ...createReportTask(),
    id: 'task-1',
    reportId: 'report-1'
  })
  api.getProjectTask.mockResolvedValue({ ...createReportTask(), id: 'task-1', status: 'RUNNING' })
  api.getProjectEvaluationReports.mockResolvedValue({ items: [] })
  api.getProjectEvaluationReport.mockResolvedValue(
    createEvaluationReport({
      id: 'report-1',
      review: {
        ...createAssessmentRun(),
        writable: true,
        draftSummary: {
          version: 0,
          total: 0,
          toFixCount: 0,
          pendingReviewCount: 0,
          excludedCount: 0,
          manualCount: 0
        }
      }
    })
  )
})

describe('existing assessment workspace with server generation', () => {
  it.each(['current', 'historical'])(
    'renders migration and issue details with distinct keys for a %s report',
    async (view) => {
      const report = createEvaluationReport({
        id: 'report-1',
        projectId: 'p',
        artifacts: [
          {
            id: 'migration',
            artifactType: 'MIGRATION_REPORT_JSON',
            contentType: 'application/json',
            createdAt: '2026-12-01T00:00:00Z',
            sha256: 'a'.repeat(64),
            sizeBytes: 2,
            summary: {}
          }
        ]
      })
      api.getProjectEvaluationReport.mockResolvedValue(report)
      api.getAssessmentLatest.mockResolvedValue(
        createAssessmentLatest({ currentReport: createAssessmentRun() })
      )
      const errors = vi.spyOn(console, 'error')
      try {
        if (view === 'current') {
          render()
        } else {
          renderWithQueryClient(
            <HistoricalAssessmentReport projectId="p" reportId={report.id} active />
          )
        }
        expect(await screen.findByText('报告引用的迁移运行')).toBeVisible()
        expect(screen.getByLabelText('报告问题浏览')).toHaveAttribute('data-report-id', report.id)
        expect(errors.mock.calls.map(([message]) => message)).not.toContainEqual(
          expect.stringContaining('two children with the same key')
        )
      } finally {
        errors.mockRestore()
      }
    }
  )

  it('ignores local generated flags and renders actual zero-candidate eligibility', async () => {
    window.localStorage.setItem('rvport:assessment-workspace-generated:p', 'true')
    render()
    const generate = await screen.findByRole('button', { name: '生成评估报告' })
    await waitFor(() => expect(generate).toBeEnabled())
    expect(screen.getByText('已完成 · 0 项候选')).toBeInTheDocument()
    expect(screen.queryByText('已完成 · 6 项发现')).not.toBeInTheDocument()
    await userEvent.click(generate)
    expect(await screen.findByText('正在生成评估报告')).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: '运行流程' })).toBeVisible()
    expect(
      screen.getByRole('heading', { name: '正在生成评估报告' }).closest('header')
    ).toContainElement(screen.getByText('本次生成方式'))
    expect(
      screen
        .getByText('本次生成方式')
        .compareDocumentPosition(screen.getByRole('log', { name: '执行过程' })) &
        Node.DOCUMENT_POSITION_FOLLOWING
    ).toBeTruthy()
    expect(screen.getByText('分析基线')).toBeInTheDocument()
    expect(screen.queryByRole('radio')).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: '修改配置' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '生成评估报告' })).not.toBeInTheDocument()
    expect(api.getProjectTaskLogIncrements).not.toHaveBeenCalled()
    expect(api.generateAssessment.mock.calls[0][1].mode).toBe('STANDARD')
    expect(props.onConfirmedChange).toHaveBeenCalledWith(false)
    expect(props.onReportVisibleChange).toHaveBeenLastCalledWith(false)
  })

  it('hides old candidates while a commit is pending, then waits for analysis on the confirmed baseline', async () => {
    const ready = createAssessmentReadiness()
    const workspace = {
      state: 'READY',
      workspaceVersion: 2,
      initialCommit: 'old',
      baselineCommit: 'new',
      headCommit: 'new',
      baselineRevisionId: 'source-2',
      headRevisionId: 'source-2',
      pendingCommitCount: 0,
      canConfirmBaseline: false,
      canStartAnalysis: true,
      canGenerateReport: true,
      reason: null,
      analysisChain: null
    } as const
    api.getAssessmentReadiness.mockResolvedValue({
      ...ready,
      sourceBaseline: { status: 'UNAVAILABLE', reasonCode: 'SOURCE_BASELINE_PENDING' }
    })
    const previousReport = createEvaluationReport({
      projectId: 'p',
      id: 'previous-report',
      sourceRevisionId: 'source-1',
      review: { ...createAssessmentRun({ reportId: 'previous-report' }), writable: false }
    })
    api.getProjectEvaluationReport.mockResolvedValueOnce(previousReport)
    api.getProjectEvaluationReports.mockResolvedValue({ items: [previousReport] })
    api.getAssessmentConfirmations.mockResolvedValue({ items: [], total: 0 })
    const { queryClient } = render()
    expect(await screen.findByText('有新提交待确认')).toBeInTheDocument()
    const previous = await screen.findByRole('button', { name: '最近一次成功评估' })
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('region', { name: '历史报告只读详情' })).not.toBeInTheDocument()
    await userEvent.click(previous)
    const fullReport = await screen.findByRole('region', { name: '历史报告只读详情' })
    expect(within(fullReport).getByLabelText('报告问题浏览')).toHaveAttribute(
      'data-read-only',
      'true'
    )
    expect(within(fullReport).getByLabelText('报告问题浏览')).toHaveAttribute(
      'data-report-id',
      'previous-report'
    )
    expect(within(fullReport).getByRole('heading', { name: '评估报告' })).toBeVisible()
    expect(within(fullReport).getByText('只读')).toBeVisible()
    expect(within(fullReport).getByRole('link', { name: '下载 HTML' })).toHaveAttribute(
      'href',
      '/api/reports/previous-report/download?format=HTML'
    )
    const confirmations = within(fullReport).getByRole('button', { name: '确认记录' })
    expect(confirmations).toHaveAttribute('aria-expanded', 'false')
    expect(api.getAssessmentConfirmations).not.toHaveBeenCalled()
    await userEvent.click(confirmations)
    expect(confirmations).toHaveAttribute('aria-expanded', 'true')
    expect(await within(fullReport).findByText('暂无确认记录，草稿尚未确认。')).toBeVisible()
    expect(within(fullReport).getByLabelText('报告问题浏览')).toBeVisible()
    expect(screen.queryByRole('button', { name: '查看评估报告' })).not.toBeInTheDocument()
    expect(screen.queryByText('已完成 · 0 项候选')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '生成评估报告' })).not.toBeInTheDocument()
    expect(api.getAssessmentInputPreview).not.toHaveBeenCalled()
    await userEvent.click(previous)
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByRole('region', { name: '历史报告只读详情' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '前往源码管理' }))
    expect(props.onOpenSource).toHaveBeenCalledOnce()

    const confirmed = {
      ...ready,
      sourceRevisionId: 'source-2',
      sourceBaseline: { status: 'SATISFIED', reasonCode: null },
      sourceWorkspace: workspace
    }
    api.getAssessmentReadiness.mockResolvedValue({
      ...confirmed,
      canGenerateStandard: false,
      sources: ready.sources.map((source) => ({ ...source, available: false }))
    })
    await act(() => queryClient.invalidateQueries({ queryKey: keys.project('p') }))
    expect(await screen.findByText('等待新基线的分析结果')).toBeInTheDocument()
    expect(screen.queryByRole('region', { name: '历史报告只读详情' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '前往知识库扫描' }))
    expect(props.onOpenKnowledgeBase).toHaveBeenCalledOnce()

    api.getAssessmentReadiness.mockResolvedValue(confirmed)
    await act(() => queryClient.invalidateQueries({ queryKey: keys.project('p') }))
    expect(await screen.findByRole('button', { name: '生成评估报告' })).toBeEnabled()
    expect(screen.queryByRole('region', { name: '历史报告只读详情' })).not.toBeInTheDocument()
    expect(api.getAssessmentInputPreview).toHaveBeenLastCalledWith('p', {
      sourceRevisionId: 'source-2',
      pageSize: 5
    })
    const latestGeneration = createAssessmentRun({
      taskId: 'new-baseline-task',
      mode: 'AI_ENHANCED',
      sourceRevisionId: 'source-2',
      status: 'RUNNING'
    })
    api.getProjectTask.mockResolvedValue({
      ...createReportTask(),
      id: latestGeneration.taskId,
      status: 'RUNNING'
    })
    act(() =>
      queryClient.setQueryData(keys.latest('p'), createAssessmentLatest({ latestGeneration }))
    )
    expect(await screen.findByText('正在生成评估报告')).toBeVisible()
    expect(screen.getByText('AI 增强报告')).toBeVisible()
    const command = await screen.findByRole('button', { name: /执行命令.*ls src/ })
    expect(screen.getByText('检查候选项')).toBeVisible()
    expect(screen.queryByText('example.c')).not.toBeInTheDocument()
    await userEvent.click(command)
    expect(await screen.findByText('example.c')).toBeVisible()
    expect(api.getProjectTaskLogIncrements).toHaveBeenCalledWith('new-baseline-task', {
      afterEventId: 0,
      limit: 500
    })
    expect(api.getProjectTaskLogContent).not.toHaveBeenCalled()
    expect(screen.getByRole('link', { name: '查看日志' })).toHaveAttribute(
      'href',
      '/projects/p/tasks/new-baseline-task/logs'
    )
    expect(screen.queryByRole('region', { name: '历史报告只读详情' })).not.toBeInTheDocument()
  })

  it('explains unavailable analysis and keeps zero candidates distinct from missing prerequisites', async () => {
    const ready = createAssessmentReadiness()
    api.getAssessmentReadiness.mockResolvedValue(
      createAssessmentReadiness({
        canGenerate: false,
        canGenerateStandard: false,
        sources: ready.sources.map((source) => ({ ...source, available: false, runId: null }))
      })
    )
    const { queryClient } = render()
    expect(await screen.findByText('当前基线暂无可用分析结果')).toBeInTheDocument()
    expect(screen.getByText('完成任一项分析后即可生成报告。')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '前往知识库扫描' })).toBeEnabled()
    expect(screen.queryByRole('button', { name: '生成评估报告' })).not.toBeInTheDocument()
    expect(screen.queryByText(/本次候选共 0 项/)).not.toBeInTheDocument()
    api.getAssessmentReadiness.mockResolvedValue(ready)
    await act(() => queryClient.invalidateQueries({ queryKey: keys.project('p') }))
    await waitFor(() => expect(screen.getByRole('button', { name: '生成评估报告' })).toBeEnabled())
    expect(screen.getByText('可以生成评估报告')).toBeInTheDocument()
    expect(await screen.findByText('本次候选共 0 项，可生成当前版本报告。')).toBeInTheDocument()
  })

  it.each([false, true])('omits AI migration from analysis readiness (%s)', async (available) => {
    const [scan] = createAssessmentReadiness().sources
    api.getAssessmentReadiness.mockResolvedValue(
      createAssessmentReadiness({
        sources: [
          { ...scan, candidateCount: 64 },
          { ...scan, type: 'DEPENDENCY_RESULT', available: false, runId: null },
          { ...scan, type: 'FLOATING_POINT_FINDING', available: false, runId: null },
          { ...scan, type: 'MEMORY_ORDER_FINDING', available: false, runId: null },
          { ...scan, type: 'AI_MIGRATION_RESULT', available, runId: available ? 'migration' : null }
        ]
      })
    )
    render()
    const analysis = within(await screen.findByRole('region', { name: '本次可用的分析结果' }))
    expect(analysis.getByText('已有 1 项可用')).toBeVisible()
    expect(analysis.getAllByRole('listitem')).toHaveLength(4)
    expect(analysis.queryByText('AI 迁移结果')).not.toBeInTheDocument()
    expect(
      analysis.getByText('已完成 · 64 项候选').querySelector('[data-icon="check-circle"]')
    ).toBeVisible()
    for (const missing of analysis.getAllByText('未就绪')) {
      expect(missing.querySelector('[data-icon="minus-circle"]')).toBeVisible()
    }
    expect(screen.getByRole('button', { name: '生成评估报告' })).toBeEnabled()
  })

  it('blocks AI using personal readiness and links to the real personal binding', async () => {
    render()
    await screen.findByRole('button', { name: '生成评估报告' })
    await userEvent.click(screen.getByRole('radio', { name: 'AI 增强报告' }))
    expect(screen.getByText('请配置个人报告复核模型')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '生成评估报告' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: '立即配置' })).toHaveAttribute(
      'href',
      '/settings/models#REPORT_AI_REVIEW-title'
    )
    await userEvent.click(screen.getByRole('button', { name: '切换普通报告' }))
    expect(screen.getByRole('button', { name: '生成评估报告' })).toBeEnabled()
  })

  it('shows the bound model and Agent with an edit link', async () => {
    api.getAssessmentReadiness.mockResolvedValue(
      createAssessmentReadiness({
        canGenerateAi: true,
        recommendedMode: 'AI_ENHANCED',
        aiBlockers: []
      })
    )
    api.getModelStageAssignments.mockResolvedValue([
      {
        stage: 'REPORT_AI_REVIEW',
        modelProfileId: 'profile-1',
        agentRuntimeId: 'runtime-1',
        modelProfile: createModelProfile({ name: '评估模型', model: 'review-model' }),
        agentRuntime: createAgentRuntime({ name: '评估 Agent' })
      }
    ])
    render()
    expect(await screen.findByText('模型：评估模型（review-model）')).toBeInTheDocument()
    expect(screen.getByText('Agent：评估 Agent')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '修改配置' })).toBeInTheDocument()
    expect(screen.queryByRole('link', { name: '立即配置' })).not.toBeInTheDocument()
  })

  it('keeps a successful report and downloads visible after a later failed generation', async () => {
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({
        currentReport: createAssessmentRun(),
        latestGeneration: createAssessmentRun({ taskId: 'failed', status: 'FAILED' })
      })
    )
    api.getProjectTask.mockResolvedValue({
      ...createReportTask(),
      id: 'failed',
      status: 'FAILED',
      errorMessage: '模型服务不可用'
    })
    render()
    expect(await screen.findByRole('heading', { name: '报告与问题清单' })).toBeInTheDocument()
    expect(await screen.findByText('模型服务不可用')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '生成日志' })).toHaveAttribute(
      'href',
      '/projects/p/tasks/task-1/logs'
    )
    expect(screen.getByRole('link', { name: '查看日志' })).toHaveAttribute(
      'href',
      '/projects/p/tasks/failed/logs'
    )
    const download = await screen.findByRole('link', { name: '下载 JSON' })
    expect(download).toHaveAttribute('href', '/api/reports/report-1/download?format=JSON')
    expect(screen.getByLabelText('报告操作')).toContainElement(download)
    expect(screen.getByLabelText('报告操作')).toContainElement(
      screen.getByRole('link', { name: '下载 HTML' })
    )
    expect(screen.getByLabelText('报告问题浏览')).toHaveAttribute('data-read-only', 'false')
    await userEvent.click(
      within(screen.getByLabelText('报告操作')).getByRole('button', { name: '重新生成报告' })
    )
    expect(await screen.findByRole('dialog', { name: '重新生成评估报告' })).toBeInTheDocument()
    expect(screen.queryByText('报告 #R-2026-1112')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '确认无需修复' })).not.toBeInTheDocument()
    expect(screen.queryByText('clang')).not.toBeInTheDocument()
  })

  it('opens regeneration from migration without submitting a report automatically', async () => {
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({ currentReport: createAssessmentRun() })
    )
    renderWithQueryClient(
      <ConfigProvider theme={{ token: { motion: false } }}>
        <AssessmentWorkspace {...props} regenerateOnOpen />
      </ConfigProvider>
    )
    await waitFor(() =>
      expect(screen.getByRole('dialog', { name: '重新生成评估报告' })).toBeVisible()
    )
    expect(api.generateAssessment).not.toHaveBeenCalled()
  })

  it('shows progress through regeneration and waits for the new report before showing results', async () => {
    const task = {
      ...createReportTask(),
      id: 'new-task',
      status: 'RUNNING',
      message: '读取分析输入'
    }
    const currentReport = createAssessmentRun()
    const latestGeneration = createAssessmentRun({
      reportId: 'report-2',
      taskId: task.id,
      status: 'RUNNING',
      generationSequence: 2
    })
    api.getProjectTask.mockResolvedValue(task)
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({ freshness: 'CURRENT', currentReport, latestGeneration })
    )
    api.getProjectEvaluationReport.mockImplementation(async (id: string) =>
      createEvaluationReport({ id })
    )
    const { queryClient } = render()
    expect(await screen.findByText('正在重新生成评估报告')).toBeVisible()
    expect(props.onReportVisibleChange).toHaveBeenLastCalledWith(false)
    expect(await screen.findByText('读取分析输入')).toBeVisible()
    expect(screen.queryByLabelText('报告操作')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重新生成报告' })).not.toBeInTheDocument()
    expect(screen.queryByLabelText('报告问题浏览')).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: '下载 JSON' })).not.toBeInTheDocument()

    act(() => queryClient.setQueryData(keys.task(task.id), { ...task, status: 'SUCCEEDED' }))
    expect(await screen.findByText('正在载入新报告')).toBeVisible()
    expect(screen.queryByLabelText('报告问题浏览')).not.toBeInTheDocument()

    const newReport = { ...latestGeneration, status: 'SUCCEEDED' as const }
    const latest = createAssessmentLatest({
      freshness: 'CURRENT',
      currentReport: newReport,
      latestGeneration: newReport
    })
    api.getAssessmentLatest.mockResolvedValue(latest)
    act(() => queryClient.setQueryData(keys.latest('p'), latest))
    expect(await screen.findByRole('heading', { name: '报告与问题清单' })).toBeVisible()
    const browser = await screen.findByLabelText('报告问题浏览')
    expect(browser).toHaveAttribute('data-report-id', 'report-2')
    expect(browser).toHaveAttribute('data-read-only', 'false')
    expect(screen.queryByText('正在载入新报告')).not.toBeInTheDocument()
    const header = within(screen.getByLabelText('报告操作'))
    expect(header.getByRole('link', { name: '下载 JSON' })).toHaveAttribute(
      'href',
      '/api/reports/report-2/download?format=JSON'
    )
  })

  it('explains an unavailable AI runtime and keeps standard generation available', async () => {
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({ latestGeneration: createAssessmentRun({ status: 'FAILED' }) })
    )
    api.getProjectTask.mockResolvedValue({
      ...createReportTask(),
      id: 'task-1',
      status: 'FAILED',
      errorMessage: 'REPORT_AI_SANDBOX_UNAVAILABLE'
    })
    render()
    expect(
      await screen.findByText(
        '当前运行环境无法执行 AI 复核，可选择普通报告，或联系管理员检查运行环境。'
      )
    ).toBeInTheDocument()
    await waitFor(() => expect(screen.getByRole('button', { name: '生成评估报告' })).toBeEnabled())
    expect(screen.queryByText('REPORT_AI_SANDBOX_UNAVAILABLE')).not.toBeInTheDocument()
  })

  it.each(['REPORT_AI_REVIEW_INPUT_TOO_LARGE', '   '])(
    'offers the standard report for an AI resource limit without submitting automatically (%j)',
    async (errorMessage) => {
      api.getAssessmentLatest.mockResolvedValue(
        createAssessmentLatest({
          latestGeneration: createAssessmentRun({ status: 'FAILED', mode: 'AI_ENHANCED' })
        })
      )
      api.getProjectTask.mockResolvedValue({
        ...createReportTask(),
        id: 'task-1',
        status: 'FAILED',
        errorCode: 'TASK_HANDLER_FAILED',
        errorMessage,
        message: 'REPORT_AI_REVIEW_INPUT_TOO_LARGE'
      })
      render()
      const failure = within(await screen.findByRole('alert'))
      expect(failure.getByText('最近一次报告生成未成功')).toBeInTheDocument()
      expect(
        await failure.findByText(
          'AI 复核输入超出处理上限。可切换到普通报告，或联系管理员检查 AI 复核输入限制。'
        )
      ).toBeInTheDocument()
      expect(screen.queryByRole('button', { name: /刷新生成/ })).not.toBeInTheDocument()
      expect(screen.queryByText('REPORT_AI_REVIEW_INPUT_TOO_LARGE')).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: '生成评估报告' })).not.toBeInTheDocument()
      await userEvent.click(failure.getByRole('button', { name: '切换普通报告' }))
      expect(screen.getByRole('radio', { name: '普通报告' })).toBeChecked()
      const generate = screen.getByRole('button', { name: '生成评估报告' })
      expect(generate).toBeEnabled()
      expect(api.generateAssessment).not.toHaveBeenCalled()
    }
  )

  it('explains a timeout while preserving the previous successful report', async () => {
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({
        currentReport: createAssessmentRun(),
        latestGeneration: createAssessmentRun({ taskId: 'timeout-task', status: 'FAILED' })
      })
    )
    api.getProjectTask.mockResolvedValue({
      ...createReportTask(),
      id: 'timeout-task',
      status: 'FAILED',
      errorMessage: 'REPORT_AI_TIMEOUT'
    })
    render()
    expect(
      await screen.findByText('AI 复核超时，请检查模型连接后重试，或选择普通报告。')
    ).toBeInTheDocument()
    expect(screen.getByText('上一份成功报告仍可查看和下载。')).toBeInTheDocument()
    expect(screen.queryByText('REPORT_AI_TIMEOUT')).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: '下载 JSON' })).toHaveAttribute(
      'href',
      '/api/reports/report-1/download?format=JSON'
    )
  })

  it('shows a recoverable error for malformed readiness instead of mapping undefined', async () => {
    api.getAssessmentReadiness.mockResolvedValue({ canGenerateStandard: true })
    render()
    expect(await screen.findByText('报告生成条件读取失败，请重新加载。')).toBeInTheDocument()
    api.getAssessmentReadiness.mockResolvedValue(createAssessmentReadiness())
    await userEvent.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByRole('button', { name: '生成评估报告' })).toBeInTheDocument()
  })
})
describe('enhancement summary on generation panel', () => {
  it('shows enhancement suggestion counts on completed AI-enhanced run', async () => {
    api.getAssessmentLatest.mockResolvedValue(
      createAssessmentLatest({
        currentReport: createAssessmentRun({
          mode: 'AI_ENHANCED',
          status: 'SUCCEEDED',
          enhancementSummary: {
            section: 'AI 增强',
            counts: { KEEP: 2, REMOVE: 2, ADJUST: 5 },
            removed: []
          }
        })
      })
    )
    render()
    expect(await screen.findByText('AI 建议 · 保留 2 · 排除 2 · 调整 5')).toBeInTheDocument()
    const log = screen.getByRole('link', { name: '生成日志' })
    expect(log).toHaveAttribute('target', '_blank')
    expect(log).toHaveAttribute('href', '/projects/p/tasks/task-1/logs')
  })

  it.each(['current', 'history'])(
    'lazily replays partial %s AI execution records',
    async (view) => {
      const run = createAssessmentRun({ mode: 'AI_ENHANCED', taskId: 'ai-task' })
      api.getAssessmentLatest.mockResolvedValue(createAssessmentLatest({ currentReport: run }))
      api.getProjectTask.mockResolvedValue({
        ...createReportTask(),
        id: run.taskId,
        status: 'SUCCEEDED'
      })
      api.getProjectTaskLogIncrements.mockResolvedValue(
        increment(trace + '[STDOUT] {"type":…[truncated 400 chars]')
      )
      if (view === 'current') render()
      else {
        api.getProjectEvaluationReport.mockResolvedValue(
          createEvaluationReport({
            id: 'old',
            projectId: 'p',
            useAiEnhancement: true,
            taskId: run.taskId
          })
        )
        renderWithQueryClient(<HistoricalAssessmentReport projectId="p" reportId="old" active />)
      }
      const toggle = await screen.findByRole('button', { name: '执行记录' })
      expect(api.getProjectTaskLogContent).not.toHaveBeenCalled()
      expect(api.getProjectTaskLogIncrements).not.toHaveBeenCalled()
      await userEvent.click(toggle)
      expect(await screen.findByText('检查候选项')).toBeVisible()
      expect(screen.getByText(/部分执行记录不完整/)).toBeVisible()
      expect(screen.getByText('任务已完成')).toBeVisible()
      expect(screen.queryByText(/truncated/)).not.toBeInTheDocument()
      expect(api.getProjectTaskLogContent.mock.calls[0][0]).toBe(run.taskId)
      expect(api.getProjectTaskLogIncrements.mock.calls[0][0]).toBe(run.taskId)
      await userEvent.click(toggle)
      expect(screen.queryByText('检查候选项')).not.toBeInTheDocument()
    }
  )

  it.each(['STANDARD', 'AI_ENHANCED'] as const)(
    'uses only stages when %s required no AI review',
    async (mode) => {
      api.getAssessmentLatest.mockResolvedValue(
        createAssessmentLatest({
          currentReport: createAssessmentRun({
            mode,
            aiSummary: mode === 'STANDARD' ? {} : { execution: 'NOT_REQUIRED' }
          })
        })
      )
      render()
      await screen.findByText(mode === 'STANDARD' ? '普通报告已生成' : 'AI 增强报告已生成')
      await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
      expect(await screen.findByText(/暂无阶段进度记录/)).toBeVisible()
      expect(api.getProjectTaskLogIncrements).not.toHaveBeenCalled()
      expect(api.getProjectTaskLogContent).not.toHaveBeenCalled()
      expect(screen.queryByText(/AI 建议 ·/)).not.toBeInTheDocument()
    }
  )
})
