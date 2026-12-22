import { MemoryRouter, useLocation } from 'react-router'
import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import {
  confirmationDetail,
  confirmedFix,
  confirmedItem
} from '@/test/assessment-confirmation-fixtures'
import { createAssessmentLatest, createAssessmentRun } from '@/test/assessment-review-fixtures'
import { renderWithQueryClient } from '@/test/test-utils'
import type { ProjectOverview } from '@/types/project'

import { ProjectOverviewContext } from '../../ProjectOverviewContext'
import { migrationReviewHistoryState } from '../../projectView'
import ManualRepair from '.'
import ConfirmedRepairEntry from './ConfirmedRepairEntry'
const api = vi.hoisted(() => ({ getAssessmentLatest: vi.fn(), getAssessmentConfirmation: vi.fn() }))
vi.mock('@/api/project/assessment-review', () => api)
vi.mock('@/components/BaseDrawer', () => ({
  default: ({
    children,
    extra,
    title
  }: {
    children: React.ReactNode
    extra?: React.ReactNode
    title: React.ReactNode
  }) => (
    <div>
      <header>{title}</header>
      {extra}
      {children}
    </div>
  )
}))
vi.mock('./AiMigrationFlow', () => ({
  default: () => <input aria-label="迁移视图" />
}))
vi.mock('../../MigrationRun', () => ({
  default: ({ activeSourceId, readOnly }: { activeSourceId?: string; readOnly?: boolean }) => (
    <div data-source-id={activeSourceId} data-read-only={readOnly}>
      文件审阅
    </div>
  )
}))
beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  api.getAssessmentLatest.mockResolvedValue(createAssessmentLatest())
  api.getAssessmentConfirmation.mockResolvedValue(confirmationDetail())
})
function render() {
  const onStageChange = vi.fn()
  return {
    onStageChange,
    ...renderWithQueryClient(
      <ConfirmedRepairEntry
        projectId="project-1"
        visible
        onClose={vi.fn()}
        onStageChange={onStageChange}
      />
    )
  }
}

it('opens the confirmed list on demand and restores the mounted workflow and focus', async () => {
  renderWithQueryClient(
    <MemoryRouter>
      <ManualRepair projectId="project-1" visible onClose={vi.fn()} />
    </MemoryRouter>
  )
  const workflow = screen.getByRole('textbox', { name: '迁移视图' })
  expect(api.getAssessmentLatest).not.toHaveBeenCalled()
  await userEvent.click(screen.getByRole('button', { name: '人工修复' }))
  expect(workflow).not.toBeVisible()
  expect(await screen.findByText('请先确认当前版本的待修复清单。')).toBeVisible()
  expect(screen.queryByRole('button', { name: '运行历史' })).toBeNull()
  await userEvent.click(screen.getByRole('button', { name: '返回 AI 迁移流程' }))
  expect(workflow).toBeVisible()
  expect(screen.getByRole('button', { name: '人工修复' })).toHaveFocus()
  expect(screen.queryByRole('region', { name: '已确认清单' })).toBeNull()
})

it('returns a result opened from run history to the history view', async () => {
  function Location() {
    return <output>{useLocation().pathname + useLocation().search}</output>
  }
  renderWithQueryClient(
    <MemoryRouter
      initialEntries={[
        {
          pathname: '/projects/project-1/workflow/manual/runs/run-1',
          search: '?view=review',
          state: migrationReviewHistoryState
        }
      ]}
    >
      <ManualRepair projectId="project-1" migrationRunId="run-1" visible onClose={vi.fn()} />
      <Location />
    </MemoryRouter>
  )
  expect(await screen.findByText('文件审阅')).toBeVisible()
  const back = screen.getByRole('button', { name: '返回运行历史' })
  expect(back.closest('header')).toHaveTextContent('迁移修复')
  expect(screen.queryByRole('button', { name: '运行历史' })).not.toBeInTheDocument()
  await userEvent.click(back)
  expect(screen.getByText('/projects/project-1/workflow/manual?view=history')).toBeVisible()
})

it('returns from the history list through the drawer title', async () => {
  function Location() {
    const { pathname, search } = useLocation()
    return <output>{pathname + search}</output>
  }
  renderWithQueryClient(
    <MemoryRouter initialEntries={['/projects/project-1/workflow/manual?view=history']}>
      <ManualRepair visible onClose={vi.fn()} />
      <Location />
    </MemoryRouter>
  )
  const back = screen.getByRole('button', { name: '返回迁移修复' })
  expect(back.closest('header')).toHaveTextContent('迁移修复 · 运行历史')
  expect(screen.queryByRole('button', { name: '人工修复' })).toBeNull()
  await userEvent.click(back)
  expect(screen.getByText('/projects/project-1/workflow/manual', { exact: true })).toBeVisible()
  expect(screen.getByRole('button', { name: '运行历史' })).toBeVisible()
})
it.each([
  ['BASELINE_PENDING', false],
  ['EDITING', true],
  ['RECOVERY_REQUIRED', true]
] as const)('uses the confirmed source when the workspace is %s', async (state, readOnly) => {
  const overview = {
    currentContext: { activeSourceRevision: { id: 'source-confirmed' } },
    sourceWorkspace: {
      state,
      baselineRevisionId: 'source-confirmed',
      headRevisionId: 'source-candidate'
    }
  } as ProjectOverview
  renderWithQueryClient(
    <MemoryRouter
      initialEntries={['/projects/project-1/workflow/manual/runs/run-1?view=review&readOnly=1']}
    >
      <ProjectOverviewContext.Provider
        value={{
          projectId: 'project-1',
          data: overview,
          isLoading: false,
          isFetching: false,
          isError: false,
          refetch: vi.fn()
        }}
      >
        <ManualRepair projectId="project-1" migrationRunId="run-1" visible onClose={vi.fn()} />
      </ProjectOverviewContext.Provider>
    </MemoryRouter>
  )
  const review = await screen.findByText('文件审阅')
  expect(review).toHaveAttribute('data-source-id', 'source-confirmed')
  expect(review).toHaveAttribute('data-read-only', String(readOnly))
})

describe('real repair entry', () => {
  const report = createAssessmentRun({ draftVersion: 3 })
  const latest = createAssessmentLatest({
    freshness: 'CURRENT',
    currentReport: report,
    currentFixList: confirmedFix()
  })
  const empty = confirmedFix({ itemCount: 0, reasonCode: 'CONFIRMED_EMPTY' })
  const submitSource = '提交修复后的源码'

  it('ignores local confirmation flags and redirects an unconfirmed draft', async () => {
    localStorage.setItem('rvport:assessment-workspace-confirmed:project-1', 'true')
    const { onStageChange } = render()
    expect(await screen.findByText('请先确认当前版本的待修复清单。')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: submitSource })).not.toBeInTheDocument()
    expect(api.getAssessmentConfirmation).not.toHaveBeenCalled()
    await userEvent.click(screen.getByRole('button', { name: '前往结果评估' }))
    expect(onStageChange).toHaveBeenCalledWith('report')
  })
  it('opens build validation for an explicitly confirmed empty current baseline', async () => {
    api.getAssessmentLatest.mockResolvedValue({ ...latest, currentFixList: empty })
    const { onStageChange } = render()
    await userEvent.click(await screen.findByRole('button', { name: '前往构建验证' }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('build')
    expect(screen.queryByRole('button', { name: submitSource })).not.toBeInTheDocument()
    expect(api.getAssessmentConfirmation).not.toHaveBeenCalled()
  })
  it.each([
    { freshness: 'STALE' },
    { currentReport: null },
    { currentReport: { ...report, sourceRevisionId: 'previous' } },
    { currentFixList: { ...empty, reportId: 'previous' } },
    { currentFixList: { ...empty, draftVersion: 2 } },
    { currentFixList: { ...empty, available: false } }
  ])(
    'returns an obsolete or unavailable empty confirmation to assessment (%j)',
    async (override) => {
      api.getAssessmentLatest.mockResolvedValue({ ...latest, currentFixList: empty, ...override })
      const { onStageChange } = render()
      await userEvent.click(await screen.findByRole('button', { name: '前往结果评估' }))
      expect(onStageChange).toHaveBeenCalledExactlyOnceWith('report')
      expect(screen.queryByText('当前已确认无需修复。')).not.toBeInTheDocument()
      expect(screen.queryByRole('button', { name: submitSource })).not.toBeInTheDocument()
      expect(api.getAssessmentConfirmation).not.toHaveBeenCalled()
    }
  )
  it('opens source management only after verifying the current nonempty snapshot', async () => {
    api.getAssessmentLatest.mockResolvedValue(latest)
    const { onStageChange } = render()
    expect(await screen.findByText('待修复 1 项')).toBeInTheDocument()
    expect(screen.queryByText(/独立的知识库扫描输入/)).not.toBeInTheDocument()
    expect(api.getAssessmentConfirmation).toHaveBeenCalledWith('report-1', 'confirmation-1', {
      page: 1,
      pageSize: 20,
      scope: 'TO_FIX'
    })
    expect(screen.queryByRole('button', { name: /开始修复|生成补丁/ })).not.toBeInTheDocument()
    expect(screen.getByText('确认快照问题')).toBeVisible()
    expect(screen.getByText('src/main.c:2')).toBeVisible()
    expect(screen.queryByText('确认时证据')).not.toBeInTheDocument()
    expect(screen.queryByText('AI 复核依据')).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '查看评估报告' }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('report')
    onStageChange.mockClear()
    expect(screen.queryByRole('button', { name: '查看依赖分析' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: submitSource }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('assets')
  })
  it('keeps long lists paginated and shows findings without a file location', async () => {
    const item = confirmedItem()
    const entry = confirmationDetail({ itemCount: 21, total: 21 })
    api.getAssessmentLatest.mockResolvedValue({
      ...latest,
      currentFixList: confirmedFix({ itemCount: 21 })
    })
    api.getAssessmentConfirmation.mockImplementation((_report, _confirmation, { page }) =>
      Promise.resolve(
        page === 1
          ? entry
          : {
              ...entry,
              page,
              items: [
                {
                  ...item,
                  snapshot: { ...item.snapshot, title: '项目级问题', relative_path: null }
                }
              ]
            }
      )
    )
    render()
    await userEvent.click(await screen.findByTitle('2'))
    expect(await screen.findByText('项目级问题')).toBeVisible()
    expect(screen.queryByText('src/main.c:2')).not.toBeInTheDocument()
    expect(screen.queryByText('原始证据')).not.toBeInTheDocument()
  })
  it('uses the assessment labels for confirmed scanner findings', async () => {
    const item = confirmedItem()
    const titles = ['Build Selection Unknown', 'Test Selection Unknown']
    api.getAssessmentLatest.mockResolvedValue({
      ...latest,
      currentFixList: confirmedFix({ itemCount: 2 })
    })
    api.getAssessmentConfirmation.mockResolvedValue(
      confirmationDetail({
        itemCount: 2,
        total: 2,
        items: titles.map((title) => ({
          ...item,
          itemId: title,
          snapshot: { ...item.snapshot, title }
        }))
      })
    )
    render()
    expect(await screen.findByText('构建选择条件待确认')).toBeVisible()
    expect(screen.getByText('测试选择条件待确认')).toBeVisible()
  })
  it('opens dependency analysis from a dependency finding', async () => {
    api.getAssessmentLatest.mockResolvedValue(latest)
    const item = confirmedItem()
    api.getAssessmentConfirmation.mockResolvedValue(
      confirmationDetail({
        items: [{ ...item, snapshot: { ...item.snapshot, source_type: 'DEPENDENCY_RESULT' } }]
      })
    )
    const { onStageChange } = render()
    await userEvent.click(await screen.findByRole('button', { name: '查看依赖分析' }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('rv-dependency-analysis')
  })
  it.each([
    { availableForCurrentWorkflow: false },
    { confirmationId: 'previous' },
    { reportId: 'another' },
    { draftVersion: 2 },
    { itemCount: 0 }
  ])('rejects a stale or mismatched detail (%j)', async (override) => {
    api.getAssessmentLatest.mockResolvedValue(latest)
    api.getAssessmentConfirmation.mockResolvedValue(confirmationDetail(override))
    const { onStageChange } = render()
    expect(await screen.findByText('该确认清单已失效，请重新核对当前版本。')).toBeInTheDocument()
    expect(screen.queryByText('确认时证据')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: submitSource })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '前往结果评估' }))
    expect(onStageChange).toHaveBeenCalledExactlyOnceWith('report')
  })
  it('offers only retry until the detail can be verified', async () => {
    api.getAssessmentLatest.mockResolvedValue(latest)
    api.getAssessmentConfirmation.mockRejectedValueOnce(new Error('offline'))
    render()
    const retry = await screen.findByRole('button', { name: '重试确认清单' })
    expect(screen.queryByRole('button', { name: submitSource })).not.toBeInTheDocument()
    await userEvent.click(retry)
    expect(await screen.findByRole('button', { name: submitSource })).toBeInTheDocument()
  })
  it('offers retry when qualification fails', async () => {
    api.getAssessmentLatest
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValue(createAssessmentLatest())
    render()
    await userEvent.click(await screen.findByRole('button', { name: '重新读取清单' }))
    await waitFor(() => expect(api.getAssessmentLatest).toHaveBeenCalledTimes(2))
  })
})
