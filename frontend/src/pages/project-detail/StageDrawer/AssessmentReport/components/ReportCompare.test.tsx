import { screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { ProjectEvaluationReport } from '@/types/project'

import ReportCompare from './ReportCompare'

const api = vi.hoisted(() => ({
  compareReports: vi.fn(),
  getAssessmentConfirmations: vi.fn(),
  getProjectEvaluationReports: vi.fn()
}))
vi.mock('@/api/project/assessment-report', () => ({
  getProjectEvaluationReports: api.getProjectEvaluationReports
}))
vi.mock('@/api/project/assessment-review', () => ({
  getAssessmentConfirmations: api.getAssessmentConfirmations
}))
vi.mock('@/api/project/run-history', () => ({ compareReports: api.compareReports }))

it.each([true, false])(
  'enforces distinct successful reports and confirmation pairs for list mode %s',
  async (lists) => {
    const target = {
      projectId: 'p',
      id: 'new',
      reportType: 'EVALUATION',
      status: 'SUCCEEDED',
      generatedAt: '2026-12-21T10:00:00Z'
    } as ProjectEvaluationReport
    const other = { ...target, id: 'old' }
    const items = [
      target,
      other,
      { ...other, id: 'wrong', projectId: 'p2' },
      { ...other, id: 'broken', status: 'FAILED' }
    ]
    api.getProjectEvaluationReports.mockResolvedValue({ items, total: items.length })
    api.getAssessmentConfirmations.mockImplementation(async (id: string) => ({
      items: [
        {
          id: id + '-list',
          draftVersion: id === 'old' ? 4 : 8,
          itemCount: 2,
          confirmedAt: target.generatedAt
        }
      ],
      total: 1
    }))
    api.compareReports.mockResolvedValue({ id: 'task' })
    const user = userEvent.setup()
    renderWithQueryClient(<ReportCompare target={target} />)
    const start = screen.getByRole('button', { name: '开始对比' })
    expect(start).toBeDisabled()
    await user.click(screen.getByRole('combobox', { name: '基准报告' }))
    const old = await screen.findByText(/· old$/)
    expect(screen.queryByText(/· (broken|wrong)$/)).not.toBeInTheDocument()
    await user.click(old)
    if (lists) {
      await user.click(screen.getByRole('radio', { name: '已确认的修复清单' }))
      expect(start).toBeDisabled()
      await user.click(await screen.findByRole('combobox', { name: '基准清单' }))
      await user.click(await screen.findByText(/版本 4 ·/))
      expect(start).toBeDisabled()
      await user.click(screen.getByRole('combobox', { name: '目标清单' }))
      await user.click(await screen.findByText(/版本 8 ·/))
    }
    await waitFor(() => expect(start).toBeEnabled())
    await user.click(start)
    await screen.findByRole('link', { name: '查看完整日志' })
    expect(api.compareReports).toHaveBeenCalledExactlyOnceWith(
      'new',
      lists
        ? {
            basis: 'CONFIRMED_FIX_LIST',
            baseReportId: 'old',
            baseConfirmationId: 'old-list',
            targetConfirmationId: 'new-list'
          }
        : { basis: 'REPORT_FACTS', baseReportId: 'old' }
    )
  }
)
