import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { AiMigrationOptimization, AiMigrationRun } from '@/types/project/ai-migration'

import { makeMigrationRun, RUN_TIME } from '../testFixtures'
import OptimizationPanel from './OptimizationPanel'

import panelStyles from '../index.module.scss'

const api = vi.hoisted(() => ({
  create: vi.fn(),
  list: vi.fn(),
  optimizeDiff: vi.fn(),
  downloadUrl: vi.fn(
    (optimizeRunId: string) =>
      `/api/ai-migrations/optimizations/${optimizeRunId}/optimize-result`
  )
}))
vi.mock('@/api/project/ai-migration', () => ({
  createMigrationOptimization: api.create,
  getMigrationOptimizations: api.list,
  getMigrationOptimizationArtifactDownloadUrl: api.downloadUrl,
  getOptimizationDiff: api.optimizeDiff
}))
vi.mock('../../StageDrawer/components/TaskLogPanel', () => ({
  TaskLogPanel: ({ taskId, status }: { taskId: string; status: string }) => (
    <section aria-label="AI 性能优化日志">日志 {taskId} {status}</section>
  )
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
  return renderWithQueryClient(<OptimizationPanel projectId="project-1" migrationRun={run} />)
}

beforeEach(() => {
  vi.resetAllMocks()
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

it('shows log panel while an optimization is active', async () => {
  api.list.mockResolvedValue([
    makeOptimization({ id: 'opt-2', taskId: 'opt-task-2', status: 'RUNNING' })
  ])
  renderPanel()
  expect(await screen.findByText('优化进行中')).toBeInTheDocument()
  expect(screen.getByText('日志 opt-task-2 RUNNING')).toBeInTheDocument()
})

it('shows summary and artifact download after success', async () => {
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeOptimization()])
  renderPanel()
  expect(await screen.findByText('优化完成')).toBeInTheDocument()
  expect(screen.getByText(/共分析 3 个热点/)).toBeInTheDocument()
  // 产物收进第①步同款「下载产物」下拉菜单
  await user.click(screen.getByRole('button', { name: /下载产物/ }))
  const menuLink = await screen.findByRole('menuitem', { name: '性能优化结果（optimize_result.json）' })
  expect(menuLink).toContainElement(screen.getByText('性能优化结果（optimize_result.json）'))
  expect(screen.getByText('性能优化结果（optimize_result.json）').closest('a')).toHaveAttribute(
    'href',
    '/api/ai-migrations/optimizations/optimize-1/optimize-result'
  )
})

it('shows review entry and enters review mode after success with applied commit', async () => {
  api.list.mockResolvedValue([
    makeOptimization({ summary: { hotspotCount: 3, appliedCommit: 'a'.repeat(40), verifiedHead: 'abc' } })
  ])
  api.optimizeDiff.mockResolvedValue({
    hasDiff: true,
    files: ['src/hot.c'],
    // 真实 optimize-diff 为 git 前缀格式且带 source/ 相对路径（parseMigrationPatch 依赖它建档）
    patch: 'diff --git a/source/src/hot.c b/source/src/hot.c\n--- a/source/src/hot.c\n+++ b/source/src/hot.c\n@@ -1 +1 @@\n-int hot(void){return 1;}\n+int hot(void){return 2;}\n'
  })
  const user = userEvent.setup()
  renderPanel()
  // 成功后与第②步同构：结论卡下有变更文件卡，主按钮与头部入口都可进入审查
  expect(await screen.findByText('1 个文件有改动')).toBeInTheDocument()
  const reviewButtons = screen.getAllByRole('button', { name: '查看审查' })
  expect(reviewButtons.length).toBeGreaterThan(1)
  await user.click(reviewButtons[0]!)
  // 审查视图：优化改动说明出现（OptimizeReview 渲染）
  expect(await screen.findByText(/优化改动 1 个文件/)).toBeInTheDocument()
  // diff API 已按 optimizeRunId 调用
  await waitFor(() => expect(api.optimizeDiff).toHaveBeenCalledWith('optimize-1', expect.anything()))
  // 退出审查回到摘要
  await user.click(screen.getByRole('button', { name: '退出审查' }))
  expect(await screen.findByText(/共分析 3 个热点/)).toBeInTheDocument()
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
  renderWithQueryClient(
    <OptimizationPanel projectId="project-1" migrationRun={failedRun} />
  )
  expect(screen.queryByRole('button', { name: '发起性能优化' })).not.toBeInTheDocument()
})
