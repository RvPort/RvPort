import { type ReactNode, useEffect, useEffectEvent } from 'react'
import { act, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { createEvaluationReport } from '@/test/evaluation-report-fixtures'
import { renderWithQueryClient } from '@/test/test-utils'
import type { ProjectEvaluationReport } from '@/types/project'

import AssessmentReport from '.'
const api = vi.hoisted(() => ({
  getProjectEvaluationReport: vi.fn(),
  getProjectEvaluationReports: vi.fn(),
  getAssessmentConfirmations: vi.fn()
}))
vi.mock('@/api/project/assessment-report', () => ({
  ...api,
  getProjectEvaluationReportDownloadUrl: (id: string, format: string) =>
    `/api/reports/${id}/download?format=${format}`
}))
vi.mock('@/api/project/assessment-review', () => api)
vi.mock('./components/AssessmentWorkspace', () => ({
  default: function CurrentWorkspace({
    live,
    onFooterChange
  }: {
    live: boolean
    onFooterChange?: (footer: ReactNode) => void
  }) {
    useEffect(() => {
      onFooterChange?.(<div>当前报告底栏</div>)
      return () => onFooterChange?.(undefined)
    }, [onFooterChange])
    return live ? <div>当前报告工作区</div> : null
  }
}))
vi.mock('./components/AssessmentReviewBrowser', () => ({
  default: ({ reportId, readOnly }: { reportId: string; readOnly: boolean }) => (
    <div>
      报告条目 {reportId} · {readOnly ? '只读' : '可复核'}
    </div>
  )
}))
vi.mock('@/api/project/build-validation', () => ({
  getProjectTask: vi.fn(async () => ({ message: '报告任务进度' }))
}))
vi.mock('@/components/BaseDrawer', () => ({
  default: function Drawer({
    visible,
    title,
    children,
    extra,
    footer,
    onClose,
    afterOpenChange
  }: {
    visible: boolean
    title: ReactNode
    children: ReactNode
    extra?: ReactNode
    footer?: ReactNode
    onClose: () => void
    afterOpenChange?: (open: boolean) => void
  }) {
    const notify = useEffectEvent((open: boolean) => afterOpenChange?.(open))
    useEffect(() => {
      notify(visible)
    }, [visible])
    return visible ? (
      <div>
        {title}
        {extra}
        {children}
        {footer}
        <button onClick={onClose}>关闭报告</button>
      </div>
    ) : null
  }
}))
const historical = createEvaluationReport({ id: 'report-old', sourceRevisionId: 'source-old' })
function setup() {
  const onClose = vi.fn()
  const tree = (visible = true) => (
    <ConfigProvider theme={{ token: { motion: false } }}>
      <AssessmentReport projectId="project-1" visible={visible} onClose={onClose} />
    </ConfigProvider>
  )
  return { onClose, tree, ...renderWithQueryClient(tree()) }
}
beforeEach(() => {
  vi.clearAllMocks()
  api.getProjectEvaluationReport.mockResolvedValue(historical)
  api.getProjectEvaluationReports.mockResolvedValue({
    items: [historical],
    total: 1,
    page: 1,
    pageSize: 20,
    hasMore: false
  })
  api.getAssessmentConfirmations.mockResolvedValue({
    items: [],
    total: 0,
    page: 1,
    pageSize: 20,
    hasMore: false
  })
})
describe('real report history navigation', () => {
  it('opens only the selected report and keeps its browser read-only without a current footer', async () => {
    const user = userEvent.setup()
    setup()
    await user.click(screen.getByRole('button', { name: '查看历史记录' }))
    await user.click(await screen.findByRole('button', { name: '查看' }))
    expect(await screen.findByText('报告条目 report-old · 只读')).toBeInTheDocument()
    expect(api.getProjectEvaluationReport).toHaveBeenCalledWith('report-old')
    expect(screen.getByRole('link', { name: '生成日志' })).toHaveAttribute(
      'href',
      '/projects/project-1/tasks/task-current/logs'
    )
    expect(screen.queryByText('当前报告底栏')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重新生成报告' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: '下载 JSON' })).toHaveAttribute(
      'href',
      '/api/reports/report-old/download?format=JSON'
    )
    await user.click(screen.getByRole('button', { name: '返回历史记录' }))
    await user.click(screen.getByRole('button', { name: '返回当前概览' }))
    expect(screen.getByText('当前报告工作区')).toBeInTheDocument()
  })
  it('retries a failed historical record without rendering current data', async () => {
    api.getProjectEvaluationReport
      .mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValue(historical)
    const user = userEvent.setup()
    setup()
    await user.click(screen.getByRole('button', { name: '查看历史记录' }))
    await user.click(await screen.findByRole('button', { name: '查看' }))
    expect(await screen.findByText('报告记录加载失败')).toBeInTheDocument()
    expect(screen.queryByText('当前报告工作区')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByText('报告条目 report-old · 只读')).toBeInTheDocument()
    expect(api.getProjectEvaluationReport.mock.calls).toEqual([['report-old'], ['report-old']])
  })
  it.each(['RUNNING', 'FAILED'] as const)(
    'opens the selected %s task log without a review workspace',
    async (status) => {
      api.getProjectEvaluationReport.mockResolvedValue({
        ...historical,
        status,
        taskId: 'historical-task'
      })
      const user = userEvent.setup()
      setup()
      await user.click(screen.getByRole('button', { name: '查看历史记录' }))
      await user.click(await screen.findByRole('button', { name: '查看' }))
      expect(await screen.findByRole('link', { name: '生成日志' })).toHaveAttribute(
        'href',
        '/projects/project-1/tasks/historical-task/logs'
      )
      expect(screen.getByRole('button', { name: '执行记录' })).toHaveAttribute(
        'aria-expanded',
        'true'
      )
      expect(await screen.findByText('报告任务进度')).toBeVisible()
      expect(screen.queryByText(/报告条目/)).not.toBeInTheDocument()
      expect(screen.queryByRole('link', { name: '下载 JSON' })).not.toBeInTheDocument()
    }
  )
  it('preserves historical list pagination through detail and back navigation', async () => {
    const records = Array.from({ length: 41 }, (_, i) =>
      createEvaluationReport({ id: `record-${i + 1}` })
    )
    api.getProjectEvaluationReports.mockImplementation(async (_p, params) => ({
      items: records.slice((params.page - 1) * 20, params.page * 20),
      total: 41,
      page: params.page,
      pageSize: 20,
      hasMore: params.page < 3
    }))
    api.getProjectEvaluationReport.mockImplementation(async (id) =>
      records.find((item) => item.id === id)
    )
    const user = userEvent.setup()
    setup()
    await user.click(screen.getByRole('button', { name: '查看历史记录' }))
    await screen.findByTitle('record-1')
    await user.click(screen.getByTitle('2'))
    const row = (await screen.findByTitle('record-21')).closest('tr')!
    await user.click(within(row).getByRole('button', { name: '查看' }))
    await screen.findByText('报告条目 record-21 · 只读')
    await user.click(screen.getByRole('button', { name: '返回历史记录' }))
    expect(screen.getByTitle('record-21')).toBeVisible()
    expect(screen.queryByTitle('record-1')).not.toBeInTheDocument()
  })
  it('does not reopen the current view when a closing historical request finishes', async () => {
    let finish!: (value: ProjectEvaluationReport) => void
    api.getProjectEvaluationReport.mockReturnValue(
      new Promise((resolve) => {
        finish = resolve
      })
    )
    const user = userEvent.setup()
    const { tree, rerender, onClose } = setup()
    await user.click(screen.getByRole('button', { name: '查看历史记录' }))
    await user.click(await screen.findByRole('button', { name: '查看' }))
    await screen.findByText('正在读取报告记录')
    await user.click(screen.getByRole('button', { name: '关闭报告' }))
    expect(onClose).toHaveBeenCalledOnce()
    rerender(tree(false))
    await act(async () => finish(historical))
    expect(screen.queryByText(/报告条目/)).not.toBeInTheDocument()
    rerender(tree())
    await waitFor(() => expect(screen.getByText('当前报告工作区')).toBeVisible())
  })
})
