import { type ReactNode, useState } from 'react'
import { MemoryRouter } from 'react-router'
import { screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { ConfigProvider } from 'antd'
import { AxiosError } from 'axios'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import {
  createReviewItem,
  createReviewPage,
  createSourceContext,
  createSourceNode
} from '@/test/assessment-review-browser-fixtures'
import { renderWithQueryClient } from '@/test/test-utils'

import AssessmentReviewBrowser from './AssessmentReviewBrowser'
const api = vi.hoisted(() => ({
  confirmAssessmentFixList: vi.fn(),
  addAssessmentManualItem: vi.fn(),
  patchAssessmentReviewItems: vi.fn(),
  getAssessmentReviewItems: vi.fn(),
  getAssessmentReviewItem: vi.fn(),
  getAssessmentSourceFiles: vi.fn(),
  searchReportSource: vi.fn(),
  getAssessmentSourceContext: vi.fn()
}))
vi.mock('@/api/project/assessment-review', () => api)
vi.mock('./AssessmentSourceEditor', () => ({
  default: ({
    value,
    firstLine,
    showSelectionAction,
    issues,
    defaultAppearance,
    theme,
    highlightedStatus,
    highlightedLine,
    revealLine,
    revealRequest,
    onSelectionChange,
    onOpenForm
  }: {
    value: string
    firstLine: number
    showSelectionAction: boolean
    issues: Array<{ id: string; line: number }>
    defaultAppearance?: boolean
    theme?: string
    highlightedStatus?: string
    highlightedLine?: number
    revealLine?: number
    revealRequest?: number
    onSelectionChange: (value: {
      code: string
      line: number
      startColumn: number
      endLine: number
      endColumn: number
    }) => void
    onOpenForm: () => void
  }) => (
    <div
      data-testid="fixed-source"
      data-first-line={firstLine}
      data-default-appearance={String(defaultAppearance)}
      data-theme={theme}
      data-highlight-status={highlightedStatus}
      data-highlight-line={highlightedLine}
      data-reveal-line={revealLine}
      data-reveal-request={revealRequest}
    >
      {value}
      <span data-testid="file-markers">{JSON.stringify(issues)}</span>
      {showSelectionAction ? (
        <>
          <button
            onClick={() => {
              const code = value.split('\n')[0]
              onSelectionChange({
                code,
                line: 1,
                startColumn: 1,
                endLine: 1,
                endColumn: code.length + 1
              })
            }}
          >
            选取源码片段
          </button>
          <button onClick={onOpenForm}>添加待修复项</button>
        </>
      ) : null}
    </div>
  )
}))
const render = () =>
  renderWithQueryClient(
    <ConfigProvider theme={{ token: { motion: false } }}>
      <AssessmentReviewBrowser qualificationFresh reportId="report-1" sourceRevisionId="source-1" />
    </ConfigProvider>
  )
function DrawerFooterHost({
  active = true,
  readOnly = false
}: {
  active?: boolean
  readOnly?: boolean
}) {
  const [footer, setFooter] = useState<ReactNode>()
  return (
    <>
      <AssessmentReviewBrowser
        reportId="report-1"
        sourceRevisionId="source-1"
        active={active}
        readOnly={readOnly}
        qualificationFresh
        onFooterChange={setFooter}
      />
      <aside aria-label="抽屉底部">{footer}</aside>
    </>
  )
}
beforeEach(() => {
  vi.clearAllMocks()
  api.getAssessmentReviewItems.mockResolvedValue(createReviewPage())
  api.getAssessmentReviewItem.mockResolvedValue(createReviewItem())
  api.getAssessmentSourceFiles.mockResolvedValue({
    items: [createSourceNode()],
    total: 1,
    page: 1,
    pageSize: 50,
    hasMore: false
  })
  api.getAssessmentSourceContext.mockResolvedValue(createSourceContext())
})
describe('AI suggestion decisions', () => {
  const suggestion = {
    itemId: 'item-1',
    state: 'PROPOSED',
    verdict: 'REMOVE',
    reason: '条件分支已保护',
    reasonEn: '条件分支已保护',
    confidence: 0.8,
    sourceRefs: [] as string[],
    adjustment: null
  } as const
  it.each([
    ['REMOVE', '采纳并排除', 'ACCEPT_ENHANCEMENT'],
    ['KEEP', '采纳保留建议', 'ACCEPT_ENHANCEMENT'],
    ['ADJUST', '不采纳', 'OVERTURN_ENHANCEMENT'],
    ['INSERT', '确认新增', 'CONFIRM_INSERT']
  ] as const)('submits a versioned %s decision once', async (verdict, label, action) => {
    const item = createReviewItem({ enhancement: { ...suggestion, verdict } })
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: [item] }))
    api.getAssessmentReviewItem.mockResolvedValue(item)
    api.patchAssessmentReviewItems.mockResolvedValue({ ...createReviewPage(), changedItems: [] })
    render()
    await userEvent.click(await screen.findByRole('button', { name: label }))
    await waitFor(() =>
      expect(api.patchAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        { expectedVersion: 3, items: [{ id: item.id, action }] },
        expect.any(String)
      )
    )
    expect(api.patchAssessmentReviewItems).toHaveBeenCalledTimes(1)
    await waitFor(() => expect(api.getAssessmentReviewItem.mock.calls.length).toBeGreaterThan(1))
  })
  it.each(['history', 'context', 'mismatch', 'version'])(
    'protects suggestion actions for %s',
    async (scenario) => {
      api.getAssessmentReviewItem.mockResolvedValue(
        createReviewItem({
          enhancement: { ...suggestion, itemId: scenario === 'mismatch' ? 'wrong' : 'item-1' },
          draftVersion: scenario === 'version' ? 4 : 3,
          contextValid: scenario !== 'context'
        })
      )
      renderWithQueryClient(<DrawerFooterHost readOnly={scenario === 'history'} />)
      expect(await screen.findByText(suggestion.reason)).toBeVisible()
      if (scenario === 'version')
        expect(screen.getByRole('button', { name: '采纳并排除' })).toBeDisabled()
      else expect(screen.queryByRole('button', { name: '采纳并排除' })).not.toBeInTheDocument()
      expect(api.patchAssessmentReviewItems).not.toHaveBeenCalled()
    }
  )
})

describe('real report review workbench', () => {
  it('switches the compact workbench panes and opens a selected file in the source pane', async () => {
    const user = userEvent.setup()
    render()
    const workspace = screen.getByRole('region', { name: '源码代码' }).parentElement
    const evidence = screen.getByRole('radio', { name: '问题依据' })
    const files = screen.getByRole('radio', { name: '文件' })

    expect(workspace).toHaveAttribute('data-active-pane', 'source')
    await user.click(evidence.closest('label')!)
    expect(workspace).toHaveAttribute('data-active-pane', 'evidence')
    await user.click(files.closest('label')!)
    expect(workspace).toHaveAttribute('data-active-pane', 'files')

    const tree = within(screen.getByRole('navigation', { name: '源码目录树' }))
    await user.click(await tree.findByRole('button', { name: /main\.c/ }))
    expect(workspace).toHaveAttribute('data-active-pane', 'source')
    expect(screen.getByRole('radio', { name: '源码' })).toHaveFocus()
  })

  it('filters migration state across pages and links to the associated migration run', async () => {
    const uncategorized = createReviewItem({ title: '尚未迁移的问题' })
    const settled = createReviewItem({
      id: 'settled',
      title: '跨页的已处理问题',
      originalSnapshot: { migrationState: 'MIGRATION_NO_WORK', migrationRunId: 'migration-1' }
    })
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) => {
      if (params.fileKey) return createReviewPage({ items: [] })
      if (params.pageSize !== 200) return createReviewPage({ items: [uncategorized], total: 201 })
      return createReviewPage({
        items: params.page === 2 ? [settled] : [uncategorized],
        total: 201,
        page: params.page,
        pageSize: 200
      })
    })
    renderWithQueryClient(
      <MemoryRouter>
        <ConfigProvider theme={{ token: { motion: false } }}>
          <AssessmentReviewBrowser
            projectId="project-1"
            reportId="report-1"
            sourceRevisionId="source-1"
          />
        </ConfigProvider>
      </MemoryRouter>
    )
    const user = userEvent.setup()
    const list = within(await screen.findByRole('region', { name: '报告全部问题' }))
    expect(await list.findByText('尚未迁移的问题')).toBeVisible()
    await user.click(list.getByRole('combobox', { name: '筛选迁移状态' }))
    await user.click(screen.getByText('无需迁移', { selector: '.ant-select-item-option-content' }))
    expect(
      await list.findByRole('link', { name: /查看迁移运行：跨页的已处理问题/ })
    ).toHaveAttribute('href', '/projects/project-1/workflow/manual/runs/migration-1?view=review')
    expect(list.queryByText('尚未迁移的问题')).not.toBeInTheDocument()
    expect(list.getByText(/筛选结果 1 项/)).toBeVisible()
    expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
      'report-1',
      expect.objectContaining({ page: 2, pageSize: 200, draftVersion: 3 }),
      expect.any(AbortSignal)
    )
  })

  it('retains selection on sorting but clears hidden issues when searching', async () => {
    const user = userEvent.setup()
    render()
    const first = await screen.findByRole('checkbox', { name: '选择问题：真实扫描问题' })
    await waitFor(() => expect(first).toBeEnabled())
    await user.click(first)
    expect(screen.getByTitle('跨页保留，最多 500 项')).toHaveTextContent('本页 1 · 其他页 0')
    await user.click(screen.getByRole('button', { name: '排序方向：升序' }))
    await waitFor(() =>
      expect(screen.getByRole('button', { name: '批量设为待修复' })).toBeEnabled()
    )
    await user.type(screen.getByLabelText('搜索报告问题'), '不同的问题{Enter}')
    await waitFor(() =>
      expect(screen.getByRole('button', { name: '批量设为待修复' })).toBeDisabled()
    )
    expect(api.patchAssessmentReviewItems).not.toHaveBeenCalled()
  })
  it('keeps sorting in the list heading and requests both sort directions', async () => {
    const user = userEvent.setup()
    render()
    const heading = screen.getByLabelText('问题列表表头')
    expect(within(heading).getByRole('combobox', { name: '问题排序' })).toBeInTheDocument()
    await user.click(within(heading).getByRole('button', { name: '排序方向：升序' }))
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ page: 1, sortOrder: 'desc' })
      )
    )
    await user.click(within(heading).getByRole('button', { name: '排序方向：降序' }))
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ page: 1, sortOrder: 'asc' })
      )
    )
    await user.click(within(heading).getByRole('combobox', { name: '问题排序' }))
    await user.click(screen.getByText('按路径', { selector: '.ant-select-item-option-content' }))
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ page: 1, sortBy: 'path', sortOrder: 'asc' })
      )
    )
  })
  it('preserves cross-page selection and sends one batch write, then refreshes global counts', async () => {
    const user = userEvent.setup()
    let version = 3
    const records = Array.from({ length: 12 }, (_, i) =>
      createReviewItem({
        id: `batch-${i}`,
        title: `批量问题${i}`,
        fileKey: null,
        relativePath: null,
        startLine: null
      })
    )
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) =>
      createReviewPage({
        items: records.slice(((params.page ?? 1) - 1) * 10, (params.page ?? 1) * 10),
        total: 12,
        draftVersion: version,
        draftSummary: {
          version,
          total: 12,
          pendingReviewCount: records.filter((item) => item.reviewState === 'PENDING_REVIEW')
            .length,
          toFixCount: records.filter((item) => item.reviewState === 'TO_FIX').length,
          excludedCount: 0,
          manualCount: 0
        }
      })
    )
    api.getAssessmentReviewItem.mockImplementation(async (_report, id) => ({
      ...records.find((item) => item.id === id),
      draftVersion: version
    }))
    api.patchAssessmentReviewItems.mockImplementation(async (_report, body) => {
      expect(body.expectedVersion).toBe(3)
      for (const item of body.items)
        records.find((record) => record.id === item.id)!.reviewState = 'TO_FIX'
      version++
      return {
        ...createReviewPage(),
        draftSummary: { ...createReviewPage().draftSummary, version },
        changedItems: []
      }
    })
    render()
    await user.click(await screen.findByRole('checkbox', { name: '选择问题：批量问题0' }))
    await user.click(screen.getByTitle('2'))
    await user.click(await screen.findByRole('checkbox', { name: '选择问题：批量问题10' }))
    expect(screen.getByTitle('跨页保留，最多 500 项')).toHaveTextContent('已选 2 项')
    await user.click(screen.getByRole('button', { name: '批量设为待修复' }))
    await waitFor(() =>
      expect(api.patchAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        {
          expectedVersion: 3,
          items: [
            { id: 'batch-0', action: 'INCLUDE' },
            { id: 'batch-10', action: 'INCLUDE' }
          ]
        },
        expect.any(String)
      )
    )
    await waitFor(() =>
      expect(screen.getByTitle('跨页保留，最多 500 项')).toHaveTextContent('已选 0 项')
    )
    expect(await screen.findByText('复核已保存。')).toBeInTheDocument()
    expect(screen.getByLabelText('全局问题统计')).toHaveTextContent('待修复 2')
  })

  it('keeps the supported issue filters and page selection', () => {
    render()
    const list = within(screen.getByRole('region', { name: '报告全部问题' }))
    expect(list.getByRole('checkbox', { name: '选择本页' })).toBeInTheDocument()
    expect(list.getByRole('searchbox', { name: '搜索报告问题' })).toBeInTheDocument()
    expect(list.getByRole('combobox', { name: '筛选问题状态' })).toBeInTheDocument()
    expect(list.getByRole('combobox', { name: '筛选迁移状态' })).toBeInTheDocument()
    expect(list.getByRole('combobox', { name: '筛选问题来源' })).toBeInTheDocument()
    expect(list.getByRole('combobox', { name: '筛选条目来源' })).toBeInTheDocument()
    expect(list.queryByRole('combobox', { name: '筛选风险级别' })).not.toBeInTheDocument()
    expect(list.queryByRole('searchbox', { name: '筛选问题类型' })).not.toBeInTheDocument()
  })

  it('opens batch exclusion directly and preserves the selection on cancel', async () => {
    const user = userEvent.setup()
    render()
    const actions = within(screen.getByRole('group', { name: '批量复核操作' }))
    const exclude = actions.getByRole('button', { name: '批量排除' })
    expect(exclude).toBeDisabled()
    const first = await screen.findByRole('checkbox', { name: '选择问题：真实扫描问题' })
    await waitFor(() => expect(first).toBeEnabled())
    await user.click(first)
    await user.click(exclude)
    const dialog = await screen.findByRole('dialog')
    expect(within(dialog).getByText('批量排除 1 项问题')).toBeInTheDocument()
    await user.click(within(dialog).getByRole('button', { name: /取\s*消/ }))
    expect(api.patchAssessmentReviewItems).not.toHaveBeenCalled()
    expect(screen.getByTitle('跨页保留，最多 500 项')).toHaveTextContent('已选 1 项')
  })

  it('restores selected issues directly from the batch controls', async () => {
    const user = userEvent.setup()
    const excluded = createReviewItem({ reviewState: 'EXCLUDED', restoreState: 'PENDING_REVIEW' })
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: [excluded] }))
    api.getAssessmentReviewItem.mockResolvedValue(excluded)
    api.patchAssessmentReviewItems.mockResolvedValue({ ...createReviewPage(), changedItems: [] })
    render()
    const actions = within(screen.getByRole('group', { name: '批量复核操作' }))
    const restore = actions.getByRole('button', { name: '批量恢复' })
    expect(restore).toBeDisabled()
    const first = await screen.findByRole('checkbox', { name: '选择问题：真实扫描问题' })
    await waitFor(() => expect(first).toBeEnabled())
    await user.click(first)
    await user.click(restore)
    await waitFor(() =>
      expect(api.patchAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        { expectedVersion: 3, items: [{ id: 'item-1', action: 'RESTORE' }] },
        expect.any(String)
      )
    )
  })

  it('requires an exclusion reason and keeps read-only reports from writing', async () => {
    const user = userEvent.setup()
    api.patchAssessmentReviewItems.mockResolvedValue({ ...createReviewPage(), changedItems: [] })
    render()
    const controls = await screen.findByLabelText('当前问题复核操作')
    await waitFor(() =>
      expect(within(controls).getByRole('button', { name: '排除' })).toBeEnabled()
    )
    await user.click(within(controls).getByRole('button', { name: '排除' }))
    await user.click(screen.getByRole('button', { name: '确认排除' }))
    expect(screen.getByText('请填写排除原因（最多 4000 字）。')).toBeInTheDocument()
    expect(api.patchAssessmentReviewItems).not.toHaveBeenCalled()
    await user.type(screen.getByLabelText('排除原因'), '已核对无需处理')
    await user.click(screen.getByRole('button', { name: '确认排除' }))
    await waitFor(() =>
      expect(api.patchAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        {
          expectedVersion: 3,
          items: [{ id: 'item-1', action: 'EXCLUDE', reason: '已核对无需处理' }]
        },
        expect.any(String)
      )
    )
  })

  it.each([
    ['PENDING_REVIEW', null, ['设为待修复', '排除']],
    ['TO_FIX', null, ['排除']],
    ['EXCLUDED', 'TO_FIX', ['修改排除原因', '恢复为待修复']],
    ['EXCLUDED', 'PENDING_REVIEW', ['设为待修复', '修改排除原因', '恢复为待复核']],
    ['EXCLUDED', null, ['设为待修复', '修改排除原因', '恢复为待复核']]
  ] as const)(
    'offers distinct single-item actions for %s with restore state %s',
    async (state, restoreState, labels) => {
      const item = createReviewItem({ reviewState: state, restoreState })
      api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: [item] }))
      api.getAssessmentReviewItem.mockResolvedValue(item)
      render()

      const single = within(await screen.findByRole('group', { name: '当前问题复核操作' }))
      expect(single.getAllByRole('button').map((button) => button.textContent)).toEqual(labels)
      const batch = within(screen.getByRole('group', { name: '批量复核操作' }))
      expect(batch.getByRole('button', { name: '批量设为待修复' })).toBeInTheDocument()
      expect(batch.getByRole('button', { name: '批量排除' })).toBeInTheDocument()
      expect(batch.getByRole('button', { name: '批量恢复' })).toBeInTheDocument()
    }
  )

  it('disables all review writes when the server marks the report read-only', async () => {
    api.getAssessmentReviewItems.mockResolvedValue(
      createReviewPage({
        writable: false,
        contextValid: false,
        readOnlyReason: 'REPORT_CONTEXT_CHANGED'
      })
    )
    render()
    expect(await screen.findByText('迁移上下文已变化，本报告只读。')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '批量设为待修复' })).toBeDisabled()
    expect(
      within(await screen.findByLabelText('当前问题复核操作')).getByRole('button', {
        name: '设为待修复'
      })
    ).toBeDisabled()
    expect(api.patchAssessmentReviewItems).not.toHaveBeenCalled()
  })
  it('adds a manual finding from fixed-source metadata and selects the saved server item', async () => {
    const user = userEvent.setup()
    let version = 3
    const manual = createReviewItem({
      id: 'manual-new',
      origin: 'MANUAL',
      sourceType: null,
      title: '人工补充问题',
      reviewState: 'TO_FIX',
      startLine: 1,
      endLine: 1,
      startColumn: 1,
      endColumn: 13,
      manualDetails: { description: '发现问题', repairReason: '需要修复', snippet: 'int main() {' }
    })
    api.getAssessmentReviewItems.mockImplementation(async () =>
      createReviewPage({
        draftVersion: version,
        items: version === 3 ? [createReviewItem()] : [createReviewItem(), manual]
      })
    )
    api.getAssessmentReviewItem.mockImplementation(async (_report, id) => ({
      ...(id === 'manual-new' ? manual : createReviewItem()),
      draftVersion: version
    }))
    api.addAssessmentManualItem.mockImplementation(async () => {
      version = 4
      return { ...createReviewPage(), item: manual }
    })
    render()
    await user.click(await screen.findByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    const form = screen.getByRole('group', { name: '从选中代码补充待修复项' })
    await user.click(
      within(screen.getByRole('dialog')).getByRole('button', { name: '加入待修复清单' })
    )
    expect(api.addAssessmentManualItem).not.toHaveBeenCalled()
    expect(within(form).getByRole('alert')).toBeInTheDocument()
    await user.type(within(form).getByLabelText('问题描述'), '发现问题')
    await user.type(within(form).getByLabelText('修复原因'), '需要修复')
    await user.click(
      within(screen.getByRole('dialog')).getByRole('button', { name: '加入待修复清单' })
    )
    await waitFor(() =>
      expect(api.addAssessmentManualItem).toHaveBeenCalledWith(
        'report-1',
        {
          expectedVersion: 3,
          fileKey: 'file-1',
          sourceContentHash: 'hash',
          range: { startLine: 1, startColumn: 1, endLine: 1, endColumn: 13 },
          description: '发现问题',
          repairReason: '需要修复'
        },
        expect.any(String)
      )
    )
    expect(await screen.findByText('人工补充项已保存。')).toBeInTheDocument()
    expect(
      within(screen.getByRole('region', { name: '复核依据' })).getByRole('heading', {
        name: '人工补充问题'
      })
    ).toBeInTheDocument()
    expect(screen.queryByRole('group', { name: '从选中代码补充待修复项' })).not.toBeInTheDocument()
  })
  it('opens a separate dialog and cancels without changing the source or saving', async () => {
    const user = userEvent.setup()
    render()
    const source = await screen.findByTestId('fixed-source')
    const content = source.textContent
    await user.click(await screen.findByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    const dialog = screen.getByRole('dialog')
    expect(within(dialog).getByText('新增修复项')).toBeInTheDocument()
    expect(source).not.toContainElement(dialog)
    expect(source.textContent).toBe(content)
    await user.type(within(dialog).getByLabelText('问题描述'), '取消的描述')
    await user.click(within(dialog).getByRole('button', { name: /取\s*消/ }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(source).toBeInTheDocument()
    expect(api.addAssessmentManualItem).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    expect(screen.getByLabelText('问题描述')).toHaveValue('')
  })
  it.each([403, 503])('retains the manual dialog and text on HTTP %s', async (status) => {
    api.addAssessmentManualItem.mockRejectedValueOnce(
      new AxiosError('failed', undefined, undefined, undefined, { status, data: {} } as never)
    )
    const user = userEvent.setup()
    render()
    await user.click(await screen.findByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    const dialog = screen.getByRole('dialog')
    await user.type(within(dialog).getByLabelText('问题描述'), '保留描述')
    await user.type(within(dialog).getByLabelText('修复原因'), '保留原因')
    await user.click(within(dialog).getByRole('button', { name: '加入待修复清单' }))
    await waitFor(() => expect(within(dialog).getByRole('alert')).toBeInTheDocument())
    expect(within(dialog).getByLabelText('问题描述')).toHaveValue('保留描述')
    expect(within(dialog).getByLabelText('修复原因')).toHaveValue('保留原因')
    if (status === 503) {
      expect(within(dialog).getByLabelText('问题描述')).toBeDisabled()
      api.addAssessmentManualItem.mockResolvedValueOnce({
        ...createReviewPage(),
        item: createReviewItem({ id: 'manual-new' })
      })
      await user.click(within(dialog).getByRole('button', { name: '重试原操作' }))
      await waitFor(() => expect(api.addAssessmentManualItem).toHaveBeenCalledTimes(2))
      expect(api.addAssessmentManualItem.mock.calls[1]).toEqual(
        api.addAssessmentManualItem.mock.calls[0]
      )
      await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    }
  })
  it('preserves the exclusion reason on failure and lets the user retry inside the dialog', async () => {
    api.patchAssessmentReviewItems.mockRejectedValueOnce(
      new AxiosError('failed', undefined, undefined, undefined, { status: 503, data: {} } as never)
    )
    const user = userEvent.setup()
    render()
    const controls = await screen.findByLabelText('当前问题复核操作')
    await waitFor(() =>
      expect(within(controls).getByRole('button', { name: '排除' })).toBeEnabled()
    )
    await user.click(within(controls).getByRole('button', { name: '排除' }))
    const dialog = screen.getByRole('dialog')
    await user.type(within(dialog).getByLabelText('排除原因'), '保留原因')
    await user.click(within(dialog).getByRole('button', { name: '确认排除' }))
    await waitFor(() => expect(within(dialog).getByRole('alert')).toBeInTheDocument())
    expect(within(dialog).getByLabelText('排除原因')).toHaveValue('保留原因')
    api.patchAssessmentReviewItems.mockResolvedValueOnce(createReviewPage())
    await user.click(within(dialog).getByRole('button', { name: '重试原操作' }))
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument())
    expect(api.patchAssessmentReviewItems.mock.calls[1]).toEqual(
      api.patchAssessmentReviewItems.mock.calls[0]
    )
  })
  it('preserves manual text after a source conflict but requires a fresh source selection', async () => {
    api.addAssessmentManualItem.mockRejectedValue(
      new AxiosError('stale', undefined, undefined, undefined, {
        status: 409,
        data: { code: 'SOURCE_CONTENT_CHANGED' }
      } as never)
    )
    const user = userEvent.setup()
    render()
    await user.click(await screen.findByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    let form = screen.getByRole('group', { name: '从选中代码补充待修复项' })
    await user.type(within(form).getByLabelText('问题描述'), '保留描述')
    await user.type(within(form).getByLabelText('修复原因'), '保留原因')
    await user.click(
      within(screen.getByRole('dialog')).getByRole('button', { name: '加入待修复清单' })
    )
    expect(
      await screen.findByText('固定源码已失效或不可读，已重新读取。请重新选择有效源码范围。')
    ).toBeInTheDocument()
    await waitFor(() =>
      expect(
        screen.queryByRole('group', { name: '从选中代码补充待修复项' })
      ).not.toBeInTheDocument()
    )
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    expect(screen.queryByRole('group', { name: '从选中代码补充待修复项' })).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: '选取源码片段' }))
    await user.click(screen.getByRole('button', { name: '添加待修复项' }))
    form = screen.getByRole('group', { name: '从选中代码补充待修复项' })
    expect(within(form).getByLabelText('问题描述')).toHaveValue('保留描述')
    expect(within(form).getByLabelText('修复原因')).toHaveValue('保留原因')
  })
  it('forces historical report browsing read-only even when the draft itself is writable', async () => {
    renderWithQueryClient(
      <AssessmentReviewBrowser reportId="report-1" sourceRevisionId="source-1" readOnly />
    )
    await screen.findByTestId('fixed-source')
    expect(screen.queryByLabelText('当前问题复核操作')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '添加待修复项' })).not.toBeInTheDocument()
    expect(screen.queryByLabelText('报告清单操作')).not.toBeInTheDocument()
    expect(screen.queryByRole('checkbox', { name: '选择本页' })).not.toBeInTheDocument()
  })
  it('keeps the historical problem list visible without repeating the read-only notice', async () => {
    api.getAssessmentReviewItems.mockResolvedValue(
      createReviewPage({
        writable: false,
        contextValid: false,
        readOnlyReason: 'REPORT_CONTEXT_CHANGED'
      })
    )
    renderWithQueryClient(
      <AssessmentReviewBrowser reportId="report-1" sourceRevisionId="source-1" readOnly />
    )
    await screen.findByTestId('fixed-source')
    const list = within(screen.getByRole('region', { name: '报告全部问题' }))
    expect(list.getByText('问题列表')).toBeVisible()
    expect(list.getByRole('searchbox', { name: '搜索报告问题' })).toBeEnabled()
    expect(screen.queryByText('迁移上下文已变化，本报告只读。')).not.toBeInTheDocument()
  })
  it('uses consistent review colors and shows one tree status with to-fix priority', async () => {
    const item = createReviewItem({ title: '优先级问题', reviewState: 'TO_FIX' })
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: [item] }))
    api.getAssessmentReviewItem.mockResolvedValue(item)
    api.getAssessmentSourceFiles.mockResolvedValue({
      items: [
        createSourceNode({
          findingCount: 4,
          toFixCount: 1,
          pendingReviewCount: 2,
          excludedCount: 1
        })
      ],
      total: 1,
      page: 1,
      pageSize: 50,
      hasMore: false
    })
    render()
    const tree = screen.getByRole('navigation', { name: '源码目录树' })
    const treeStatus = await within(tree).findByLabelText('待修复 1 项')
    expect(treeStatus).toHaveClass('ant-tag-success')
    expect(treeStatus).toHaveTextContent(/^1 项$/)
    expect(within(tree).queryByText(/待修复/)).not.toBeInTheDocument()
    expect(within(tree).queryByText(/待复核/)).not.toBeInTheDocument()
    const list = screen.getByRole('region', { name: '报告全部问题' })
    expect(await within(list).findByText('待修复', { exact: true })).toHaveClass('ant-tag-success')
    const code = await screen.findByTestId('fixed-source')
    expect(code).toHaveAttribute('data-highlight-status', 'included')
    await userEvent.click(screen.getByRole('button', { name: '第 2 行的问题' }))
    expect(code).toHaveAttribute('data-reveal-request', '1')
    await userEvent.click(screen.getByRole('button', { name: '第 2 行的问题' }))
    expect(code).toHaveAttribute('data-reveal-request', '2')
  })
  it('counts each problem once in navigation even when it has multiple locations', async () => {
    const rows = [
      createReviewItem({
        id: 'multi',
        locations: [{ fileKey: 'file-1', path: 'src/main.c', startLine: 10 }]
      }),
      createReviewItem({ id: 'other', startLine: 3 })
    ]
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: rows, total: 2 }))
    api.getAssessmentReviewItem.mockImplementation(async (_id, id) =>
      rows.find((item) => item.id === id)
    )
    render()
    expect(await screen.findByRole('button', { name: '第 2 行的问题' })).toHaveAttribute(
      'aria-current',
      'page'
    )
    expect(JSON.parse(screen.getByTestId('file-markers').textContent ?? '[]')).toHaveLength(3)
    await userEvent.click(screen.getByRole('button', { name: '下一个问题' }))
    expect(await screen.findByRole('button', { name: '第 3 行的问题' })).toHaveAttribute(
      'aria-current',
      'page'
    )
    expect(screen.getByRole('button', { name: '下一个问题' })).toBeDisabled()
  })
  it('marks six file issues at four lines and switches between two issues on the same line', async () => {
    const rows = [49, 49, 50, 50, 62, 64].map((line, index) =>
      createReviewItem({
        id: `file-issue-${index}`,
        startLine: line,
        title: `同文件问题${index}`,
        aiReview: { reason: `同文件依据${index}` }
      })
    )
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: rows, total: 6 }))
    api.getAssessmentReviewItem.mockImplementation(async (_id, id) =>
      rows.find((item) => item.id === id)
    )
    render()
    expect(await screen.findByText('本文件 6 项 · 4 处定位')).toBeInTheDocument()
    const markers = JSON.parse(screen.getByTestId('file-markers').textContent ?? '[]')
    expect(markers).toHaveLength(6)
    expect([...new Set(markers.map((marker: { line: number }) => marker.line))]).toEqual([
      49, 50, 62, 64
    ])
    expect(screen.getByRole('button', { name: '上一个问题' })).toBeDisabled()
    await userEvent.click(screen.getByRole('button', { name: /第 49 行，2 项问题/ }))
    await userEvent.click(await screen.findByRole('menuitem', { name: '2. 同文件问题1' }))
    await waitFor(() =>
      expect(api.getAssessmentReviewItem).toHaveBeenCalledWith('report-1', 'file-issue-1')
    )
    expect(await screen.findByText('同文件依据1')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /第 49 行，2 项问题，当前第 2 项/ })).toHaveAttribute(
      'aria-current',
      'page'
    )
    expect(
      screen.getByRole('button', { name: /第 49 行，2 项问题，当前第 2 项/ })
    ).toHaveTextContent(/49 · 2\/2/)
    expect(screen.queryByRole('combobox', { name: '切换本文件问题' })).not.toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: /同文件问题5/ }))
    await waitFor(() => expect(screen.getByRole('button', { name: '下一个问题' })).toBeDisabled())
    await userEvent.click(screen.getByRole('button', { name: '上一个问题' }))
    expect(await screen.findByText('同文件依据4')).toBeInTheDocument()
  })
  it('loads adjacent source, finds a match in an unloaded chunk and returns to the original line', async () => {
    api.getAssessmentSourceContext.mockImplementation(
      async (_report, _key, { startLine = 1 } = {}) => {
        const endLine = Math.min(startLine + 499, 1200)
        return createSourceContext({
          startLine,
          endLine,
          totalLines: 1200,
          lines: Array.from({ length: endLine - startLine + 1 }, (_, index) => {
            const lineNumber = startLine + index
            return {
              lineNumber,
              text: lineNumber === 1150 ? 'unique marker' : `line ${lineNumber}`
            }
          })
        })
      }
    )
    const user = userEvent.setup()
    render()
    expect(await screen.findByText('已加载第 1–500 行')).toBeVisible()
    expect(api.getAssessmentSourceContext).not.toHaveBeenCalledWith('report-1', 'file-1', {
      startLine: 501
    })
    await user.click(screen.getByRole('button', { name: '加载下方' }))
    expect(await screen.findByText('已加载第 1–1000 行')).toBeVisible()
    expect(screen.getByTestId('fixed-source')).toHaveTextContent('line 500 line 501')
    api.searchReportSource.mockResolvedValue({
      ...createSourceContext(),
      available: true,
      matches: [{ lineNumber: 1150, startColumn: 1, preview: 'unique marker' }],
      truncated: false
    })
    await user.type(screen.getByLabelText('查找文件内容'), 'unique marker')
    await user.click(screen.getByRole('button', { name: '搜索源码' }))
    await user.click(await screen.findByRole('button', { name: '第 1150 行 · 第 1 列' }))
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-first-line', '501')
    )
    await user.click(screen.getByRole('button', { name: '返回原位置' }))
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-first-line', '1')
    )
  })

  it('validates the target line and jumps on button click or Enter', async () => {
    const user = userEvent.setup()
    render()
    const line = await screen.findByRole('textbox', { name: '目标行号' })
    const jump = screen.getByRole('button', { name: '跳转' })
    expect(jump.querySelector('svg')).toBeInTheDocument()
    expect(jump.textContent).toBe('')
    await user.type(line, '3')
    await user.click(jump)
    expect(screen.getByText('请输入 1–2 的行号。')).toBeVisible()
    expect(line).toHaveAttribute('aria-invalid', 'true')

    await user.clear(line)
    await user.type(line, '1')
    await user.click(jump)
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-reveal-line', '1')
    )

    await user.clear(line)
    await user.type(line, '2{Enter}')
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-reveal-line', '2')
    )
  })

  it('goes to a global pending item outside the visible list and retains the filters', async () => {
    const pending = createReviewItem({
      id: 'pending-elsewhere',
      title: '其它待复核项',
      startLine: 2
    })
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) =>
      params?.reviewState === 'PENDING_REVIEW'
        ? createReviewPage({ items: [pending], total: 1 })
        : createReviewPage()
    )
    api.getAssessmentReviewItem.mockImplementation(async (_report, id) =>
      id === pending.id ? pending : createReviewItem()
    )
    const user = userEvent.setup()
    render()
    const next = await screen.findByRole('button', { name: '下一个待复核' })
    await waitFor(() => expect(next).toBeEnabled())
    await user.click(next)
    expect(await screen.findByRole('heading', { name: pending.title })).toBeVisible()
    expect(api.getAssessmentReviewItems).toHaveBeenCalledWith('report-1', {
      page: 1,
      pageSize: 1,
      reviewState: 'PENDING_REVIEW',
      draftVersion: 3
    })
    expect(
      screen.queryByRole('button', { name: /其它待复核项 知识库扫描/ })
    ).not.toBeInTheDocument()
  })
  it('keeps the confirmation action in the drawer footer using global counts', async () => {
    renderWithQueryClient(<DrawerFooterHost />)
    const footer = screen.getByRole('complementary', { name: '抽屉底部' })
    expect(await within(footer).findByText('还有 20 项待复核，可优先处理。')).toBeInTheDocument()
    expect(within(footer).getByRole('button', { name: '下一个待复核' })).toBeEnabled()
    expect(screen.getAllByLabelText('报告清单操作')).toHaveLength(1)
  })
  it('clears the drawer footer while the report is read-only and restores it when writable again', async () => {
    const { rerender } = renderWithQueryClient(<DrawerFooterHost />)
    const footer = within(screen.getByRole('complementary', { name: '抽屉底部' }))
    expect(await footer.findByRole('button', { name: '下一个待复核' })).toBeEnabled()

    rerender(<DrawerFooterHost readOnly />)
    expect(footer.queryByRole('button', { name: '下一个待复核' })).not.toBeInTheDocument()
    expect(screen.queryByRole('checkbox', { name: '选择本页' })).not.toBeInTheDocument()
    expect(await screen.findByTestId('fixed-source')).toBeInTheDocument()

    rerender(<DrawerFooterHost />)
    expect(await footer.findByRole('button', { name: '下一个待复核' })).toBeEnabled()
  })
  it('allows empty-list confirmation once global review is complete', async () => {
    api.getAssessmentReviewItems.mockResolvedValue(
      createReviewPage({
        items: [],
        total: 0,
        draftSummary: {
          version: 3,
          total: 0,
          pendingReviewCount: 0,
          toFixCount: 0,
          excludedCount: 0,
          manualCount: 0
        }
      })
    )
    renderWithQueryClient(<DrawerFooterHost />)
    const footer = screen.getByRole('complementary', { name: '抽屉底部' })
    await waitFor(() =>
      expect(within(footer).getByRole('button', { name: '确认无需修复' })).toBeEnabled()
    )
    expect(within(footer).getByText('当前草稿尚未确认，请确认后用于后续流程。')).toBeInTheDocument()
  })
  it('clears the drawer footer while inactive and on unmount', async () => {
    const changed = vi.fn()
    const view = renderWithQueryClient(
      <AssessmentReviewBrowser
        reportId="report-1"
        sourceRevisionId="source-1"
        onFooterChange={changed}
        active={false}
      />
    )
    expect(changed).toHaveBeenLastCalledWith(undefined)
    expect(screen.queryByLabelText('报告清单操作')).not.toBeInTheDocument()
    view.unmount()
    expect(changed).toHaveBeenLastCalledWith(undefined)
  })
  it('automatically expands ancestors of the selected issue file', async () => {
    api.getAssessmentSourceFiles.mockImplementation(async (_id, params) => ({
      items: params?.parentKey
        ? [createSourceNode()]
        : [createSourceNode({ fileKey: 'src-dir', name: 'src', path: 'src', kind: 'DIRECTORY' })],
      total: 1,
      page: 1,
      pageSize: 50,
      hasMore: false
    }))
    render()
    await waitFor(() => expect(screen.getByTitle('src')).toHaveAttribute('aria-expanded', 'true'))
    await waitFor(() =>
      expect(api.getAssessmentSourceFiles).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ parentKey: 'src-dir' })
      )
    )
  })
  it('opens the first issue in a chosen file and clears evidence for a file with no findings', async () => {
    const other = createReviewItem({
      id: 'other',
      title: '新文件首个问题',
      fileKey: 'other-file',
      relativePath: 'other.c',
      startLine: 512
    })
    const later = createReviewItem({
      ...other,
      id: 'later',
      title: '新文件后续问题',
      startLine: 540
    })
    const original = createReviewItem()
    api.getAssessmentReviewItems.mockImplementation(async (_id, params) => {
      const items =
        params?.fileKey === 'other-file'
          ? [other, later]
          : params?.fileKey === 'empty-file'
            ? []
            : [original]
      return createReviewPage({ items, total: items.length })
    })
    api.getAssessmentReviewItem.mockImplementation(async (_id, key) =>
      [original, other, later].find((item) => item.id === key)
    )
    api.getAssessmentSourceFiles.mockResolvedValue({
      items: [
        createSourceNode(),
        createSourceNode({ fileKey: 'other-file', name: 'other.c', path: 'other.c' }),
        createSourceNode({
          fileKey: 'empty-file',
          name: 'empty.c',
          path: 'empty.c',
          findingCount: 0,
          pendingReviewCount: 0
        })
      ],
      total: 3,
      page: 1,
      pageSize: 50,
      hasMore: false
    })
    api.getAssessmentSourceContext.mockImplementation(
      async (_id, fileKey, { startLine = 1 } = {}) =>
        createSourceContext({
          fileKey,
          path:
            fileKey === 'file-1' ? 'src/main.c' : fileKey === 'other-file' ? 'other.c' : 'empty.c',
          startLine,
          endLine: fileKey === 'other-file' ? 540 : 2,
          totalLines: fileKey === 'other-file' ? 540 : 2,
          lines: Array.from(
            { length: (fileKey === 'other-file' ? 540 : 2) - startLine + 1 },
            (_, index) => ({
              lineNumber: startLine + index,
              text: `source ${fileKey}${index ? ` ${index + 1}` : ''}`
            })
          )
        })
    )

    const user = userEvent.setup()
    render()
    const evidence = within(screen.getByRole('region', { name: '复核依据' }))
    const tree = within(screen.getByRole('navigation', { name: '源码目录树' }))
    expect(await evidence.findByRole('heading', { name: original.title })).toBeVisible()
    await user.click(await tree.findByRole('button', { name: /other\.c/ }))
    expect(await evidence.findByRole('heading', { name: other.title })).toBeVisible()
    expect(screen.getByRole('button', { name: '第 512 行的问题' })).toHaveAttribute(
      'aria-current',
      'page'
    )
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-highlight-line', '512')
    )
    expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-reveal-line', '512')
    expect(api.getAssessmentSourceContext).not.toHaveBeenCalledWith('report-1', 'other-file', {
      startLine: 1
    })
    await user.click(tree.getByRole('button', { name: /empty\.c/ }))
    expect(await evidence.findByText('当前文件没有可定位的问题。')).toBeVisible()
    expect(evidence.queryByRole('heading', { name: other.title })).not.toBeInTheDocument()
    await waitFor(() =>
      expect(screen.getByTestId('fixed-source')).toHaveTextContent('source empty-file')
    )
  })

  it('keeps the current issue when following a secondary location from its evidence', async () => {
    const item = createReviewItem({
      locations: [{ fileKey: 'secondary', path: 'secondary.c', startLine: 720 }]
    })
    api.getAssessmentReviewItem.mockResolvedValue(item)
    const user = userEvent.setup()
    render()
    const evidence = within(screen.getByRole('region', { name: '复核依据' }))
    await user.click(await evidence.findByRole('button', { name: 'secondary.c:720' }))
    expect(evidence.getByRole('heading', { name: item.title })).toBeVisible()
    expect(api.getAssessmentReviewItem).toHaveBeenCalledTimes(1)
    await waitFor(() =>
      expect(api.getAssessmentSourceContext).toHaveBeenCalledWith('report-1', 'secondary', {
        startLine: 501
      })
    )
  })
  it('retries a failed child directory without replacing the parent tree', async () => {
    let fail = true
    api.getAssessmentSourceFiles.mockImplementation(async (_id, params) => {
      if (params?.parentKey && fail) throw new Error('directory unavailable')
      return {
        items: params?.parentKey
          ? []
          : [createSourceNode({ fileKey: 'lib-dir', path: 'lib', name: 'lib', kind: 'DIRECTORY' })],
        total: params?.parentKey ? 0 : 1,
        page: 1,
        pageSize: 50,
        hasMore: false
      }
    })
    render()
    const folder = await screen.findByRole('button', { name: /lib/ })
    await userEvent.click(folder)
    expect(await screen.findByText('源码目录加载失败')).toBeInTheDocument()
    expect(folder).toBeInTheDocument()
    fail = false
    await userEvent.click(screen.getByRole('button', { name: '重试目录' }))
    expect(await screen.findByText('此目录没有已知源码')).toBeInTheDocument()
  })
  it('expands a directory inline and preserves its sibling files', async () => {
    api.getAssessmentSourceFiles.mockImplementation(async (_id, params) => ({
      items: params?.parentKey
        ? [
            createSourceNode({
              fileKey: 'child',
              name: 'child.c',
              path: 'lib/child.c',
              parentKey: 'dir-lib'
            })
          ]
        : [
            createSourceNode(),
            createSourceNode({
              fileKey: 'dir-lib',
              name: 'lib',
              path: 'lib',
              kind: 'DIRECTORY',
              contextAvailable: false
            })
          ],
      total: params?.parentKey ? 1 : 2,
      page: 1,
      pageSize: 50,
      hasMore: false
    }))
    render()
    const folder = await screen.findByRole('button', { name: /lib/ })
    expect(folder).toHaveAttribute('aria-expanded', 'false')
    expect(api.getAssessmentSourceFiles).toHaveBeenCalledTimes(1)
    await userEvent.click(folder)
    expect(await screen.findByRole('button', { name: /child.c/ })).toBeInTheDocument()
    expect(
      within(screen.getByRole('navigation', { name: '源码目录树' })).getByRole('button', {
        name: /main.c/
      })
    ).toBeInTheDocument()
    expect(api.getAssessmentSourceFiles).toHaveBeenCalledWith(
      'report-1',
      expect.objectContaining({ parentKey: 'dir-lib' })
    )
    await userEvent.click(folder)
    expect(screen.queryByRole('button', { name: /child.c/ })).not.toBeInTheDocument()
  })
  it('separates English and raw evidence from the primary explanation and localizes risk', async () => {
    api.getAssessmentReviewItem.mockResolvedValue(
      createReviewItem({
        riskLevel: 'medium',
        aiReview: { reason: '中文依据', reasonEn: 'English rationale' }
      })
    )
    render()
    const pane = await screen.findByRole('region', { name: '复核依据' })
    expect(await within(pane).findByText('中文依据')).toBeInTheDocument()
    expect(within(pane).getByText('中风险')).toBeInTheDocument()
    const english = within(pane).getByText('English rationale')
    expect(english.closest('details')).not.toHaveAttribute('open')
    await userEvent.click(within(pane).getByText('英文内容'))
    expect(english.closest('details')).toHaveAttribute('open')
  })
  it('shows real report data with review controls while later-step actions remain disabled', async () => {
    render()
    expect(await screen.findByRole('button', { name: /真实扫描问题/ })).toBeInTheDocument()
    expect(await screen.findByText('真实 AI 依据')).toBeInTheDocument()
    expect(await screen.findByTestId('fixed-source')).toHaveTextContent('return 0;')
    expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-default-appearance', 'true')
    expect(screen.getByTestId('fixed-source')).toHaveAttribute('data-theme', 'github-light')
    expect(screen.getByLabelText('源码文件信息')).toHaveTextContent('共 2 行')
    expect(screen.getByText('筛选结果 25 项；全报告待复核 20 项')).toBeInTheDocument()
    expect(
      within(screen.getByLabelText('当前问题复核操作')).getByRole('button', { name: '设为待修复' })
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '添加待修复项' })).toBeInTheDocument()
  })
  it('keeps all report counts when a filter has no matches', async () => {
    api.getAssessmentReviewItems.mockResolvedValue(
      createReviewPage({
        items: [],
        total: 0,
        filteredSummary: {
          total: 0,
          pendingReviewCount: 0,
          toFixCount: 0,
          excludedCount: 0,
          manualCount: 0
        }
      })
    )
    render()
    expect(await screen.findByText('当前筛选没有匹配问题。')).toBeInTheDocument()
    expect(screen.getByText('筛选结果 0 项；全报告待复核 20 项')).toBeInTheDocument()
    expect(api.getAssessmentReviewItem).not.toHaveBeenCalled()
  })
  it('searches the server on submit rather than filtering only the current page', async () => {
    render()
    await screen.findByRole('button', { name: /真实扫描问题/ })
    await userEvent.type(screen.getByRole('searchbox', { name: '搜索报告问题' }), '跨页问题{Enter}')
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ keyword: '跨页问题', page: 1 })
      )
    )
  })
  it('preserves unlocated dependency issues in the global list', async () => {
    const item = createReviewItem({
      fileKey: null,
      relativePath: null,
      startLine: null,
      sourceType: 'DEPENDENCY_RESULT'
    })
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ items: [item] }))
    api.getAssessmentReviewItem.mockResolvedValue(item)
    render()
    expect(
      await screen.findByText('该问题没有源码定位，可从目录选择文件浏览。')
    ).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /无源码定位/ })).toBeInTheDocument()
    expect(api.getAssessmentSourceContext).not.toHaveBeenCalled()
  })
  it('shows unreadable source reasons and never falls back to preview code', async () => {
    api.getAssessmentSourceContext.mockResolvedValue(
      createSourceContext({ contextAvailable: false, reasonCode: 'BINARY_FILE', lines: [] })
    )
    render()
    expect(await screen.findByText('该文件为二进制文件，无法显示文本源码。')).toBeInTheDocument()
    expect(screen.queryByTestId('fixed-source')).not.toBeInTheDocument()
  })
  it('keeps zero-finding files available in the source tree', async () => {
    api.getAssessmentReviewItems.mockResolvedValue(
      createReviewPage({
        items: [],
        total: 0,
        draftSummary: {
          version: 3,
          total: 0,
          pendingReviewCount: 0,
          toFixCount: 0,
          excludedCount: 0,
          manualCount: 0
        }
      })
    )
    api.getAssessmentSourceFiles.mockResolvedValue({
      items: [
        createSourceNode({
          name: 'unused.c',
          findingCount: 0,
          pendingReviewCount: 0,
          toFixCount: 0,
          excludedCount: 0,
          fileKey: 'unused'
        })
      ],
      total: 1,
      page: 1,
      pageSize: 50,
      hasMore: false
    })
    render()
    await userEvent.click(await screen.findByRole('button', { name: 'unused.c' }))
    await waitFor(() =>
      expect(api.getAssessmentSourceContext).toHaveBeenCalledWith('report-1', 'unused', {
        startLine: 1
      })
    )
  })
  it('blocks mismatched source revision and offers a real retry', async () => {
    api.getAssessmentSourceContext.mockResolvedValue(
      createSourceContext({ sourceRevisionId: 'wrong' })
    )
    render()
    expect(await screen.findByText('源码响应与固定版本不一致，请重新读取。')).toBeInTheDocument()
    expect(screen.queryByTestId('fixed-source')).not.toBeInTheDocument()
    api.getAssessmentSourceContext.mockResolvedValue(createSourceContext())
    await userEvent.click(screen.getByRole('button', { name: '重试源码' }))
    expect(await screen.findByTestId('fixed-source')).toBeInTheDocument()
  })
  it('offers retry for the server list error without claiming an empty report', async () => {
    api.getAssessmentReviewItems.mockRejectedValue(new Error('failed'))
    render()
    expect(await screen.findByText('报告问题加载失败')).toBeInTheDocument()
    expect(screen.queryByText('本报告没有问题条目。')).not.toBeInTheDocument()
  })
})
