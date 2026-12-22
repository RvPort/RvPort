import { act, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { getProjectTask } from '@/api/project/build-validation'
import { renderWithStrictQueryClient as renderWithQueryClient } from '@/test/strict-mode-utils'
import type { ProjectDomainLatest } from '@/types/project'
import type {
  ProjectKnowledgeBaseFinding,
  ProjectKnowledgeBaseScan
} from '@/types/project/knowledge-base'

import { projectQueryKeys } from '../../queryKeys'
import { StagePresentationContext } from '../components/StagePresentationContext'
import KnowledgeBase from '.'

vi.mock('@/api/project/build-validation', () => ({
  getProjectTask: vi.fn(async () => ({ startedAt: '2026-07-22T00:00:00Z', status: 'SUCCEEDED' }))
}))

const {
  getProjectKnowledgeBaseScans,
  getProjectKnowledgeBaseScan,
  getProjectKnowledgeBaseScanLatest,
  getProjectKnowledgeBaseScanArtifacts,
  getProjectKnowledgeBaseFindings,
  getProjectKnowledgeBaseFinding,
  getProjectKnowledgeBaseFindingCodeContext,
  getProjectStageReadiness,
  getProjectMigrationInputs,
  createProjectKnowledgeBaseScan,
  importProjectMigrationInputs,
  updateProjectMigrationInput
} = vi.hoisted(() => ({
  getProjectKnowledgeBaseScans: vi.fn(),
  getProjectKnowledgeBaseScan: vi.fn(),
  getProjectKnowledgeBaseScanLatest: vi.fn(),
  getProjectKnowledgeBaseScanArtifacts: vi.fn(),
  getProjectKnowledgeBaseFindings: vi.fn(),
  getProjectKnowledgeBaseFinding: vi.fn(),
  getProjectKnowledgeBaseFindingCodeContext: vi.fn(),
  getProjectStageReadiness: vi.fn(),
  getProjectMigrationInputs: vi.fn(),
  createProjectKnowledgeBaseScan: vi.fn(),
  importProjectMigrationInputs: vi.fn(),
  updateProjectMigrationInput: vi.fn()
}))

vi.mock('@/api/project/knowledge-base', () => ({
  createProjectKnowledgeBaseScan,
  getProjectKnowledgeBaseFinding,
  getProjectKnowledgeBaseFindingCodeContext,
  getProjectKnowledgeBaseFindings,
  getProjectKnowledgeBaseScan,
  getProjectKnowledgeBaseScanArtifactDownloadUrl: vi.fn(),
  getProjectKnowledgeBaseScanArtifacts,
  getProjectKnowledgeBaseScanLatest,
  getProjectKnowledgeBaseScans
}))

vi.mock('@/components/MonacoEditor', () => ({ default: () => <div aria-label="源码编辑器" /> }))

vi.mock('@/api/project/workflow', () => ({ getProjectStageReadiness }))
vi.mock('@/api/project/migration-input', () => ({
  getProjectMigrationInputs,
  importProjectMigrationInputs,
  updateProjectMigrationInput
}))

vi.mock('@/components/BaseDrawer', () => ({
  default: ({
    children,
    extra,
    footer,
    size,
    title
  }: {
    children: React.ReactNode
    extra?: React.ReactNode
    footer?: React.ReactNode
    size?: string
    title: React.ReactNode
  }) => (
    <div data-drawer-width={size} data-testid="kb-drawer">
      {title}
      {extra}
      {children}
      {footer}
    </div>
  )
}))

const stage = { id: 'kb', order: 6, title: '知识库扫描', subtitle: '', status: 'done' as const }
const pendingBaselineReadiness = {
  context: { runtimeEnvironmentVersion: null, sourceRevisionId: 'source-1' },
  prerequisites: [
    {
      details: {},
      key: 'ACTIVE_SOURCE',
      reasonCode: 'ACTIVE_SOURCE_READY',
      referenceId: 'source-1',
      status: 'SATISFIED'
    },
    {
      details: {},
      key: 'SOURCE_BASELINE',
      reasonCode: 'SOURCE_BASELINE_PENDING',
      referenceId: 'source-1',
      status: 'UNAVAILABLE'
    }
  ],
  stageId: 'kb'
}
const scan: ProjectKnowledgeBaseScan = {
  id: 'scan-1',
  taskId: 'task-1',
  sourceRevisionId: 'source-1',
  kbVersion: '2026.07',
  scope: { mode: 'ALL', paths: [] },
  status: 'SUCCEEDED',
  summary: {
    diagnosticCount: 1,
    findingCount: 6,
    schemaVersion: '2.0',
    scan: {
      tool: { name: 'kb-scanner', version: '2.0.0' },
      scope: { staticAnalysisOnly: true, targetArchitecture: 'riscv64' },
      knowledgeSources: [{ id: 'llvm-x86', kind: 'compiler-derived', sha256: 'abc123' }]
    },
    diagnostics: [],
    summary: {
      files: 4,
      findings: 6,
      hints: 2,
      inactiveOrGuarded: 0,
      issues: 4,
      blocking: 4,
      portabilityGaps: 2,
      references: 0,
      readiness: 'x86_only',
      status: 'complete'
    }
  },
  startedAt: '2026-07-22T00:00:00Z',
  finishedAt: '2026-07-22T00:01:00Z'
}

const findingSummary: ProjectKnowledgeBaseFinding = {
  id: 'finding-1',
  category: 'x86_intrinsic',
  description: '被选中的源码调用了 AVX intrinsic。',
  filePath: 'src/simd.cpp',
  lineStart: 42,
  lineEnd: 42,
  ruleId: 'finding-intrinsic-call',
  severity: 'critical',
  status: 'DETECTED',
  suggestion: '改用 portable fallback',
  symbol: '_mm256_add_ps',
  title: 'AVX intrinsic 被 RISC-V 构建路径选中',
  fact: {
    kind: 'intrinsic_call',
    symbol: '_mm256_add_ps',
    matchedText: '_mm256_add_ps',
    primaryLocation: {
      file: 'src/simd.cpp',
      span: { start: { line: 42, column: 12 }, end: { line: 42, column: 25 } },
      context: {
        status: 'complete',
        lines: [{ line: 42, text: 'return _mm256_add_ps(a, b);' }],
        highlights: [{ line: 42, startColumn: 12, endColumn: 25 }]
      }
    }
  },
  conclusion: {
    title: 'AVX intrinsic 被 RISC-V 构建路径选中',
    severity: 'critical',
    confidence: 1,
    findingType: 'x86_intrinsic',
    actionable: true,
    blocking: true,
    archReachability: 'selected',
    status: 'complete',
    reason: '被选中的源码调用了 AVX intrinsic。',
    suggestion: '改用 portable fallback'
  }
}

function renderKnowledgeBase(
  latestScan: typeof scan | null = scan,
  freshness: 'CURRENT' | 'STALE' | 'EMPTY' = latestScan ? 'CURRENT' : 'EMPTY',
  presentation: 'panel' | 'drawer' = 'drawer',
  onDirtyChange?: (dirty: boolean) => void
) {
  getProjectKnowledgeBaseScanLatest.mockResolvedValue({
    context: {
      runtimeEnvironmentVersion: null,
      sourceRevisionId: latestScan?.sourceRevisionId ?? 'source-1'
    },
    execution: latestScan
      ? {
          createdAt: latestScan.startedAt,
          errorCode: null,
          errorMessage: null,
          finishedAt: latestScan.finishedAt,
          id: latestScan.id,
          message: null,
          progress: latestScan.status === 'SUCCEEDED' ? 100 : null,
          startedAt: latestScan.startedAt,
          status: latestScan.status,
          taskId: latestScan.taskId
        }
      : null,
    freshness,
    result: latestScan
  })
  getProjectKnowledgeBaseScans.mockResolvedValue({
    hasMore: false,
    items: [],
    page: 1,
    pageSize: 20,
    total: 0
  })
  getProjectKnowledgeBaseScan.mockResolvedValue(latestScan ?? undefined)
  getProjectKnowledgeBaseScanArtifacts.mockResolvedValue({
    hasMore: false,
    items: [],
    page: 1,
    pageSize: 100,
    total: 0
  })
  getProjectMigrationInputs.mockResolvedValue({
    hasMore: false,
    items: [],
    page: 1,
    pageSize: 200,
    total: 0
  })
  getProjectKnowledgeBaseFindings.mockResolvedValue({
    hasMore: false,
    items: [findingSummary],
    page: 1,
    pageSize: 20,
    total: 1
  })
  return renderWithQueryClient(
    <StagePresentationContext.Provider value={presentation}>
      <KnowledgeBase
        onStageChange={vi.fn()}
        projectId="project-1"
        stage={stage}
        visible
        onClose={vi.fn()}
        onDirtyChange={onDirtyChange}
      />
    </StagePresentationContext.Provider>
  )
}

describe('Knowledge base stage drawer', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    getProjectStageReadiness.mockResolvedValue({
      context: { runtimeEnvironmentVersion: null, sourceRevisionId: 'source-1' },
      prerequisites: [
        {
          details: {},
          key: 'ACTIVE_SOURCE',
          reasonCode: 'ACTIVE_SOURCE_READY',
          referenceId: 'source-1',
          status: 'SATISFIED'
        },
        {
          details: {},
          key: 'X86_BUILD',
          reasonCode: 'X86_BUILD_SUCCEEDED',
          referenceId: 'build-1',
          status: 'SATISFIED'
        }
      ],
      stageId: 'kb'
    })
  })

  it('renders findings from the latest backend scan run', async () => {
    renderKnowledgeBase()
    expect(await screen.findByText('src/simd.cpp')).toBeInTheDocument()
    expect(screen.getByTestId('kb-drawer')).toHaveAttribute(
      'data-drawer-width',
      'min(100vw, 1440px)'
    )
    expect(screen.queryByText('x86 构建用于增强扫描')).not.toBeInTheDocument()
    expect(screen.getByText('发现项')).toBeInTheDocument()
    expect(screen.getByText('扫描文件')).toBeInTheDocument()
    expect(screen.getByText('结果构成')).toBeInTheDocument()
    expect(screen.getByText('处理关注')).toBeInTheDocument()
    expect(screen.getByText('目标路径判断')).toBeInTheDocument()
    expect(screen.queryByText('结果属性')).not.toBeInTheDocument()
    expect(screen.getByText('问题')).toBeInTheDocument()
    expect(screen.getByText('阻塞项')).toBeInTheDocument()
    expect(screen.getByText('缺少可移植替代')).toBeInTheDocument()
    expect(screen.getByText('当前目标未选中')).toBeInTheDocument()
    expect(screen.queryByText('风险分布')).not.toBeInTheDocument()
    expect(screen.getByText('被选中的源码调用了 AVX intrinsic。')).toBeInTheDocument()
    expect(getProjectKnowledgeBaseScanLatest).toHaveBeenCalledWith('project-1')
    expect(getProjectKnowledgeBaseFindings).toHaveBeenCalledWith('scan-1', {
      filePath: undefined,
      page: 1,
      pageSize: 10,
      severity: undefined,
      status: undefined
    })
    expect(getProjectKnowledgeBaseScans).not.toHaveBeenCalled()
    expect(getProjectKnowledgeBaseScan).not.toHaveBeenCalled()
    expect(getProjectStageReadiness).toHaveBeenCalledWith('project-1', 'kb')
    expect(screen.queryByRole('button', { name: '生成 AI 建议' })).not.toBeInTheDocument()
  })

  it('distinguishes unavailable V2 metrics from a zero count', async () => {
    renderKnowledgeBase({
      ...scan,
      summary: {
        ...scan.summary,
        summary: {
          ...(scan.summary.summary as Record<string, unknown>),
          portabilityGaps: null,
          status: 'partial'
        }
      }
    })

    expect(await screen.findByTitle('当前扫描未完成此项分析')).toHaveTextContent('--')
    expect(screen.getByText('部分输入未完成，当前数据仅反映已分析范围。')).toBeInTheDocument()
  })

  it('opens report review without writing a source finding', async () => {
    renderKnowledgeBase()
    expect(await screen.findByRole('link', { name: '前往结果评估' })).toHaveAttribute(
      'href',
      '/projects/project-1/workflow/report'
    )
    expect(importProjectMigrationInputs).not.toHaveBeenCalled()
    expect(updateProjectMigrationInput).not.toHaveBeenCalled()
  }, 20_000)

  it('opens current scan information from the scan ID', async () => {
    const user = userEvent.setup()
    renderKnowledgeBase()
    getProjectKnowledgeBaseScanArtifacts.mockResolvedValueOnce({
      hasMore: false,
      items: [
        {
          artifactType: 'SCAN_RESULT_JSON',
          createdAt: '2026-07-22T00:01:00Z',
          id: 'artifact-1',
          schemaVersion: '2.0',
          sha256: 'abc123',
          sizeBytes: 2048,
          summary: {}
        }
      ],
      page: 1,
      pageSize: 100,
      total: 1
    })

    await screen.findByText('src/simd.cpp')
    await user.click(screen.getByRole('button', { name: '查看扫描信息' }))
    expect(await screen.findByText('规则与扫描器')).toBeInTheDocument()
    expect(screen.queryByText(/AI 增强扫描/)).not.toBeInTheDocument()
    expect(screen.getByText('kb-scanner')).toBeInTheDocument()
    expect(screen.getByText('llvm-x86')).toBeInTheDocument()
    expect(screen.getByText('扫描结果（JSON）')).toBeInTheDocument()
    expect(getProjectKnowledgeBaseScanArtifacts).toHaveBeenCalledWith('scan-1', {
      page: 1,
      pageSize: 200
    })
    expect(screen.queryByText('扫描记录')).not.toBeInTheDocument()
  })

  it('shows scan progress by task only when execution history is opened', async () => {
    const { queryClient } = renderKnowledgeBase()
    const toggle = await screen.findByRole('button', { name: '执行记录' })
    expect(getProjectTask).not.toHaveBeenCalled()
    queryClient.setQueryData(projectQueryKeys.taskActivity('project-1', 'task-1'), [
      { id: 1, date: '2026-07-22T00:00:00Z', message: '正在导入扫描发现' }
    ])
    await userEvent.click(toggle)
    expect(await screen.findByText('正在导入扫描发现')).toBeVisible()
    expect(getProjectTask).toHaveBeenCalledWith('task-1')
    expect(screen.getByText('任务已完成')).toBeVisible()
    expect(screen.getByRole('link', { name: '查看完整日志' })).toHaveAttribute(
      'href',
      '/projects/project-1/tasks/task-1/logs'
    )
  })

  it('keeps a running scan in the execution state', async () => {
    renderKnowledgeBase({ ...scan, status: 'RUNNING' })
    expect(await screen.findByText('知识库扫描正在执行')).toBeInTheDocument()
    expect(screen.getByTestId('kb-drawer')).toHaveAttribute(
      'data-drawer-width',
      'min(100vw, 1040px)'
    )
    expect(screen.getByRole('region', { name: '执行动态' })).toContainElement(
      screen.getByRole('link', { name: '查看原始日志' })
    )
    expect(
      screen
        .getByText('任务编号')
        .compareDocumentPosition(screen.getByRole('log', { name: '执行过程' })) &
        Node.DOCUMENT_POSITION_FOLLOWING
    ).toBeTruthy()
    expect(screen.getByText('源码版本')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '查看历史记录' })).toBeInTheDocument()
  })

  it('hides the prior scan result while a new scan is running', async () => {
    const { queryClient } = renderKnowledgeBase()
    expect(await screen.findByText('src/simd.cpp')).toBeVisible()
    const queryKey = [...projectQueryKeys.knowledgeBaseScans('project-1'), 'latest']
    const latest =
      queryClient.getQueryData<ProjectDomainLatest<ProjectKnowledgeBaseScan>>(queryKey)!
    getProjectKnowledgeBaseScanLatest.mockResolvedValue({
      ...latest,
      execution: { ...latest.execution, id: 'scan-2', status: 'RUNNING', finishedAt: null }
    })
    await act(() => queryClient.invalidateQueries({ queryKey }))
    expect(await screen.findByText('知识库扫描正在执行')).toBeVisible()
    expect(screen.queryByRole('region', { name: '最近一次成功扫描' })).not.toBeInTheDocument()
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '查看历史记录' })).toBeVisible()
  })

  it('keeps the latest failed scan visible and offers a business retry', async () => {
    renderKnowledgeBase({
      ...scan,
      status: 'FAILED',
      summary: { error: 'KB Scanner 执行失败', phase: 'SCAN' }
    })

    expect(await screen.findByText('知识库扫描执行失败')).toBeInTheDocument()
    expect(screen.getByText('KB Scanner 执行失败')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '查看原始日志' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '查看历史记录' })).toHaveClass('ant-btn-link')
    expect(screen.getByRole('button', { name: '重新执行知识库扫描' })).toHaveClass(
      'ant-btn-primary'
    )
    expect(screen.queryByRole('button', { name: '重试加载' })).not.toBeInTheDocument()
  })

  it('does not present a stale latest result as the current source scan', async () => {
    renderKnowledgeBase({ ...scan, currentSourceRevision: false }, 'STALE')

    expect(await screen.findByText('可以开始扫描')).toBeInTheDocument()
    expect(screen.getByText('可以开始扫描').closest('[role=status]')).toHaveAttribute(
      'data-variant',
      'ready'
    )
    expect(screen.getByText('当前源码')).toBeInTheDocument()
    expect(screen.getByText('已满足')).toBeInTheDocument()
    const previous = await screen.findByRole('button', { name: '最近一次成功扫描' })
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    await userEvent.click(previous)
    expect(await screen.findByText('src/simd.cpp')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '查看历史记录' })).toBeInTheDocument()
  })

  it('shows the full read-only scan during confirmation and offers a new scan once confirmed', async () => {
    getProjectStageReadiness.mockResolvedValue(pendingBaselineReadiness)
    const { queryClient } = renderKnowledgeBase(scan, 'STALE')
    expect(await screen.findByText('有新提交待确认')).toBeInTheDocument()
    expect(await screen.findByRole('region', { name: '最近一次成功扫描' })).toBeInTheDocument()
    const previous = await screen.findByRole('button', { name: '最近一次成功扫描' })
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    await userEvent.click(previous)
    expect(await screen.findByText('src/simd.cpp')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '查看扫描结果' })).not.toBeInTheDocument()
    expect(await screen.findByText('只读记录')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重新扫描' })).not.toBeInTheDocument()
    await userEvent.click(previous)
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    getProjectStageReadiness.mockResolvedValue({
      ...pendingBaselineReadiness,
      prerequisites: pendingBaselineReadiness.prerequisites.map((item) => ({
        ...item,
        details: { baselineGeneration: 2 },
        status: 'SATISFIED'
      }))
    })
    await act(() =>
      queryClient.invalidateQueries({ queryKey: projectQueryKeys.readinessPrefix('project-1') })
    )
    expect(await screen.findByText('新基线待扫描')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '重新扫描当前基线' })).toBeEnabled()
    expect(screen.queryByRole('region', { name: '最近一次成功扫描' })).not.toBeInTheDocument()
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '查看历史记录' })).toBeVisible()
    expect(createProjectKnowledgeBaseScan).not.toHaveBeenCalled()
  })

  it('orders successful scan actions as rerun followed by the history link', async () => {
    renderKnowledgeBase()

    await screen.findByText('src/simd.cpp')
    const rescan = screen.getByRole('button', { name: '重新扫描' })
    const history = screen.getByRole('button', { name: '查看历史记录' })

    expect(rescan).toHaveClass('ant-btn-default')
    expect(history).toHaveClass('ant-btn-link')
    expect(history.compareDocumentPosition(rescan) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it('opens the paginated scan history with stale source records included', async () => {
    const user = userEvent.setup()
    const { queryClient } = renderKnowledgeBase()
    await screen.findByText('src/simd.cpp')
    getProjectKnowledgeBaseScans.mockResolvedValueOnce({
      hasMore: false,
      items: [{ ...scan, currentSourceRevision: false, id: 'scan-history-1' }],
      page: 1,
      pageSize: 20,
      total: 1
    })

    await user.click(screen.getByRole('button', { name: '查看历史记录' }))

    expect(await screen.findByText('历史源码')).toBeInTheDocument()
    expect(screen.getByTestId('kb-drawer')).toHaveAttribute(
      'data-drawer-width',
      'min(100vw, 1040px)'
    )
    expect(screen.getByRole('button', { name: '返回最新结果' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '刷新扫描记录' })).toBeInTheDocument()

    getProjectKnowledgeBaseFinding.mockResolvedValue({ ...findingSummary, evidence: {} })
    getProjectKnowledgeBaseFindingCodeContext.mockResolvedValue({
      startLine: 41,
      endLine: 43,
      highlightStartLine: 42,
      highlightEndLine: 42,
      lines: []
    })

    getProjectKnowledgeBaseScans.mockResolvedValueOnce({
      hasMore: false,
      items: [{ ...scan, currentSourceRevision: false, id: 'scan-history-1' }],
      page: 1,
      pageSize: 20,
      total: 1
    })
    await queryClient.invalidateQueries({
      queryKey: ['project-knowledge-base-scans', 'project-1']
    })
    await waitFor(() => expect(getProjectKnowledgeBaseScans).toHaveBeenCalledTimes(2))
    expect(getProjectKnowledgeBaseScanLatest).toHaveBeenCalledTimes(1)
    getProjectKnowledgeBaseScan.mockResolvedValueOnce({
      ...scan,
      id: 'scan-history-1',
      taskId: 'old-task'
    })
    await user.click(screen.getByRole('button', { name: '查看' }))
    expect(await screen.findByText('扫描记录概览')).toBeInTheDocument()
    expect(screen.getByText('只读记录')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '查看完整日志' })).toHaveAttribute(
      'href',
      '/projects/project-1/tasks/old-task/logs'
    )
    expect(screen.queryByRole('button', { name: '重新扫描' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '生成 AI 建议' })).not.toBeInTheDocument()
    await user.click(await screen.findByRole('button', { name: 'src/simd.cpp' }))
    expect(await screen.findByText('历史记录 · 只读')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '纳入报告' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /排\s*除/ })).not.toBeInTheDocument()
    expect(getProjectKnowledgeBaseScans).toHaveBeenCalledWith('project-1', {
      includeStale: true,
      sortBy: 'startedAt',
      sortDirection: 'desc',
      page: 1,
      pageSize: 20
    })
  })

  it('submits a backend-compatible scan request', async () => {
    const user = userEvent.setup()
    createProjectKnowledgeBaseScan.mockResolvedValue({ id: 'task-2' })
    renderKnowledgeBase(null)
    await user.click(await screen.findByRole('button', { name: '新建扫描' }))
    await user.click(await screen.findByRole('button', { name: '开始扫描' }))
    await waitFor(() =>
      expect(createProjectKnowledgeBaseScan).toHaveBeenCalledWith(
        'project-1',
        expect.objectContaining({
          language: ['C/C++', 'rust', 'go', 'java', 'python', 'asm'],
          sourceArch: 'x86',
          scope: './'
        })
      )
    )
  })

  it.each(['panel', 'drawer'] as const)(
    'protects the same scan scope as a new draft after a successful submission in %s',
    async (presentation) => {
      const user = userEvent.setup()
      const onDirtyChange = vi.fn()
      createProjectKnowledgeBaseScan.mockResolvedValue({ id: 'task-2' })
      renderKnowledgeBase(null, 'EMPTY', presentation, onDirtyChange)
      await user.click(await screen.findByRole('button', { name: '新建扫描' }))
      const scope = await screen.findByLabelText('扫描范围')
      await user.clear(scope)
      await user.type(scope, 'src/')
      await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(true))
      await user.click(screen.getByRole('button', { name: '开始扫描' }))
      expect(await screen.findByText('已提交，正在同步状态')).toBeInTheDocument()
      getProjectKnowledgeBaseScanLatest.mockResolvedValue({
        context: { sourceRevisionId: 'source-1', runtimeEnvironmentVersion: null },
        freshness: 'CURRENT',
        execution: null,
        result: { ...scan, id: 'scan-after-submit' }
      })
      await user.click(screen.getByRole('button', { name: '刷新知识库扫描' }))
      await screen.findByRole('button', { name: '重新扫描' })
      expect(createProjectKnowledgeBaseScan).toHaveBeenCalledWith(
        'project-1',
        expect.objectContaining({ scope: 'src/' })
      )
      await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(false))
      await user.click(screen.getByRole('button', { name: '重新扫描' }))
      await user.click(await screen.findByRole('button', { name: /继\s*续/ }))
      const newScope = await screen.findByLabelText('扫描范围')
      expect(newScope).toHaveValue('./')
      await user.clear(newScope)
      await user.type(newScope, 'src/')
      await waitFor(() => expect(onDirtyChange).toHaveBeenLastCalledWith(true))
    }
  )

  it.each(['panel', 'drawer'] as const)(
    'restores findings filters and pagination after detail in %s',
    async (presentation) => {
      const user = userEvent.setup()
      getProjectKnowledgeBaseFinding.mockResolvedValue({ ...findingSummary, evidence: {} })
      getProjectKnowledgeBaseFindingCodeContext.mockResolvedValue({ lines: [] })
      renderKnowledgeBase(scan, 'CURRENT', presentation)
      await screen.findByRole('button', { name: 'src/simd.cpp' })
      getProjectKnowledgeBaseFindings.mockImplementation(async (_scanId, query) => ({
        hasMore: true,
        items: [findingSummary],
        page: query.page,
        pageSize: query.pageSize,
        total: 45
      }))
      await user.type(screen.getByRole('textbox', { name: '搜索文件路径' }), 'src/')
      await waitFor(() =>
        expect(getProjectKnowledgeBaseFindings).toHaveBeenLastCalledWith(
          'scan-1',
          expect.objectContaining({ filePath: 'src/', page: 1 })
        )
      )
      await user.click(await screen.findByTitle('2'))
      await waitFor(() =>
        expect(getProjectKnowledgeBaseFindings).toHaveBeenLastCalledWith(
          'scan-1',
          expect.objectContaining({ filePath: 'src/', page: 2, pageSize: 10 })
        )
      )
      await user.click(screen.getByRole('button', { name: 'src/simd.cpp' }))
      expect(screen.queryByRole('textbox', { name: '搜索文件路径' })).not.toBeInTheDocument()
      await user.click(await screen.findByRole('button', { name: '返回知识库扫描' }))
      expect(await screen.findByRole('textbox', { name: '搜索文件路径' })).toHaveValue('src/')
      await waitFor(() =>
        expect(getProjectKnowledgeBaseFindings).toHaveBeenLastCalledWith(
          'scan-1',
          expect.objectContaining({ filePath: 'src/', page: 2, pageSize: 10 })
        )
      )
      expect(screen.getByTitle('2')).toHaveClass('ant-pagination-item-active')
    }
  )

  it('locks scan inputs and local back/cancel while creation is pending and unlocks after failure', async () => {
    const user = userEvent.setup()
    let rejectRequest!: (reason: Error) => void
    createProjectKnowledgeBaseScan.mockImplementation(
      () =>
        new Promise((_, reject) => {
          rejectRequest = reject
        })
    )
    renderKnowledgeBase(null)
    await user.click(await screen.findByRole('button', { name: '新建扫描' }))
    const scope = await screen.findByLabelText('扫描范围')
    await user.clear(scope)
    await user.type(scope, 'src/')
    await user.click(await screen.findByRole('button', { name: '开始扫描' }))
    await waitFor(() => expect(scope).toBeDisabled())
    expect(screen.getByRole('button', { name: /取\s*消/ })).toBeDisabled()
    expect(screen.getByRole('button', { name: '返回知识库扫描' })).toBeDisabled()
    rejectRequest(new Error('扫描请求失败'))
    await waitFor(() => expect(scope).toBeEnabled())
    expect(scope).toHaveValue('src/')
    expect(screen.getByRole('button', { name: /取\s*消/ })).toBeEnabled()
  })

  it('shows a ready state when the current source has no scan record', async () => {
    renderKnowledgeBase(null)

    expect(await screen.findByText('可以开始扫描')).toBeInTheDocument()
    expect(
      screen
        .getByText('扫描时会自动使用与当前源码和架构匹配的编译数据库。')
        .closest('[data-optional="true"]')
    ).toHaveTextContent('x86 构建（可选增强）')
    expect(screen.queryByText(/当前服务仍要求完成 x86 构建/)).not.toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveAttribute('data-variant', 'ready')
    expect(screen.getByText('当前源码')).toBeInTheDocument()
    expect(screen.getByText('已满足')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '新建扫描' })).toBeInTheDocument()
  })

  it('uses the current build status from readiness without offering an unsupported scan option', async () => {
    const user = userEvent.setup()
    renderKnowledgeBase(null)
    await user.click(await screen.findByRole('button', { name: '新建扫描' }))
    expect(await screen.findByText(/服务端会自动检查编译数据库/)).toBeInTheDocument()
    expect(screen.queryByRole('checkbox', { name: /使用当前 x86 构建/ })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '开始扫描' })).toBeEnabled()
  })

  it('offers a manual rescan when the server reports matching build evidence', async () => {
    const user = userEvent.setup()
    renderKnowledgeBase({ ...scan, inputOrigin: 'SOURCE_DISCOVERY', enhancementAvailable: true })

    expect(await screen.findByText('仅当前源码')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '使用构建结果重新扫描' }))
    expect(await screen.findByRole('button', { name: '开始扫描' })).toBeEnabled()
    expect(createProjectKnowledgeBaseScan).not.toHaveBeenCalled()
  })

  it('blocks creating a scan without an active source revision', async () => {
    getProjectStageReadiness.mockResolvedValue({
      context: { runtimeEnvironmentVersion: null, sourceRevisionId: null },
      prerequisites: [
        {
          details: {},
          key: 'ACTIVE_SOURCE',
          reasonCode: 'ACTIVE_SOURCE_MISSING',
          referenceId: null,
          status: 'MISSING'
        }
      ],
      stageId: 'kb'
    })
    renderKnowledgeBase(null)

    expect(await screen.findByText('导入源码后即可扫描')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '前往源码管理' })).toBeInTheDocument()
    expect(screen.queryByText('尚未执行知识库扫描')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '新建扫描' })).not.toBeInTheDocument()
    expect(createProjectKnowledgeBaseScan).not.toHaveBeenCalled()
  })

  it('asks users to confirm the latest commit and restores scanning after readiness updates', async () => {
    getProjectStageReadiness.mockResolvedValue(pendingBaselineReadiness)
    const { queryClient } = renderKnowledgeBase(null)
    expect(await screen.findByText('有新提交待确认')).toBeInTheDocument()
    expect(screen.getByText(/将最新提交确认为分析基线/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '前往源码管理' })).toHaveClass('ant-btn-primary')
    expect(screen.queryByText('SOURCE_BASELINE')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '新建扫描' })).not.toBeInTheDocument()
    expect(screen.getByTestId('kb-drawer')).toHaveAttribute(
      'data-drawer-width',
      'min(100vw, 1040px)'
    )

    getProjectStageReadiness.mockResolvedValue({
      ...pendingBaselineReadiness,
      prerequisites: pendingBaselineReadiness.prerequisites.map((item) => ({
        ...item,
        status: 'SATISFIED',
        reasonCode: 'READY'
      }))
    })
    await act(async () => {
      await queryClient.invalidateQueries({
        queryKey: projectQueryKeys.readinessPrefix('project-1')
      })
    })
    await userEvent.click(await screen.findByRole('button', { name: '新建扫描' }))
    expect(await screen.findByRole('button', { name: '开始扫描' })).toBeEnabled()
    expect(screen.getByTestId('kb-drawer')).toHaveAttribute(
      'data-drawer-width',
      'min(100vw, 1040px)'
    )
  })

  it('keeps existing findings visible and removes scan actions when a new commit is pending', async () => {
    getProjectStageReadiness.mockResolvedValue(pendingBaselineReadiness)
    renderKnowledgeBase({ ...scan, enhancementAvailable: true })
    expect(await screen.findByText('有新提交待确认')).toBeInTheDocument()
    const previous = await screen.findByRole('button', { name: '最近一次成功扫描' })
    expect(previous).toHaveAttribute('aria-expanded', 'false')
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    await userEvent.click(previous)
    expect(await screen.findByText('src/simd.cpp')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /重新扫描/ })).not.toBeInTheDocument()
  })

  it('rechecks the baseline before submitting a configuration that is already open', async () => {
    renderKnowledgeBase(null)
    await userEvent.click(await screen.findByRole('button', { name: '新建扫描' }))
    const start = await screen.findByRole('button', { name: '开始扫描' })
    getProjectStageReadiness.mockResolvedValue(pendingBaselineReadiness)
    await userEvent.click(start)
    expect(await screen.findByText('有新提交待确认')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '前往源码管理' })).toBeInTheDocument()
    expect(start).toBeDisabled()
    expect(createProjectKnowledgeBaseScan).not.toHaveBeenCalled()
  })

  it('shows the actual reason when the baseline is unavailable for another reason', async () => {
    getProjectStageReadiness.mockResolvedValue({
      ...pendingBaselineReadiness,
      prerequisites: pendingBaselineReadiness.prerequisites.map((item) =>
        item.key === 'SOURCE_BASELINE'
          ? {
              ...item,
              reasonCode: 'SOURCE_WORKSPACE_RECOVERY_REQUIRED',
              details: { message: '源码发布尚需恢复，请稍后重试' }
            }
          : item
      )
    })
    renderKnowledgeBase(null)
    expect(await screen.findByText('源码发布尚需恢复，请稍后重试')).toBeInTheDocument()
    expect(screen.queryByText('有新提交待确认')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '新建扫描' })).not.toBeInTheDocument()
  })

  it.each(['MISSING', 'FAILED'] as const)(
    'allows submitting with current source when the optional x86 build is %s',
    async (status) => {
      createProjectKnowledgeBaseScan.mockResolvedValue({ id: 'task-2' })
      getProjectStageReadiness.mockResolvedValue({
        context: { runtimeEnvironmentVersion: 1, sourceRevisionId: 'source-1' },
        prerequisites: [
          {
            details: {},
            key: 'ACTIVE_SOURCE',
            reasonCode: 'ACTIVE_SOURCE_READY',
            referenceId: 'source-1',
            status: 'SATISFIED'
          },
          {
            details: {},
            key: 'X86_BUILD',
            reasonCode: `X86_BUILD_${status}`,
            referenceId: null,
            required: false,
            status
          }
        ],
        stageId: 'kb'
      })
      renderKnowledgeBase(null)

      expect(await screen.findByText('可以开始扫描')).toBeInTheDocument()
      expect(screen.queryByText(/当前服务仍要求完成 x86 构建/)).not.toBeInTheDocument()
      expect(screen.queryByText('导入源码后即可扫描')).not.toBeInTheDocument()
      expect(screen.getByText('x86 构建（可选增强）')).toBeInTheDocument()
      expect(
        screen.getByText(status === 'MISSING' ? '尚无成功构建' : 'x86 构建失败')
      ).toBeInTheDocument()
      expect(screen.getByText('x86 构建（可选增强）').closest('[data-optional]')).toHaveAttribute(
        'data-optional',
        'true'
      )
      expect(screen.getByRole('button', { name: '前往 x86 构建' })).toBeInTheDocument()
      await userEvent.click(screen.getByRole('button', { name: '新建扫描' }))
      expect(await screen.findByRole('button', { name: '开始扫描' })).toBeEnabled()
      expect(screen.queryByText(/当前服务仍要求先完成当前源码的 x86 构建/)).not.toBeInTheDocument()
      await userEvent.click(screen.getByRole('button', { name: '开始扫描' }))
      await waitFor(() => expect(createProjectKnowledgeBaseScan).toHaveBeenCalledOnce())
    }
  )

  it('allows a real scan when the service no longer lists x86 as a prerequisite', async () => {
    getProjectStageReadiness.mockResolvedValue({
      context: { runtimeEnvironmentVersion: 1, sourceRevisionId: 'source-1' },
      prerequisites: [
        {
          details: {},
          key: 'ACTIVE_SOURCE',
          reasonCode: 'ACTIVE_SOURCE_READY',
          referenceId: 'source-1',
          status: 'SATISFIED'
        }
      ],
      stageId: 'kb'
    })
    renderKnowledgeBase(null)

    expect(await screen.findByText('可以开始扫描')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '新建扫描' }))
    expect(await screen.findByRole('button', { name: '开始扫描' })).toBeEnabled()
    expect(screen.queryByText(/当前服务仍要求先完成当前源码的 x86 构建/)).not.toBeInTheDocument()
  })

  it('shows a request error instead of inferring a missing source when readiness fails', async () => {
    getProjectStageReadiness.mockRejectedValue(new Error('readiness unavailable'))

    renderKnowledgeBase(null)

    expect(await screen.findByText('知识库扫描加载失败')).toBeInTheDocument()
    expect(screen.queryByText('导入源码后即可扫描')).not.toBeInTheDocument()
  })

  it('loads a finding and source context together', async () => {
    const user = userEvent.setup()
    const finding = {
      ...findingSummary,
      evidence: {
        finding: {
          primaryOccurrenceId: 'occurrence-1'
        }
      },
      occurrences: [
        {
          configuration: 'riscv64-release',
          id: 'occurrence-1',
          kind: 'source-call',
          location: findingSummary.fact?.primaryLocation,
          selectionStatus: 'selected',
          status: 'complete'
        },
        {
          configuration: 'fallback-build',
          id: 'occurrence-2',
          kind: 'build_argument',
          location: {
            file: 'CMakeLists.txt',
            span: { start: { line: 18 }, end: { line: 18 } }
          },
          reasonCodes: ['missing_input'],
          selectionStatus: 'not_selected',
          status: 'partial'
        }
      ],
      evidenceChain: {
        status: 'complete',
        primaryPath: ['step-source', 'step-assessment'],
        steps: [
          {
            id: 'step-source',
            kind: 'intrinsic_call',
            title: '命中 _mm256_add_ps',
            status: 'complete',
            reason: '源码中存在直接调用',
            source: {
              file: 'include/simd_defs.h',
              span: { start: { line: 42 }, end: { line: 42 } },
              context: {
                status: 'complete',
                lines: [{ line: 42, text: 'return _mm256_add_ps(a, b);' }],
                highlights: [{ line: 42, startColumn: 8, endColumn: 21 }]
              }
            }
          },
          {
            id: 'step-assessment',
            kind: 'assessment',
            title: '阻塞 RISC-V 迁移',
            status: 'complete',
            reason: '当前没有可移植实现'
          }
        ],
        edges: [
          {
            id: 'edge-1',
            fromStepId: 'step-source',
            toStepId: 'step-assessment',
            kind: 'impacts_assessment'
          }
        ],
        breaks: []
      },
      migrationInputRefId: 'migration-input-1',
      migrationInputStatus: 'CANDIDATE'
    }
    getProjectKnowledgeBaseFinding
      .mockResolvedValueOnce(finding)
      .mockResolvedValue({ ...finding, migrationInputStatus: 'CONFIRMED' })
    getProjectKnowledgeBaseFindingCodeContext.mockResolvedValue({
      startLine: 41,
      endLine: 43,
      highlightStartLine: 42,
      highlightEndLine: 42,
      lines: [
        { lineNumber: 41, text: 'function add() {', highlighted: false },
        { lineNumber: 42, text: '__m256 x;', highlighted: true },
        { lineNumber: 43, text: '}', highlighted: false }
      ]
    })
    renderKnowledgeBase()
    await user.click(await screen.findByRole('button', { name: 'src/simd.cpp' }))
    const workspaceHeading = await screen.findByRole('heading', { name: '证据工作区' })
    const evidenceHeading = screen.getByRole('heading', { name: '判断依据' })
    const nextHeading = screen.getByRole('heading', { name: '建议下一步' })
    const factsHeading = screen.getByRole('heading', { name: '扫描事实' })
    expect(
      workspaceHeading.compareDocumentPosition(evidenceHeading) & Node.DOCUMENT_POSITION_FOLLOWING
    ).toBeTruthy()
    expect(
      evidenceHeading.compareDocumentPosition(nextHeading) & Node.DOCUMENT_POSITION_FOLLOWING
    ).toBeTruthy()
    expect(
      nextHeading.compareDocumentPosition(factsHeading) & Node.DOCUMENT_POSITION_FOLLOWING
    ).toBeTruthy()
    expect(screen.getByText('命中 _mm256_add_ps')).toBeInTheDocument()
    expect(screen.getByText('严重').closest('section')).toHaveAttribute('data-severity', 'critical')
    expect(screen.queryByRole('heading', { name: '代码证据' })).not.toBeInTheDocument()
    expect(screen.getByLabelText('判断摘要')).toHaveTextContent('严重阻塞迁移判断置信度100%')
    expect(screen.getByText('报告复核')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: '前往结果评估复核' })).toHaveAttribute(
      'href',
      '/projects/project-1/workflow/report'
    )
    expect(screen.queryByRole('button', { name: /排\s*除/ })).not.toBeInTheDocument()
    expect(screen.getByText('已展示接口返回的 3 行上下文')).toBeInTheDocument()
    expect(screen.getByLabelText('位置摘要')).toHaveTextContent(
      'source-call · 当前目标已选中命中位置'
    )
    expect(getProjectKnowledgeBaseScan).not.toHaveBeenCalled()
    const conclusionPanel = screen
      .getByRole('heading', { name: findingSummary.title })
      .closest('section')
    expect(conclusionPanel).not.toHaveTextContent('可处理')
    expect(conclusionPanel).not.toHaveTextContent('分析完整')
    expect(conclusionPanel).not.toHaveTextContent('已发现')
    expect(evidenceHeading.closest('section')).not.toHaveTextContent('关系：')

    const factsPanel = screen.getByText('扫描事实').closest('details')
    expect(factsPanel).not.toHaveAttribute('open')
    await user.click(screen.getByText('扫描事实'))
    expect(factsPanel).toHaveAttribute('open')
    expect(screen.getByText('规则 ID')).toBeVisible()

    await user.click(screen.getByRole('button', { name: '源码调用：命中 _mm256_add_ps' }))
    expect(screen.getByLabelText('代码证据')).toHaveTextContent(
      '命中 _mm256_add_ps源码中存在直接调用'
    )
    expect(screen.queryByText('展示扫描器随证据保存的源码片段')).not.toBeInTheDocument()
    expect(screen.getByText('include/simd_defs.h:42')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '返回主要代码' })).toHaveClass('ant-btn-text')
    await user.click(screen.getByRole('button', { name: '迁移判断：阻塞 RISC-V 迁移' }))
    expect(screen.getByLabelText('代码证据')).toHaveTextContent(
      '阻塞 RISC-V 迁移当前没有可移植实现'
    )
    expect(screen.getByText('所选判断没有直接源码，继续保留最近一次有效代码。')).toBeInTheDocument()

    await user.click(screen.getByRole('combobox', { name: '选择 Finding 命中位置' }))
    await user.click(screen.getByText('位置 2 · CMakeLists.txt:18'))
    expect(screen.getByText('fallback-build')).toBeInTheDocument()
    expect(screen.getAllByText('当前目标未选中').length).toBeGreaterThan(0)
    expect(screen.getByText('缺少完成判断所需的输入')).toBeInTheDocument()
    expect(screen.getByText('该命中位置没有可用的代码上下文。')).toBeInTheDocument()
    const rawEvidence = screen.getByRole('heading', { name: '原始扫描数据' }).closest('details')
    expect(rawEvidence).not.toHaveAttribute('open')
    expect(screen.queryByText('用于诊断与复核，主要迁移判断已在上方整理。')).not.toBeInTheDocument()
    await user.click(screen.getByRole('heading', { name: '原始扫描数据' }))
    expect(rawEvidence).toHaveAttribute('open')
    expect(rawEvidence).toHaveTextContent('收起详情')
    expect(screen.getByRole('region', { name: '原始扫描数据代码视口' })).toContainElement(
      screen.getByLabelText('原始扫描数据')
    )
    expect(screen.getByRole('link', { name: '前往结果评估复核' })).toHaveAttribute(
      'href',
      '/projects/project-1/workflow/report'
    )
    await waitFor(() => {
      expect(getProjectKnowledgeBaseFinding).toHaveBeenCalledWith('finding-1')
      expect(getProjectKnowledgeBaseFindingCodeContext).toHaveBeenCalledWith('finding-1')
    })
    expect(updateProjectMigrationInput).not.toHaveBeenCalled()
  })

  it('keeps a V2 finding usable when the backend has no source location', async () => {
    const user = userEvent.setup()
    const findingWithoutLocation = {
      ...findingSummary,
      id: 'finding-without-location',
      filePath: null,
      lineStart: null,
      lineEnd: null,
      fact: {
        kind: 'build_argument',
        matchedText: '-mavx2',
        primaryLocation: null
      },
      conclusion: {
        ...findingSummary.conclusion,
        title: '构建参数来源位置不完整',
        status: 'partial'
      },
      evidence: {},
      occurrences: [],
      evidenceChain: {
        status: 'partial',
        reasonCodes: ['missing_input'],
        steps: [],
        breaks: [{ id: 'break-1', stage: 'build-selection', reasonCode: 'missing_input' }]
      }
    }
    getProjectKnowledgeBaseFindings.mockResolvedValueOnce({
      hasMore: false,
      items: [findingWithoutLocation],
      page: 1,
      pageSize: 20,
      total: 1
    })
    getProjectKnowledgeBaseFinding.mockResolvedValue(findingWithoutLocation)

    renderKnowledgeBase()
    await user.click(await screen.findByRole('button', { name: '后端待提供' }))

    expect(await screen.findByRole('heading', { name: '判断依据' })).toBeInTheDocument()
    expect(screen.getByText('暂无结构化证据路径')).toBeInTheDocument()
    expect(screen.getAllByText('未提供源码位置').length).toBeGreaterThan(0)
    expect(screen.queryByText(/后端待提供/)).not.toBeInTheDocument()
    expect(getProjectKnowledgeBaseFindingCodeContext).not.toHaveBeenCalled()
  })

  it('keeps the detail readable when code context loading fails', async () => {
    const user = userEvent.setup()
    getProjectKnowledgeBaseFinding.mockResolvedValue({
      ...findingSummary,
      evidence: {},
      fact: {
        ...findingSummary.fact,
        primaryLocation: {
          file: 'src/simd.cpp',
          span: { end: { line: 42 }, start: { line: 42 } }
        }
      }
    })
    getProjectKnowledgeBaseFindingCodeContext.mockRejectedValue(new Error('context unavailable'))

    renderKnowledgeBase()
    await user.click(await screen.findByRole('button', { name: 'src/simd.cpp' }))

    expect(await screen.findByRole('heading', { name: findingSummary.title })).toBeInTheDocument()
    expect(
      await screen.findByText('代码上下文读取失败，其余判断依据仍可继续查看。')
    ).toBeInTheDocument()
    expect(screen.getByRole('heading', { name: '建议下一步' })).toBeInTheDocument()
  })

  it('offers retry and return paths when the finding request fails', async () => {
    const user = userEvent.setup()
    getProjectKnowledgeBaseFinding.mockRejectedValue(new Error('detail unavailable'))

    renderKnowledgeBase()
    await user.click(await screen.findByRole('button', { name: 'src/simd.cpp' }))

    expect(await screen.findByText('扫描结果详情加载失败')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '重新加载' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /^返\s*回$/ })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: '证据工作区' })).not.toBeInTheDocument()
  })

  async function openHistory(actor: ReturnType<typeof userEvent.setup>) {
    const view = renderKnowledgeBase()
    const historical = {
      ...scan,
      id: 'historical-scan',
      sourceRevisionId: 'source-old',
      currentSourceRevision: false
    }
    getProjectKnowledgeBaseScans.mockResolvedValue({
      hasMore: false,
      items: [historical],
      page: 1,
      pageSize: 20,
      total: 1
    })
    getProjectKnowledgeBaseScan.mockResolvedValue(historical)
    await actor.click(await screen.findByRole('button', { name: '查看历史记录' }))
    await screen.findByRole('button', { name: '查看' })
    return { ...view, historical }
  }

  it('retries the selected historical scan without loading the latest scan and restores the current view on return', async () => {
    const actor = userEvent.setup()
    const { historical } = await openHistory(actor)
    getProjectKnowledgeBaseScan
      .mockRejectedValueOnce(new Error('historical unavailable'))
      .mockResolvedValue(historical)
    const latestCalls = getProjectKnowledgeBaseScanLatest.mock.calls.length
    await actor.click(screen.getByRole('button', { name: '查看' }))
    expect(await screen.findByText('扫描记录加载失败')).toBeInTheDocument()
    expect(screen.queryByText('只读记录')).not.toBeInTheDocument()
    await actor.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByText('只读记录')).toBeInTheDocument()
    expect(getProjectKnowledgeBaseScan.mock.calls).toEqual([
      ['historical-scan'],
      ['historical-scan']
    ])
    expect(getProjectKnowledgeBaseScanLatest).toHaveBeenCalledTimes(latestCalls)
    expect(screen.queryByRole('button', { name: '重新扫描' })).not.toBeInTheDocument()
    await actor.click(screen.getByRole('button', { name: '返回扫描记录' }))
    await actor.click(screen.getByRole('button', { name: '返回最新结果' }))
    expect(await screen.findByRole('button', { name: '重新扫描' })).toBeInTheDocument()
    await waitFor(() =>
      expect(getProjectKnowledgeBaseScanLatest.mock.calls.length).toBeGreaterThan(latestCalls)
    )
  })

  it('retries historical artifact information and returns to the same read-only scan', async () => {
    const actor = userEvent.setup()
    await openHistory(actor)
    await actor.click(screen.getByRole('button', { name: '查看' }))
    await screen.findByText('只读记录')
    getProjectKnowledgeBaseScanArtifacts.mockRejectedValueOnce(new Error('artifacts unavailable'))
    const latestCalls = getProjectKnowledgeBaseScanLatest.mock.calls.length
    await actor.click(screen.getByRole('button', { name: '查看扫描信息' }))
    expect(await screen.findByText('扫描信息加载失败')).toBeInTheDocument()
    await actor.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByText('source-old')).toBeInTheDocument()
    expect(getProjectKnowledgeBaseScanArtifacts).toHaveBeenLastCalledWith('historical-scan', {
      page: 1,
      pageSize: 200
    })
    await actor.click(screen.getByRole('button', { name: '返回扫描记录概览' }))
    expect(await screen.findByText('只读记录')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '生成 AI 建议' })).not.toBeInTheDocument()
    expect(getProjectKnowledgeBaseScanLatest).toHaveBeenCalledTimes(latestCalls)
  })

  it('keeps historical findings read-only after a failed detail request is retried', async () => {
    const actor = userEvent.setup()
    await openHistory(actor)
    await actor.click(screen.getByRole('button', { name: '查看' }))
    await screen.findByText('只读记录')
    getProjectKnowledgeBaseFinding
      .mockRejectedValueOnce(new Error('finding unavailable'))
      .mockResolvedValue({ ...findingSummary, evidence: {} })
    getProjectKnowledgeBaseFindingCodeContext.mockResolvedValue({
      startLine: 42,
      endLine: 42,
      highlightStartLine: 42,
      highlightEndLine: 42,
      lines: []
    })
    await actor.click(screen.getByRole('button', { name: 'src/simd.cpp' }))
    expect(await screen.findByText('扫描结果详情加载失败')).toBeInTheDocument()
    await actor.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByText('历史记录 · 只读')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '纳入报告' })).not.toBeInTheDocument()
    expect(getProjectKnowledgeBaseFinding.mock.calls).toEqual([['finding-1'], ['finding-1']])
    await actor.click(screen.getByRole('button', { name: '返回扫描记录概览' }))
    expect(await screen.findByText('只读记录')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重新扫描' })).not.toBeInTheDocument()
  })

  it('clears the previous project results while loading the new project and binds prerequisite navigation to the new parent', async () => {
    const actor = userEvent.setup()
    const { rerender } = renderKnowledgeBase()
    await screen.findByText('src/simd.cpp')
    let finish!: (value: ProjectDomainLatest<ProjectKnowledgeBaseScan>) => void
    getProjectKnowledgeBaseScanLatest.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          finish = resolve
        })
    )
    getProjectStageReadiness.mockResolvedValue({
      context: { runtimeEnvironmentVersion: null, sourceRevisionId: null },
      prerequisites: [
        {
          key: 'ACTIVE_SOURCE',
          status: 'MISSING',
          reasonCode: 'ACTIVE_SOURCE_MISSING',
          referenceId: null,
          details: {}
        }
      ],
      stageId: 'kb'
    })
    const onStageChange = vi.fn()
    rerender(
      <StagePresentationContext.Provider value="drawer">
        <KnowledgeBase
          projectId="project-2"
          visible
          stage={{ ...stage, title: '新项目扫描' }}
          onClose={vi.fn()}
          onStageChange={onStageChange}
        />
      </StagePresentationContext.Provider>
    )
    await waitFor(() =>
      expect(getProjectKnowledgeBaseScanLatest).toHaveBeenLastCalledWith('project-2')
    )
    expect(screen.queryByText('src/simd.cpp')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重新扫描' })).not.toBeInTheDocument()
    await act(async () => {
      finish({
        context: { sourceRevisionId: null, runtimeEnvironmentVersion: null },
        freshness: 'EMPTY',
        execution: null,
        result: null
      })
    })
    expect(await screen.findByText('导入源码后即可扫描')).toBeInTheDocument()
    await actor.click(screen.getByRole('button', { name: '前往源码管理' }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('assets')
    expect(createProjectKnowledgeBaseScan).not.toHaveBeenCalled()
  })
})
