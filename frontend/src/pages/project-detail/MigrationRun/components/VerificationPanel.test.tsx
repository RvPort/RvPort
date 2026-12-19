import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { AiMigrationFixDiff, AiMigrationVerification } from '@/types/project/ai-migration'

import { makeMigrationRun, RUN_TIME, samplePatch } from '../testFixtures'
import VerificationPanel from './VerificationPanel'

import panelStyles from '../index.module.scss'

const api = vi.hoisted(() => ({
  create: vi.fn(),
  list: vi.fn(),
  downloadUrl: vi.fn(
    (verifyRunId: string, kind: string) =>
      `/api/ai-migrations/verifications/${verifyRunId}/artifacts/${kind}/download`
  ),
  fixDiff: vi.fn(),
  reports: vi.fn(),
  publishFix: vi.fn()
}))
vi.mock('@/api/project/ai-migration', () => ({
  createMigrationVerification: api.create,
  getMigrationVerifications: api.list,
  getMigrationVerificationArtifactDownloadUrl: api.downloadUrl,
  getVerificationFixDiff: api.fixDiff,
  getVerificationReports: api.reports,
  publishVerificationFix: api.publishFix
}))
vi.mock('../../StageDrawer/components/TaskLogPanel', () => ({
  TaskLogPanel: ({ taskId, status }: { taskId: string; status: string }) => (
    <section aria-label="AI 构建验证日志">日志 {taskId} {status}</section>
  )
}))

function makeVerification(
  overrides: Partial<AiMigrationVerification> = {}
): AiMigrationVerification {
  return {
    id: 'verify-1',
    projectId: 'project-1',
    taskId: 'verify-task-1',
    migrationRunId: 'run-1',
    status: 'SUCCEEDED',
    summary: {
      verifyStatus: 'PASS',
      verifyPartial: false,
      finalLine: 'DONE',
      targetCount: 4,
      passedCases: 10,
      failedCases: 0,
      skippedCases: 0
    },
    createdAt: RUN_TIME,
    startedAt: RUN_TIME,
    finishedAt: RUN_TIME,
    artifacts: [
      {
        id: 'artifact-1',
        artifactType: 'VERIFY_RESULT_V1',
        contentType: 'application/json',
        sizeBytes: 128,
        summary: { artifactVersion: 1 },
        createdAt: RUN_TIME
      },
      {
        id: 'artifact-2',
        artifactType: 'VERIFY_REPORT_V1',
        contentType: 'application/gzip',
        sizeBytes: 4096,
        summary: { artifactVersion: 1 },
        createdAt: RUN_TIME
      }
    ],
    ...overrides
  }
}

beforeEach(() => {
  vi.resetAllMocks()
  api.list.mockResolvedValue([])
  api.create.mockResolvedValue({ id: 'verify-task-1', status: 'PENDING' })
  api.fixDiff.mockResolvedValue({ hasFixes: false })
  api.reports.mockResolvedValue([])
})

function render(runStatus: 'SUCCEEDED' | 'RUNNING' = 'SUCCEEDED') {
  return renderWithQueryClient(
    <VerificationPanel projectId="project-1" migrationRun={makeMigrationRun({ status: runStatus })} />
  )
}

it('offers review entry even when verification passed without source changes', async () => {
  // 验证通过且无修复（hasFixes=false）：查看审查按钮仍可见，进入后展示逐条结论形态
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeVerification()])
  api.fixDiff.mockResolvedValue({ hasFixes: false })
  api.reports.mockResolvedValue([])
  render()
  const reviewButton = await screen.findByRole('button', { name: '查看审查' })
  await user.click(reviewButton)
  expect(await screen.findByRole('region', { name: '验证修复审查' })).toBeInTheDocument()
  // 无补丁 → 结论视图（逐条结论标题），不展示代码差异
  expect(screen.queryByRole('button', { name: /代码差异/ })).not.toBeInTheDocument()
})

it('launches a verification from a succeeded run without an active one', async () => {
  render()
  const launch = await screen.findByRole('button', { name: '发起 AI 构建验证' })
  api.list.mockResolvedValue([
    makeVerification({ status: 'RUNNING', summary: null, finishedAt: null })
  ])
  await userEvent.click(launch)
  await waitFor(() => expect(api.create).toHaveBeenCalledExactlyOnceWith('project-1', 'run-1'))
  expect(await screen.findByText('验证进行中')).toBeInTheDocument()
})

// 面板宿主（三步流程 stepBody）没有 MigrationRun 的 .root 祖先，共享样式作用在
// .panelScope 分支上——面板必须在自带 panelScope 包裹层内，否则规则全部失配（裸样式）。
it('renders inside the panelScope style wrapper for hosts without the run root', async () => {
  render()
  const panel = await screen.findByRole('region', { name: 'AI 构建验证' })
  const scope = panel.closest(`.${panelStyles.panelScope}`)
  expect(scope).not.toBeNull()
  expect(scope).toContainElement(screen.getByRole('region', { name: 'AI 构建验证' }))
})

it('does not offer launching while the migration run is still active', () => {
  render('RUNNING')
  expect(screen.queryByRole('button', { name: '发起 AI 构建验证' })).not.toBeInTheDocument()
})

it('shows the live task log while a verification is running', async () => {
  api.list.mockResolvedValue([
    makeVerification({ status: 'RUNNING', summary: null, finishedAt: null })
  ])
  render()
  expect(await screen.findByText('验证进行中')).toBeInTheDocument()
  expect(await screen.findByRole('region', { name: 'AI 构建验证日志' })).toBeInTheDocument()
  expect(screen.getByText(/日志 verify-task-1 RUNNING/)).toBeInTheDocument()
})

it('renders a passing summary with a step-1 style download dropdown', async () => {
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeVerification()])
  render()
  expect(await screen.findByText('验证通过')).toBeInTheDocument()
  expect(screen.getByText(/4 个目标/)).toBeInTheDocument()
  expect(screen.getByText(/通过 10/)).toBeInTheDocument()
  // 结论区与第①步入口卡同构：同一卡片容器（changeCard），头部带图标与统计行
  const summary = screen.getByText('验证通过').closest('div')
  expect(summary?.closest(`.${panelStyles.changeCard}`)).not.toBeNull()
  expect(summary?.parentElement?.querySelector(`.${panelStyles.changeIcon}`)).not.toBeNull()
  // 可下载产物收进第①步同款「下载产物」下拉：菜单项为验证下载端点的直链
  await user.click(screen.getByRole('button', { name: /下载产物/ }))
  const resultLink = await screen.findByRole('menuitem', { name: '构建验证结论' })
  expect(resultLink).toContainElement(screen.getByText('构建验证结论'))
  expect(screen.getByText('构建验证结论').closest('a')).toHaveAttribute(
    'href',
    '/api/ai-migrations/verifications/verify-1/artifacts/verify_result/download'
  )
  expect(screen.getByText('验证报告集').closest('a')).toHaveAttribute(
    'href',
    '/api/ai-migrations/verifications/verify-1/artifacts/verify_report/download'
  )
  // 扫描副本不可下载，不进菜单
  expect(screen.queryByRole('menuitem', { name: '扫描结果副本' })).not.toBeInTheDocument()
})

it('appends the skipped count for partial results', async () => {
  api.list.mockResolvedValue([
    makeVerification({
      summary: {
        verifyStatus: 'PARTIAL',
        verifyPartial: true,
        finalLine: 'DONE',
        targetCount: 4,
        passedCases: 6,
        failedCases: 1,
        skippedCases: 3
      }
    })
  ])
  render()
  expect(await screen.findByText('部分通过')).toBeInTheDocument()
  expect(screen.getByText('（部分验证：3 个用例已跳过）')).toBeInTheDocument()
})

it('shows the failure reason when a verification fails', async () => {
  api.list.mockResolvedValue([
    makeVerification({
      status: 'FAILED',
      summary: { failureReason: 'AI_MIGRATION_VERIFY_TIMED_OUT', finalLine: null }
    })
  ])
  render()
  expect(await screen.findByText('验证失败')).toBeInTheDocument()
  expect(screen.getByText('AI_MIGRATION_VERIFY_TIMED_OUT')).toBeInTheDocument()
})

it('keeps showing a loading state instead of the empty text while the list refreshes', async () => {
  api.list.mockReturnValue(new Promise(() => {}))
  render()
  expect(await screen.findByText('正在读取 AI 构建验证记录')).toBeInTheDocument()
  expect(screen.queryByText('尚未发起 AI 构建验证')).not.toBeInTheDocument()
})

function makeFixDiff(overrides: Partial<AiMigrationFixDiff> = {}): AiMigrationFixDiff {
  return {
    hasFixes: true,
    baseRef: 'verify-base',
    headRef: 'verify-head',
    reason: 'AI_MIGRATION_VERIFY_TARGET_FAILED',
    files: ['src/main.c', 'src/util.c'],
    patch: samplePatch,
    ...overrides
  }
}

async function renderWithFixes(fixDiff: AiMigrationFixDiff = makeFixDiff()) {
  api.list.mockResolvedValue([makeVerification()])
  api.fixDiff.mockResolvedValue(fixDiff)
  render()
  await screen.findByText('验证通过')
}

it('lists fix files and patch toggle when fixes exist without any publish button', async () => {
  await renderWithFixes()
  expect(await screen.findByText('验证修复')).toBeInTheDocument()
  expect(
    screen.getByText('构建验证修复了迁移缺陷（AI_MIGRATION_VERIFY_TARGET_FAILED）。修复已自动发布进项目源码。')
  ).toBeInTheDocument()
  expect(screen.getByText('src/main.c')).toBeInTheDocument()
  expect(screen.getByText('src/util.c')).toBeInTheDocument()
  expect(screen.getByText('查看补丁')).toBeInTheDocument()
  // 修复收尾已自动发布（OPTIMIZE_REPAIR 同款自动提交语义），面板不再提供手动发布入口
  expect(screen.queryByRole('button', { name: '发布修复' })).not.toBeInTheDocument()
})

it('keeps publish API unused from the panel', async () => {
  await renderWithFixes()
  await screen.findByText('验证修复')
  expect(api.publishFix).not.toHaveBeenCalled()
})

it('truncates an oversized patch with a notice', async () => {
  await renderWithFixes(makeFixDiff({ patch: 'x'.repeat(3 * 1024 * 1024) }))
  await screen.findByText('验证修复')
  await userEvent.click(screen.getByText('查看补丁'))
  expect(await screen.findByText('补丁过大，已截断展示')).toBeInTheDocument()
})

it('shows verification report card with target list after success', async () => {
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeVerification()])
  api.reports.mockResolvedValue([
    { target: 'crc32', report: '# crc32 验证报告\n全部通过。', coverage: '行覆盖 100%\n' }
  ])
  render()
  expect(await screen.findByLabelText('验证报告')).toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: /docs\/verification\/crc32\/report.md/ }))
  expect(await screen.findByText(/crc32 验证报告/)).toBeInTheDocument()
  await user.click(screen.getByText('覆盖率明细（coverage.txt）'))
  expect(await screen.findByText(/行覆盖 100%/)).toBeInTheDocument()
})
