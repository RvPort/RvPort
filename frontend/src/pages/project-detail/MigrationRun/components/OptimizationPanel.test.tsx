import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { AiMigrationOptimization, AiMigrationRun } from '@/types/project/ai-migration'

import { makeMigrationRun, RUN_TIME, samplePatch } from '../testFixtures'
import { useMigrationStages } from '../useMigrationStages'
import OptimizationPanel from './OptimizationPanel'
function Session({ migrationRun }: { migrationRun: AiMigrationRun }) {
  const stages = useMigrationStages(
    'project-1',
    'run-1',
    migrationRun.status === 'SUCCEEDED',
    false
  )
  return <OptimizationPanel projectId="project-1" stages={stages} migrationRun={migrationRun} />
}

import panelStyles from '../index.module.scss'

const api = vi.hoisted(() => ({
  create: vi.fn(),
  result: vi.fn(),
  list: vi.fn(),
  optimizeDiff: vi.fn(),
  downloadUrl: vi.fn(
    (optimizeRunId: string) => `/api/ai-migrations/optimizations/${optimizeRunId}/optimize-result`
  )
}))
vi.mock('@/api/project/build-validation', () => ({
  getProjectTaskLogIncrements: async () => {
    const empty = { content: '', returnedEvents: 0 }
    return {
      latestEventId: 0,
      hasMore: false,
      logs: { stdout: empty, stderr: empty, merged: empty }
    }
  }
}))
vi.mock('@/api/project/ai-migration', () => ({
  getOptimizationResult: api.result,
  getMigrationVerifications: async () => [
    { id: 'verify-1', projectId: 'project-1', migrationRunId: 'run-1', status: 'SUCCEEDED' }
  ],
  createMigrationOptimization: api.create,
  getMigrationOptimizations: api.list,
  getMigrationOptimizationArtifactDownloadUrl: api.downloadUrl,
  getOptimizationDiff: api.optimizeDiff
}))
function makeOptimization(
  overrides: Partial<AiMigrationOptimization> = {}
): AiMigrationOptimization {
  return {
    id: 'optimize-1',
    projectId: 'project-1',
    taskId: 'optimize-task-1',
    migrationRunId: 'run-1',
    verifyRunId: 'verify-1',
    status: 'SUCCEEDED',
    summary: { hotspotCount: 3, firstHotspot: 'crc32_sse42', verifiedHead: 'abc123' },
    createdAt: RUN_TIME,
    startedAt: RUN_TIME,
    finishedAt: RUN_TIME,
    artifacts: [
      {
        id: 'artifact-1',
        artifactType: 'OPTIMIZE_RESULT',
        contentType: 'application/json',
        sizeBytes: 2048,
        summary: null,
        createdAt: RUN_TIME
      }
    ],
    ...overrides
  }
}

const run: AiMigrationRun = makeMigrationRun({ id: 'run-1', status: 'SUCCEEDED' })

function renderPanel() {
  return renderWithQueryClient(<Session migrationRun={run} />)
}

beforeEach(() => {
  vi.resetAllMocks()
  api.result.mockResolvedValue({
    status: 'DONE',
    hotspots: ['crc32_sse42', 'sum', 'diff'].map((hotspot) => ({ hotspot }))
  })
  api.list.mockResolvedValue([])
  api.create.mockResolvedValue({ id: 'optimize-task-1', status: 'PENDING' })
})

it('prompts to launch when no optimization exists and migration succeeded', async () => {
  renderPanel()
  expect(await screen.findByRole('button', { name: '发起性能优化' })).toBeInTheDocument()
})

// 与 VerificationPanel 同理：面板必须在自带 panelScope 包裹层内，样式才能在
// 无 .root 祖先的三步流程宿主中命中。
it('renders inside the panelScope style wrapper for hosts without the run root', async () => {
  renderPanel()
  const panel = await screen.findByRole('region', { name: 'AI 性能优化' })
  const scope = panel.closest(`.${panelStyles.panelScope}`)
  expect(scope).not.toBeNull()
  expect(scope).toContainElement(panel)
})

it('opens the live optimization log in a new tab', async () => {
  api.list.mockResolvedValue([
    makeOptimization({ status: 'RUNNING', summary: null, finishedAt: null })
  ])
  renderPanel()
  expect(await screen.findByText('优化进行中')).toBeVisible()
  const link = screen.getByRole('link', { name: '查看实时日志' })
  expect(link).toHaveAttribute('href', '/projects/project-1/tasks/optimize-task-1/logs')
  expect(link).toHaveAttribute('target', '_blank')
  expect(link).toHaveAttribute('rel', 'noopener noreferrer')
})

it('keeps current and previous task links distinct and skips missing tasks', async () => {
  api.list.mockResolvedValue([
    makeOptimization(),
    makeOptimization({ id: 'past', taskId: 'past-task' }),
    makeOptimization({ id: 'without-task', taskId: null })
  ])
  renderPanel()
  const links = await screen.findAllByRole('link', { name: '查看日志' })
  expect(links.map((link) => link.getAttribute('href'))).toEqual([
    '/projects/project-1/tasks/past-task/logs'
  ])
  for (const link of links) expect(link).toHaveAttribute('target', '_blank')
  await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
  const current = await screen.findByRole('link', { name: /查看(完整|诊断)日志/ })
  expect(current).toHaveAttribute('target', '_blank')
  expect(current).toHaveAttribute('href', '/projects/project-1/tasks/optimize-task-1/logs')
})

it('waits for a real task before exposing a log link', async () => {
  api.list.mockResolvedValue([
    makeOptimization({ taskId: null, status: 'PENDING', summary: null, finishedAt: null })
  ])
  renderPanel()
  expect(await screen.findByText('正在等待任务输出…')).toBeVisible()
  expect(screen.queryByRole('link', { name: /日志/ })).toBeNull()
})

it('shows summary and artifact download after success', async () => {
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeOptimization()])
  renderPanel()
  expect(await screen.findByText('优化完成')).toBeInTheDocument()
  expect(screen.getByText(/共分析 3 个热点/)).toBeInTheDocument()
  // 产物收进第①步同款「下载产物」下拉菜单
  await user.click(screen.getByRole('button', { name: /下载产物/ }))
  const menuLink = await screen.findByRole('menuitem', {
    name: '性能优化结果（optimize_result.json）'
  })
  expect(menuLink).toContainElement(screen.getByText('性能优化结果（optimize_result.json）'))
  expect(screen.getByText('性能优化结果（optimize_result.json）').closest('a')).toHaveAttribute(
    'href',
    '/api/ai-migrations/optimizations/optimize-1/optimize-result'
  )
})

it('shows review entry and enters review mode after success with applied commit', async () => {
  api.list.mockResolvedValue([
    makeOptimization({
      summary: { hotspotCount: 3, appliedCommit: 'a'.repeat(40), verifiedHead: 'abc' }
    })
  ])
  api.optimizeDiff.mockResolvedValue({
    hasDiff: true,
    files: ['src/hot.c'],
    // 真实 optimize-diff 为 git 前缀格式且带 source/ 相对路径（parseMigrationPatch 依赖它建档）
    patch:
      'diff --git a/source/src/hot.c b/source/src/hot.c\n--- a/source/src/hot.c\n+++ b/source/src/hot.c\n@@ -1 +1 @@\n-int hot(void){return 1;}\n+int hot(void){return 2;}\n'
  })
  const user = userEvent.setup()
  renderPanel()
  // 复用迁移成果的文件卡和审阅入口
  await userEvent.click(await screen.findByRole('button', { name: /代码变更/ }))
  expect(await screen.findByText('1 个文件有改动')).toBeInTheDocument()
  const reviewButtons = screen.getAllByRole('button', { name: '专注审阅' })
  expect(reviewButtons).toHaveLength(1)
  await user.click(reviewButtons[0]!)
  // 审查视图：优化改动说明出现（OptimizeReview 渲染）
  expect(await screen.findByText(/优化改动 1 个文件/)).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '选择文件' })).toBeNull()
  await user.click(screen.getByRole('button', { name: /逐条结论/ }))
  expect(screen.getByText(/性能优化已落盘/)).toBeVisible()
  await waitFor(() =>
    expect(api.optimizeDiff).toHaveBeenCalledWith('optimize-1', expect.anything())
  )
  // 退出审查回到摘要
  await user.click(screen.getByRole('button', { name: '退出审阅' }))
  expect(await screen.findByText(/共分析 3 个热点/)).toBeInTheDocument()
})

it('explains missing model bindings and preserves the previous result on retry failure', async () => {
  api.list.mockResolvedValue([makeOptimization()])
  api.create.mockRejectedValue({
    isAxiosError: true,
    response: { status: 400, data: { error: { code: 'AI_MIGRATION_MODEL_NOT_CONFIGURED' } } }
  })
  renderPanel()
  await userEvent.click(await screen.findByRole('button', { name: '重新优化' }))
  expect(await screen.findByText('请先在账号的模型配置中绑定 AI 迁移模型。')).toBeVisible()
  expect(screen.getByText('优化完成')).toBeVisible()
})

it('launches optimization via button click', async () => {
  const user = userEvent.setup()
  renderPanel()
  const button = await screen.findByRole('button', { name: '发起性能优化' })
  await user.click(button)
  await waitFor(() => expect(api.create).toHaveBeenCalledWith('project-1', 'run-1'))
})

it('shows failure reason when optimization failed', async () => {
  api.list.mockResolvedValue([
    makeOptimization({
      status: 'FAILED',
      summary: { failureReason: 'AI_MIGRATION_OPTIMIZE_OUTPUT_MISSING' }
    })
  ])
  renderPanel()
  expect(await screen.findByText('优化失败')).toBeInTheDocument()
  expect(screen.getByRole('alert')).toHaveTextContent('AI_MIGRATION_OPTIMIZE_OUTPUT_MISSING')
})

it('shows empty hint when migration run is not succeeded', async () => {
  const failedRun: AiMigrationRun = makeMigrationRun({ id: 'run-1', status: 'FAILED' })
  renderWithQueryClient(<Session migrationRun={failedRun} />)
  expect(screen.queryByRole('button', { name: '发起性能优化' })).not.toBeInTheDocument()
})

it('never reports success for missing results or unreadable artifacts, and retries', async () => {
  api.list.mockResolvedValue([makeOptimization()])
  api.result
    .mockRejectedValueOnce(new Error('offline'))
    .mockResolvedValue({ status: 'DONE', hotspots: [] })
  renderPanel()
  expect(await screen.findByText('优化结论不可用')).toBeVisible()
  expect(screen.queryByText('优化完成')).toBeNull()
  await userEvent.click(screen.getByRole('button', { name: /重\s*试/ }))
  expect(await screen.findByText('无需优化')).toBeVisible()
})
it('keeps missing artifacts neutral', async () => {
  api.list.mockResolvedValue([makeOptimization({ artifacts: [] })])
  renderPanel()
  expect(await screen.findByText('优化结论不可用')).toBeVisible()
  expect(api.result).not.toHaveBeenCalled()
})
it('shows failed regression and only actual metric pairs', async () => {
  api.list.mockResolvedValue([makeOptimization()])
  api.result.mockResolvedValue({
    status: 'DONE',
    hotspots: [
      {
        hotspot: 'crc',
        files: ['src/a.c'],
        regression: { correctness: 'FAIL' },
        metrics: { ipc_baseline: 0, ipc_variant: 1.8, instret_per_elem_variant: 3 }
      }
    ]
  })
  renderPanel()
  expect(await screen.findByRole('heading', { name: '回归未通过' })).toBeVisible()
  expect(screen.getByText('src/a.c')).toBeVisible()
  expect(screen.getByText('1.8')).toBeVisible()
  expect(screen.queryByText('每元素指令数')).toBeNull()
})

it('navigates from a matching hotspot to the selected file and shows only related conclusions', async () => {
  api.list.mockResolvedValue([makeOptimization({ summary: { appliedCommit: 'current' } })])
  api.optimizeDiff.mockResolvedValue({ hasDiff: true, patch: samplePatch })
  api.result.mockResolvedValue({
    result: 'DONE',
    hotspots: [{ hotspot: 'kernel', files: ['b/main.c', 'other.c'], conclusion: '向量化内核' }]
  })
  renderPanel()
  await userEvent.click(await screen.findByRole('button', { name: '审阅 b/main.c' }))
  expect(screen.getByRole('region', { name: '性能优化审查' })).toHaveTextContent('b/main.c')
  await userEvent.click(screen.getByRole('button', { name: /逐条结论/ }))
  expect(screen.getByRole('region', { name: '性能优化审查' })).toHaveTextContent('向量化内核')
  await userEvent.click(screen.getByRole('button', { name: '退出审阅' }))
  expect(screen.queryByRole('button', { name: '审阅 other.c' })).toBeNull()
})
it('loads an applied historical patch only on demand and distinguishes the next verification', async () => {
  api.list.mockResolvedValue([
    makeOptimization({ verifyRunId: 'other-id' }),
    makeOptimization({ id: 'old-opt', taskId: null, summary: { appliedCommit: 'older' } })
  ])
  api.optimizeDiff.mockResolvedValue({ hasDiff: true, patch: samplePatch })
  renderPanel()
  expect(await screen.findByText(/重新优化将关联验证/)).toHaveTextContent('verify-1')
  expect(screen.getByText(/无法确认验证适用版本/)).toBeVisible()
  expect(api.optimizeDiff).not.toHaveBeenCalled()
  await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
  expect(screen.getByText(/无法确认验证适用版本/)).toBeVisible()
  await userEvent.click(screen.getByRole('button', { name: '优化结论' }))
  await userEvent.click(screen.getByText('old-opt'))
  await userEvent.click(await screen.findByText(/查看优化补丁/))
  expect(screen.getByText(/a_old/)).toBeVisible()
  expect(api.optimizeDiff).toHaveBeenCalledWith('old-opt', expect.anything())
})
