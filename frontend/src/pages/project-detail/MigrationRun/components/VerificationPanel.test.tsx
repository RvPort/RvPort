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
  publishFix: vi.fn()
}))
vi.mock('@/api/project/ai-migration', () => ({
  createMigrationVerification: api.create,
  getMigrationVerifications: api.list,
  getMigrationVerificationArtifactDownloadUrl: api.downloadUrl,
  getVerificationFixDiff: api.fixDiff,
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
})

function render(runStatus: 'SUCCEEDED' | 'RUNNING' = 'SUCCEEDED') {
  return renderWithQueryClient(
    <VerificationPanel projectId="project-1" migrationRun={makeMigrationRun({ status: runStatus })} />
  )
}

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

it('renders a passing summary with artifact names', async () => {
  api.list.mockResolvedValue([makeVerification()])
  render()
  expect(await screen.findByText('验证通过')).toBeInTheDocument()
  expect(screen.getByText(/4 个目标/)).toBeInTheDocument()
  expect(screen.getByText(/通过 10/)).toBeInTheDocument()
  // 可下载产物（结论/报告集）渲染为指向验证下载端点的链接；扫描副本无链接
  const resultLink = screen.getByText('构建验证结论').closest('a')
  expect(resultLink).toHaveAttribute(
    'href',
    '/api/ai-migrations/verifications/verify-1/artifacts/verify_result/download'
  )
  const reportLink = screen.getByText('验证报告集').closest('a')
  expect(reportLink).toHaveAttribute(
    'href',
    '/api/ai-migrations/verifications/verify-1/artifacts/verify_report/download'
  )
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

it('lists fix files and posts publish on button click when fixes exist', async () => {
  await renderWithFixes()
  expect(await screen.findByText('验证修复')).toBeInTheDocument()
  expect(
    screen.getByText('构建验证修复了迁移缺陷（AI_MIGRATION_VERIFY_TARGET_FAILED）。发布后修复将进入项目源码。')
  ).toBeInTheDocument()
  expect(screen.getByText('src/main.c')).toBeInTheDocument()
  expect(screen.getByText('src/util.c')).toBeInTheDocument()
  expect(screen.getByText('查看补丁')).toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '发布修复' }))
  await waitFor(() => expect(api.publishFix).toHaveBeenCalledExactlyOnceWith('verify-1'))
})

it('shows the published commit after a successful publish', async () => {
  api.publishFix.mockResolvedValue({
    published: true,
    projectCommit: 'abcdef1234567890abcdef1234567890abcdef12',
    sourceRevisionId: 'source-1'
  })
  await renderWithFixes()
  await userEvent.click(await screen.findByRole('button', { name: '发布修复' }))
  expect(await screen.findByText('修复已发布到项目源码（abcdef12）')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '发布修复' })).not.toBeInTheDocument()
})

it('warns when the source workspace has moved ahead on publish', async () => {
  // 后端 GlobalExceptionHandler 实发扁平 {code, message}（非嵌套 error.code）
  api.publishFix.mockRejectedValue({
    isAxiosError: true,
    response: { status: 409, data: { code: 'SOURCE_WORKSPACE_CHANGED', message: 'conflict' } }
  })
  await renderWithFixes()
  await userEvent.click(await screen.findByRole('button', { name: '发布修复' }))
  expect(
    await screen.findByText('项目源码已前进，修复无法快进发布；请在源码管理手动处理。')
  ).toBeInTheDocument()
})

it('truncates an oversized patch with a notice', async () => {
  await renderWithFixes(makeFixDiff({ patch: 'x'.repeat(3 * 1024 * 1024) }))
  await screen.findByText('验证修复')
  await userEvent.click(screen.getByText('查看补丁'))
  expect(await screen.findByText('补丁过大，已截断展示')).toBeInTheDocument()
})
