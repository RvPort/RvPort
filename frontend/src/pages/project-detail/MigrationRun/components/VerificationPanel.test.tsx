import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { AiMigrationFixDiff, AiMigrationVerification } from '@/types/project/ai-migration'

import { makeMigrationRun, RUN_TIME, samplePatch } from '../testFixtures'
import { useMigrationStages } from '../useMigrationStages'
import VerificationPanel from './VerificationPanel'
function Session({ status }: { status: 'SUCCEEDED' | 'RUNNING' }) {
  const stages = useMigrationStages('project-1', 'run-1', status === 'SUCCEEDED', false)
  return (
    <VerificationPanel
      projectId="project-1"
      version="current"
      stages={stages}
      migrationRun={makeMigrationRun({ status })}
    />
  )
}

import panelStyles from '../index.module.scss'

const api = vi.hoisted(() => ({
  create: vi.fn(),
  cancel: vi.fn(),
  result: vi.fn(),
  list: vi.fn(),
  downloadUrl: vi.fn(
    (verifyRunId: string, kind: string) =>
      `/api/ai-migrations/verifications/${verifyRunId}/artifacts/${kind}/download`
  ),
  fixDiff: vi.fn(),
  reports: vi.fn()
}))
vi.mock('@/api/project/task', () => ({ cancelProjectTask: api.cancel }))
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
  getVerificationResult: api.result,
  getMigrationOptimizations: async () => [],
  createMigrationVerification: api.create,
  getMigrationVerifications: api.list,
  getMigrationVerificationArtifactDownloadUrl: api.downloadUrl,
  getVerificationFixDiff: api.fixDiff,
  getVerificationReports: api.reports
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
  api.result.mockResolvedValue({ targets: [] })
  api.list.mockResolvedValue([])
  api.create.mockResolvedValue({ id: 'verify-task-1', status: 'PENDING' })
  api.fixDiff.mockResolvedValue({ hasFixes: false })
  api.reports.mockResolvedValue([])
})

function render(runStatus: 'SUCCEEDED' | 'RUNNING' = 'SUCCEEDED') {
  return renderWithQueryClient(<Session status={runStatus} />)
}

it('omits focused review without a repair or a report', async () => {
  api.list.mockResolvedValue([makeVerification()])
  render()
  await screen.findByText('验证通过')
  await waitFor(() => expect(api.fixDiff).toHaveBeenCalled())
  expect(screen.queryByRole('button', { name: '专注审阅' })).toBeNull()
  expect(screen.queryByLabelText('验证报告')).toBeNull()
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

it('opens the live verification log in a new tab', async () => {
  api.list.mockResolvedValue([
    makeVerification({ status: 'RUNNING', summary: null, finishedAt: null })
  ])
  render()
  expect(await screen.findByText('验证进行中')).toBeVisible()
  const link = screen.getByRole('link', { name: '查看实时日志' })
  expect(link).toHaveAttribute('href', '/projects/project-1/tasks/verify-task-1/logs')
  expect(link).toHaveAttribute('target', '_blank')
  expect(link).toHaveAttribute('rel', 'noopener noreferrer')
})

it('keeps current and previous task links distinct and skips missing tasks', async () => {
  api.list.mockResolvedValue([
    makeVerification(),
    makeVerification({ id: 'past', taskId: 'past-task' }),
    makeVerification({ id: 'without-task', taskId: null })
  ])
  render()
  const links = await screen.findAllByRole('link', { name: '查看日志' })
  expect(links.map((link) => link.getAttribute('href'))).toEqual([
    '/projects/project-1/tasks/past-task/logs'
  ])
  for (const link of links) expect(link).toHaveAttribute('target', '_blank')
  await userEvent.click(screen.getByRole('button', { name: '执行记录' }))
  const current = await screen.findByRole('link', { name: /查看(完整|诊断)日志/ })
  expect(current).toHaveAttribute('target', '_blank')
  expect(current).toHaveAttribute('href', '/projects/project-1/tasks/verify-task-1/logs')
})

it('waits for a real task before exposing a log link', async () => {
  api.list.mockResolvedValue([
    makeVerification({ taskId: null, status: 'PENDING', summary: null, finishedAt: null })
  ])
  render()
  expect(await screen.findByText('正在等待任务输出…')).toBeVisible()
  expect(screen.queryByRole('link', { name: /日志/ })).toBeNull()
})

it('renders a passing summary with a step-1 style download dropdown', async () => {
  const user = userEvent.setup()
  api.list.mockResolvedValue([makeVerification()])
  render()
  expect(await screen.findByText('验证通过')).toBeInTheDocument()
  expect(screen.getByText(/4 个验证目标/)).toBeInTheDocument()
  expect(screen.getByText(/10 个测试用例全部通过/)).toBeInTheDocument()
  expect(screen.getByRole('heading', { name: '验证通过' })).toBeVisible()
  expect(screen.getByRole('button', { name: '验证结论' })).toHaveAttribute('aria-pressed', 'true')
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
  expect(screen.getByText(/测试用例通过 6，失败 1，跳过 3/)).toBeInTheDocument()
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

it('keeps focused review hidden when the repair contains no file diff', async () => {
  await renderWithFixes(makeFixDiff({ patch: ' ', files: [] }))
  await screen.findByText('验证修复')
  expect(screen.queryByRole('button', { name: '专注审阅' })).toBeNull()
})

it('opens focused review for the actual repair patch', async () => {
  await renderWithFixes()
  await userEvent.click(await screen.findByRole('button', { name: /代码变更/ }))
  await userEvent.click(await screen.findByRole('button', { name: '专注审阅' }))
  expect(await screen.findByRole('region', { name: '验证修复审查' })).toBeVisible()
  await userEvent.click(screen.getByRole('button', { name: '退出审阅' }))
  expect(screen.getByRole('button', { name: '验证结论' })).toBeVisible()
})

it('lists fix files and patch toggle when fixes exist without any publish button', async () => {
  await renderWithFixes()
  expect(await screen.findByText('验证修复')).toBeInTheDocument()
  await userEvent.click(screen.getByRole('button', { name: '验证结论' }))
  expect(
    screen.getByText(/构建验证修复了迁移缺陷.*AI_MIGRATION_VERIFY_TARGET_FAILED/)
  ).toBeVisible()
  expect(screen.getByText('src/main.c')).toBeInTheDocument()
  expect(screen.getByText('src/util.c')).toBeInTheDocument()
  expect(screen.getByText('查看补丁')).toBeInTheDocument()
  // 修复收尾已自动发布（OPTIMIZE_REPAIR 同款自动提交语义），面板不再提供手动发布入口
  expect(screen.queryByRole('button', { name: '发布修复' })).not.toBeInTheDocument()
})

it('opens and closes the saved verification patch without offering manual publication', async () => {
  await renderWithFixes()
  const toggle = await screen.findByText('查看补丁')
  await userEvent.click(toggle)
  expect(toggle.closest('details')).toHaveAttribute('open')
  expect(screen.queryByRole('button', { name: /发布修复/ })).not.toBeInTheDocument()
  await userEvent.click(toggle)
  expect(toggle.closest('details')).not.toHaveAttribute('open')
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
  expect(await screen.findByLabelText('验证目标')).toBeInTheDocument()
  expect(screen.queryByRole('button', { name: '专注审阅' })).toBeNull()
  await user.click(screen.getByRole('button', { name: '查看验证报告' }))
  expect(await screen.findByText(/crc32 验证报告/)).toBeInTheDocument()
  await user.click(screen.getByRole('button', { name: '源码' }))
  const group = screen.getByRole('button', { name: /验证目标（1）/ })
  expect(screen.queryByRole('button', { name: /无需验证的迁移项/ })).toBeNull()
  await user.click(group)
  expect(screen.queryByRole('button', { name: '源码' })).toBeNull()
  await user.keyboard('{Enter}')
  expect(screen.getByRole('button', { name: '源码' })).toHaveAttribute('aria-pressed', 'true')
  await user.click(screen.getByRole('button', { name: '预览' }))
  await user.click(screen.getByText('覆盖率明细'))
  expect(await screen.findByText(/行覆盖 100%/)).toBeInTheDocument()
  expect(screen.queryByText(/crc32 验证报告/)).toBeNull()
  await user.click(screen.getByRole('button', { name: '查看验证报告' }))
  expect(screen.queryByText(/行覆盖 100%/)).toBeNull()
  await user.click(screen.getByRole('button', { name: '收起验证报告' }))
  expect(screen.queryByText(/crc32 验证报告/)).toBeNull()
})

it('sorts failures first, expands them independently and keeps skipped entries separate', async () => {
  api.list.mockResolvedValue([makeVerification({ summary: { verifyStatus: 'FAIL' } })])
  api.result.mockResolvedValue({
    targets: [
      {
        name: 'math',
        status: 'PASS',
        entryCount: 21,
        caseStats: { passed: 2, failed: 0, skipped: 0 },
        coverage: { line: 92.45, branch: 76.32 }
      },
      { name: 'crc', status: 'FAILED', reason: '链接失败' }
    ],
    skipped: [
      { id: 'CMakeLists.txt:47', status: 'NO_WORK_NEEDED' },
      { id: 'other', status: 'BLOCKED' }
    ]
  })
  render()
  expect(await screen.findByText('链接失败')).toBeVisible()
  const [first, second] = screen.getAllByRole('button', { name: /math|crc/ })
  expect(first).toHaveTextContent('crc')
  expect(second).toHaveAttribute('aria-expanded', 'false')
  expect(screen.queryByText('结论行')).toBeNull()
  await userEvent.click(screen.getByText('全部展开'))
  expect(screen.getByText('92.45%')).toBeVisible()
  expect(screen.getByText('76.32%')).toBeVisible()
  await userEvent.click(first)
  expect(screen.queryByText('链接失败')).toBeNull()
  await userEvent.click(screen.getByText('全部收起'))
  expect(second).toHaveAttribute('aria-expanded', 'false')
  const targets = screen.getByRole('button', { name: /验证目标（2）/ })
  const unneeded = screen.getByRole('button', { name: /无需验证的迁移项（1）/ })
  const other = screen.getByRole('button', { name: /未验证的迁移项（1）/ })
  expect(targets).toHaveAttribute('aria-expanded', 'true')
  expect(unneeded).toHaveAttribute('aria-expanded', 'false')
  expect(other).toHaveAttribute('aria-expanded', 'false')
  await userEvent.click(targets)
  expect(screen.queryByRole('button', { name: '全部展开' })).toBeNull()
  expect(second).not.toBeVisible()
  await userEvent.click(unneeded)
  expect(screen.getByText('CMakeLists.txt:47')).toBeVisible()
  expect(screen.getByText('other')).not.toBeVisible()
  await userEvent.click(targets)
  expect(second).toBeVisible()
  expect(second).toHaveAttribute('aria-expanded', 'false')
  expect(unneeded).toHaveAttribute('aria-expanded', 'true')
  await userEvent.click(other)
  expect(screen.getByText('other')).toBeVisible()
})

it('uses archived evidence on failure without querying the current report or repair', async () => {
  api.list.mockResolvedValue([
    makeVerification({ status: 'FAILED', summary: { failureReason: '编译异常' } })
  ])
  api.result.mockResolvedValue({
    targets: [{ name: 'lib', status: 'FAIL', reason: '链接失败', caseStats: { failed: 1 } }]
  })
  render()
  expect(await screen.findByText('链接失败')).toBeVisible()
  expect(screen.getByText('验证失败')).toBeVisible()
  expect(api.fixDiff).not.toHaveBeenCalled()
  expect(api.reports).not.toHaveBeenCalled()
})
it('opens review from a real repair file and keeps unrelated files as text', async () => {
  api.result.mockResolvedValue({
    targets: [
      {
        name: 'math',
        status: 'PASS',
        reflow: {
          repaired: true,
          reason: '边界修复',
          rounds: 2,
          files: ['source/b/main.c', 'other.c']
        }
      }
    ]
  })
  await renderWithFixes()
  expect(await screen.findByText('已自动修复 · 2 轮')).toBeVisible()
  expect(screen.queryByRole('button', { name: '审阅 other.c' })).toBeNull()
  await userEvent.click(await screen.findByRole('button', { name: '审阅 source/b/main.c' }))
  expect(screen.getByRole('region', { name: '验证修复审查' })).toHaveTextContent('b/main.c')
})
it('loads historical details on expansion and keeps current reports out of history', async () => {
  api.list.mockResolvedValue([
    makeVerification(),
    makeVerification({
      id: 'old-v',
      taskId: null,
      summary: {
        verifiedHead: 'verify-base',
        verifyEndHead: 'verify-head',
        verifyStatus: 'PARTIAL',
        reportPublication: { status: 'FAILED', reason: '发布冲突' }
      }
    })
  ])
  api.result.mockImplementation(async (id: string) => ({
    targets: id === 'old-v' ? [{ name: 'old-lib' }] : []
  }))
  api.fixDiff.mockImplementation(async (id: string) =>
    id === 'old-v' ? makeFixDiff() : { hasFixes: false }
  )
  render()
  await screen.findByText('验证历史')
  expect(api.result).toHaveBeenCalledTimes(1)
  await userEvent.click(screen.getByText('old-v'))
  expect(await screen.findByText('old-lib')).toBeVisible()
  expect(await screen.findByText('查看补丁')).toBeVisible()
  expect(screen.getByText('发布冲突')).toBeVisible()
  expect(api.reports).toHaveBeenCalledTimes(1)
})
it('confirms interruption, retries after an error and waits for the verification record', async () => {
  api.list.mockResolvedValue([makeVerification({ status: 'RUNNING', summary: null })])
  api.cancel
    .mockRejectedValueOnce(new Error())
    .mockResolvedValue({ id: 'verify-task-1', projectId: 'project-1', status: 'CANCELLED' })
  render()
  const user = userEvent.setup()
  await user.click(await screen.findByRole('button', { name: '中断验证' }))
  expect(api.cancel).not.toHaveBeenCalled()
  await user.click(await screen.findByRole('button', { name: '确认中断' }))
  expect(await screen.findByText(/中断验证失败/)).toBeVisible()
  await user.click(await screen.findByRole('button', { name: '中断验证' }))
  await user.click(await screen.findByRole('button', { name: '确认中断' }))
  expect(await screen.findByText('正在确认中断结果')).toBeVisible()
  expect(api.cancel).toHaveBeenLastCalledWith('verify-task-1', { suppressErrorToast: true })
  expect(screen.queryByRole('button', { name: '重新验证' })).toBeNull()
})
