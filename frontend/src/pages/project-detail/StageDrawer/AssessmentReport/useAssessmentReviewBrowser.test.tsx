import { QueryClientProvider } from '@tanstack/react-query'
import { act, renderHook, waitFor } from '@testing-library/react'
import { AxiosError } from 'axios'
import type { ReactNode } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import {
  createReviewItem,
  createReviewPage,
  createSourceContext
} from '@/test/assessment-review-browser-fixtures'
import { createTestQueryClient } from '@/test/test-utils'

import { useAssessmentReviewBrowser, useAssessmentSourceTree } from './useAssessmentReviewBrowser'
const api = vi.hoisted(() => ({
  getAssessmentReviewItems: vi.fn(),
  getAssessmentReviewItem: vi.fn(),
  getAssessmentSourceFiles: vi.fn(),
  getAssessmentSourceContext: vi.fn()
}))
vi.mock('@/api/project/assessment-review', () => api)
function setup() {
  const client = createTestQueryClient()
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={client}>{children}</QueryClientProvider>
  )
  return { client, wrapper }
}
beforeEach(() => {
  vi.clearAllMocks()
  api.getAssessmentReviewItems.mockResolvedValue(createReviewPage())
  api.getAssessmentReviewItem.mockResolvedValue(createReviewItem())
  api.getAssessmentSourceContext.mockResolvedValue(createSourceContext())
  api.getAssessmentSourceFiles.mockResolvedValue({
    items: [],
    total: 0,
    page: 1,
    pageSize: 50,
    hasMore: false
  })
})
describe('report review query ownership', () => {
  it('selects the first matching AI suggestion and leaves the queue after the last decision', async () => {
    const { wrapper } = setup()
    const match = createReviewItem({ id: 'match' })
    let queue = [match]
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) =>
      params.enhancement
        ? createReviewPage({ items: queue, total: queue.length })
        : createReviewPage()
    )
    const { result } = renderHook(() => useAssessmentReviewBrowser('report-1'), { wrapper })
    await waitFor(() => expect(result.current.itemId).toBe('item-1'))
    act(() => result.current.selectItem('item-1'))
    act(() => result.current.filter({ enhancement: 'PROPOSED' }))
    await waitFor(() => expect(result.current.itemId).toBe('match'))
    act(() => result.current.selectItem('match'))
    queue = []
    await act(async () => {
      await result.current.synchronize({ ...createReviewPage(), changedItems: [match] })
    })
    await waitFor(() => expect(result.current.itemId).toBeUndefined())
  })

  it('rejects mixed draft versions while reading the migration filter', async () => {
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) =>
      createReviewPage({
        total: 201,
        draftVersion: params.page === 2 ? 4 : 3
      })
    )
    const { wrapper } = setup()
    const { result } = renderHook(() => useAssessmentReviewBrowser('report-1'), { wrapper })
    await waitFor(() => expect(result.current.items.isSuccess).toBe(true))
    act(() => result.current.filterMigrationState('MIGRATION_NO_WORK'))
    await waitFor(() => expect(result.current.items.isError).toBe(true))
    expect(result.current.items.data).toBeUndefined()
  })

  it.each([
    [50, 5],
    [0, 1],
    [55, 6]
  ])(
    'keeps the filtered page in range after its total changes to %i',
    async (total, expectedPage) => {
      let remaining = 55
      api.getAssessmentReviewItems.mockImplementation(async (_report, params) => {
        if (params.fileKey) return createReviewPage()
        const offset = ((params.page ?? 1) - 1) * (params.pageSize ?? 10)
        return createReviewPage({
          page: params.page ?? 1,
          total: remaining,
          items: offset < remaining ? [createReviewItem()] : []
        })
      })
      const { wrapper, client } = setup()
      const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
        wrapper
      })
      await waitFor(() => expect(result.current.items.isSuccess).toBe(true))
      act(() => result.current.filter({ reviewState: 'PENDING_REVIEW' }))
      await waitFor(() => expect(result.current.items.isSuccess).toBe(true))
      act(() => result.current.paginate(6, 10))
      await waitFor(() => expect(result.current.items.data?.page).toBe(6))
      remaining = total
      await act(async () => {
        await result.current.synchronize()
      })
      await waitFor(() => expect(result.current.items.data?.page).toBe(expectedPage))
      expect(result.current.params).toMatchObject({
        page: expectedPage,
        reviewState: 'PENDING_REVIEW'
      })
      expect(result.current.items.data?.items.length).toBe(total ? 1 : 0)
      unmount()
      client.clear()
    }
  )

  it('unpins old draft pages after a write and refreshes current markers without stale-version requests', async () => {
    let version = 3
    const stale: unknown[] = []
    api.getAssessmentReviewItems.mockImplementation(async (_report, params) => {
      if (params.draftVersion !== undefined && params.draftVersion !== version) {
        stale.push(params)
        throw new Error('stale pin')
      }
      return createReviewPage({
        draftVersion: version,
        draftSummary: { ...createReviewPage().draftSummary, version }
      })
    })
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.fileItems.isSuccess).toBe(true))
    act(() => {
      result.current.filter({ keyword: '保留筛选' })
      result.current.setCheckedIds(['item-1', 'item-off-page'])
    })
    await waitFor(() => expect(result.current.items.isSuccess).toBe(true))
    version = 4
    await act(async () => {
      await result.current.synchronize()
    })
    await waitFor(() => expect(result.current.items.data?.draftVersion).toBe(4))
    expect(result.current.params).toMatchObject({ keyword: '保留筛选', draftVersion: undefined })
    expect(result.current.checkedIds).toEqual([])
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ fileKey: 'file-1', draftVersion: 4 })
      )
    )
    expect(stale).toEqual([])
    unmount()
    client.clear()
  })
  it('loads every file issue page independently of global filters and pins the draft', async () => {
    const records = Array.from({ length: 201 }, (_, i) =>
      createReviewItem({ id: `file-${i}`, startLine: i + 1 })
    )
    api.getAssessmentReviewItems.mockImplementation(async (_id, params) =>
      !params.fileKey
        ? createReviewPage()
        : createReviewPage({
            items: records.slice((params.page - 1) * 200, params.page * 200),
            total: 201
          })
    )
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.fileItems.data?.items).toHaveLength(201))
    expect(api.getAssessmentReviewItems).toHaveBeenCalledWith('report-1', {
      fileKey: 'file-1',
      page: 2,
      pageSize: 200,
      sortBy: 'line',
      draftVersion: 3
    })
    act(() => result.current.filter({ keyword: '其他问题' }))
    await waitFor(() => expect(result.current.items.isSuccess).toBe(true))
    expect(result.current.fileItems.data?.items).toHaveLength(201)
    expect(
      api.getAssessmentReviewItems.mock.calls
        .filter(([, params]) => params.fileKey)
        .every(([, params]) => params.keyword === undefined)
    ).toBe(true)
    unmount()
    client.clear()
  })
  it('does not publish partial file markers when a later page conflicts', async () => {
    api.getAssessmentReviewItems.mockImplementation(async (_id, params) => {
      if (!params.fileKey) return createReviewPage()
      if (params.page === 2)
        throw new AxiosError('Conflict', undefined, undefined, undefined, { status: 409 } as never)
      return createReviewPage({
        items: Array.from({ length: 200 }, (_, i) => createReviewItem({ id: `item-${i}` })),
        total: 201
      })
    })
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.fileItems.isError).toBe(true))
    expect(result.current.fileItems.data).toBeUndefined()
    expect(result.current.items.isSuccess).toBe(true)
    unmount()
    client.clear()
  })
  it('does not query when the workspace is closed', () => {
    const { wrapper, client } = setup()
    const { unmount } = renderHook(() => useAssessmentReviewBrowser('report-1', false), { wrapper })
    expect(api.getAssessmentReviewItems).not.toHaveBeenCalled()
    expect(api.getAssessmentReviewItem).not.toHaveBeenCalled()
    expect(api.getAssessmentSourceContext).not.toHaveBeenCalled()
    unmount()
    client.clear()
  })

  it('pins pagination to the authoritative draft and sends filters to the server', async () => {
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.items.data?.draftVersion).toBe(3))
    act(() => result.current.paginate(2, 10))
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({ page: 2, draftVersion: 3 })
      )
    )
    act(() =>
      result.current.filter({
        keyword: '标题',
        sourceType: 'DEPENDENCY_RESULT',
        origin: 'SCANNER',
        riskLevel: 'HIGH',
        findingKind: 'FINDING',
        sortBy: 'riskLevel'
      })
    )
    await waitFor(() =>
      expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
        'report-1',
        expect.objectContaining({
          page: 1,
          keyword: '标题',
          sourceType: 'DEPENDENCY_RESULT',
          riskLevel: 'HIGH'
        })
      )
    )
    expect(result.current.items.data?.draftSummary.pendingReviewCount).toBe(20)
    unmount()
    client.clear()
  })
  it('refreshes after conflict without sending the stale version again', async () => {
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.items.data).toBeDefined())
    api.getAssessmentReviewItems.mockRejectedValueOnce(
      new AxiosError('Conflict', undefined, undefined, undefined, { status: 409 } as never)
    )
    act(() => result.current.paginate(2, 10))
    await waitFor(() => expect(result.current.conflict).toBe(true))
    api.getAssessmentReviewItems.mockResolvedValue(createReviewPage({ draftVersion: 4 }))
    act(() => result.current.refresh())
    await waitFor(() => expect(result.current.items.data?.draftVersion).toBe(4))
    expect(api.getAssessmentReviewItems).toHaveBeenCalledWith(
      'report-1',
      expect.objectContaining({ draftVersion: undefined })
    )
    unmount()
    client.clear()
  })
  it('loads the correct source segment and keeps unlocated issues independent of the tree', async () => {
    api.getAssessmentReviewItem.mockResolvedValue(createReviewItem({ startLine: 1100 }))
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() =>
      expect(api.getAssessmentSourceContext).toHaveBeenCalledWith('report-1', 'file-1', {
        startLine: 1001
      })
    )
    act(() => result.current.jumpToLine(501))
    await waitFor(() =>
      expect(api.getAssessmentSourceContext).toHaveBeenCalledWith('report-1', 'file-1', {
        startLine: 501
      })
    )
    act(() => result.current.selectFile({ fileKey: 'zero', path: 'zero.c', line: 1 }))
    await waitFor(() =>
      expect(api.getAssessmentSourceContext).toHaveBeenCalledWith('report-1', 'zero', {
        startLine: 1
      })
    )
    unmount()
    client.clear()
  })
  it('never fetches invented source for an unlocated issue', async () => {
    api.getAssessmentReviewItem.mockResolvedValue(
      createReviewItem({ fileKey: null, locations: [] })
    )
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentReviewBrowser('report-1'), {
      wrapper
    })
    await waitFor(() => expect(result.current.detail.data).toBeDefined())
    expect(api.getAssessmentSourceContext).not.toHaveBeenCalled()
    unmount()
    client.clear()
  })
  it('browses paginated folders and resets source search independently', async () => {
    const { wrapper, client } = setup()
    const { result, unmount } = renderHook(() => useAssessmentSourceTree('report-1'), { wrapper })
    await waitFor(() => expect(result.current.query.data).toBeDefined())
    act(() => result.current.enter('dir', 'src'))
    await waitFor(() =>
      expect(api.getAssessmentSourceFiles).toHaveBeenLastCalledWith(
        'report-1',
        expect.objectContaining({ parentKey: 'dir' })
      )
    )
    act(() => result.current.changePage(2))
    await waitFor(() =>
      expect(api.getAssessmentSourceFiles).toHaveBeenLastCalledWith(
        'report-1',
        expect.objectContaining({ page: 2 })
      )
    )
    act(() => result.current.search('unused'))
    await waitFor(() =>
      expect(api.getAssessmentSourceFiles).toHaveBeenLastCalledWith(
        'report-1',
        expect.objectContaining({ parentKey: undefined, keyword: 'unused', page: 1 })
      )
    )
    act(() => result.current.back())
    expect(result.current.keyword).toBe('')
    expect(result.current.folders).toHaveLength(1)
    unmount()
    client.clear()
  })
})
