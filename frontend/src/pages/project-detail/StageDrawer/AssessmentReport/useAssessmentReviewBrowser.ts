import { useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { isAxiosError } from 'axios'

import {
  getAssessmentReviewItem,
  getAssessmentReviewItems,
  getAssessmentSourceContext,
  getAssessmentSourceFiles
} from '@/api/project/assessment-review'
import type {
  FixListConfirmationResult,
  ManualReviewItemResponse,
  ReviewListParams,
  ReviewPatchResponse
} from '@/types/project/assessment-review'

import { assessmentReviewQueryKeys as keys } from '../../assessmentReviewQueryKeys'
import { projectQueryKeys } from '../../queryKeys'
import { sourceChunkStart } from './continuousSource'
import {
  type MigrationReviewState,
  type ReviewLocation,
  reviewLocations
} from './reviewPresentation'
import { useFilteredReviewItems } from './useFilteredReviewItems'

type ReviewSelection =
  | { kind: 'item'; id: string; location?: ReviewLocation }
  | { kind: 'file'; location: ReviewLocation }

export function useAssessmentReviewBrowser(reportId: string, active = true) {
  const client = useQueryClient()
  const [params, setParams] = useState<ReviewListParams>({ page: 1, pageSize: 10 })
  const [migrationState, setMigrationState] = useState<MigrationReviewState>()
  const [selection, setSelection] = useState<ReviewSelection>()
  const [jump, setJump] = useState<{ fileKey: string; line: number }>()
  const pendingCursor = useRef<{ version: number; page: number } | undefined>(undefined)
  const pendingRequest = useRef(false)
  const [nextPendingBusy, setNextPendingBusy] = useState(false)
  const [nextPendingError, setNextPendingError] = useState(false)
  const [navigationVersion, setNavigationVersion] = useState(0)
  const [checkedIds, setCheckedIds] = useState<string[]>([])
  const items = useFilteredReviewItems(reportId, params, active, migrationState)
  const selectingFromFile = selection?.kind === 'file'
  const itemId = selectingFromFile ? undefined : (selection?.id ?? items.data?.items[0]?.id)
  const detail = useQuery({
    queryKey: keys.item(reportId, itemId ?? ''),
    queryFn: () => getAssessmentReviewItem(reportId, itemId ?? ''),
    enabled: active && Boolean(itemId)
  })
  const file = selection?.location ?? reviewLocations(detail.data)[0]
  const fileItems = useQuery({
    queryKey: keys.fileItems(reportId, file?.fileKey ?? '', items.data?.draftVersion),
    enabled: active && Boolean(file?.fileKey) && Boolean(items.data) && !items.isError,
    queryFn: async () => {
      const base = {
        fileKey: file?.fileKey,
        pageSize: 200,
        sortBy: 'line' as const,
        draftVersion: items.data?.draftVersion
      }
      const first = await getAssessmentReviewItems(reportId, { ...base, page: 1 })
      const all = [...first.items]
      for (let page = 2; page <= Math.ceil(first.total / 200); page++) {
        const next = await getAssessmentReviewItems(reportId, {
          ...base,
          page,
          draftVersion: first.draftVersion
        })
        if (next.draftVersion !== first.draftVersion)
          throw new Error('复核草稿已更新，请刷新问题定位。')
        all.push(...next.items)
      }
      return { items: all, total: first.total }
    }
  })
  const loadingFileSelection = selectingFromFile && active && !items.isError && fileItems.isPending
  if (selectingFromFile && fileItems.isSuccess) {
    const fileKey = selection.location.fileKey
    let first: { id: string; location: ReviewLocation } | undefined
    for (const item of fileItems.data.items) {
      for (const location of reviewLocations(item)) {
        if (location.fileKey === fileKey && (!first || location.line < first.location.line))
          first = { id: item.id, location }
      }
    }
    // 在渲染提交前同步默认问题和定位，避免先展示文件首行或上一个文件的依据。
    if (first) setSelection({ kind: 'item', ...first })
  }
  const sourceLine = jump && jump.fileKey === file?.fileKey ? jump.line : (file?.line ?? 1)
  const startLine = sourceChunkStart(sourceLine)
  const context = useQuery({
    queryKey: keys.sourceContext(reportId, file?.fileKey ?? '', { startLine }),
    queryFn: () => getAssessmentSourceContext(reportId, file?.fileKey ?? '', { startLine }),
    enabled: active && Boolean(file?.fileKey) && !loadingFileSelection
  })
  const preserveSelection = () => {
    if (!selection && itemId) setSelection({ kind: 'item', id: itemId, location: file })
  }
  const filter = (change: Partial<ReviewListParams>) => {
    if (Object.keys(change).some((key) => key !== 'sortBy' && key !== 'sortOrder'))
      setCheckedIds([])
    setParams((old) => ({
      ...old,
      ...change,
      page: 1,
      draftVersion: migrationState ? undefined : items.data?.draftVersion
    }))
    if (migrationState || params.enhancement || 'enhancement' in change) {
      setSelection(undefined)
      setJump(undefined)
    } else preserveSelection()
  }
  const paginate = (page: number, pageSize: number) => {
    setParams((old) => ({
      ...old,
      page: pageSize === old.pageSize ? page : 1,
      pageSize,
      draftVersion: migrationState ? undefined : items.data?.draftVersion
    }))
    if (migrationState || params.enhancement) {
      setSelection(undefined)
      setJump(undefined)
    } else preserveSelection()
  }
  const refresh = () => {
    setParams((old) => ({ ...old, draftVersion: undefined }))
    void client.invalidateQueries({ queryKey: keys.report(reportId) })
    void client.invalidateQueries({ queryKey: projectQueryKeys.evaluationReport(reportId) })
  }
  const synchronize = async (
    result?: ReviewPatchResponse | ManualReviewItemResponse | FixListConfirmationResult
  ) => {
    const nextParams = {
      ...params,
      page: migrationState ? 1 : params.page,
      draftVersion: undefined
    }
    await client.cancelQueries({ queryKey: keys.report(reportId) })
    setCheckedIds([])
    // 幂等重放可能返回旧摘要；写后始终读取当前版本，不把旧版本再次钉住。
    setParams(nextParams)
    await client.invalidateQueries({ queryKey: keys.report(reportId), refetchType: 'none' })
    const updated = await client.fetchQuery({
      queryKey: keys.items(reportId, nextParams),
      queryFn: () => getAssessmentReviewItems(reportId, nextParams)
    })
    const lastPage = Math.max(1, Math.ceil(updated.total / (nextParams.pageSize ?? 10)))
    if ((nextParams.page ?? 1) > lastPage) {
      const corrected = { ...nextParams, page: lastPage }
      setParams(corrected)
      await client.fetchQuery({
        queryKey: keys.items(reportId, corrected),
        queryFn: () => getAssessmentReviewItems(reportId, corrected)
      })
    }
    if (
      params.enhancement &&
      result &&
      'changedItems' in result &&
      result.changedItems.some((item) => item.id === itemId)
    ) {
      setSelection(undefined)
      setJump(undefined)
    }
    if (result && 'item' in result) {
      setSelection({ kind: 'item', id: result.item.id, location: reviewLocations(result.item)[0] })
      setJump(undefined)
      setNavigationVersion((value) => value + 1)
    }
    await Promise.all([
      // 避免重新请求旧版本分页和旧版本定位，造成成功写入后的无意义 409。
      client.refetchQueries({
        queryKey: keys.report(reportId),
        type: 'active',
        predicate: (query) => !['items', 'file-items'].includes(String(query.queryKey[3]))
      }),
      client.invalidateQueries({ queryKey: projectQueryKeys.evaluationReport(reportId) })
    ])
  }
  const navigate = (next: ReviewSelection) => {
    setNavigationVersion((version) => version + 1)
    setSelection(next)
    setJump(undefined)
  }
  const selectItem = (id: string) => navigate({ kind: 'item', id })
  const filterMigrationState = (state?: MigrationReviewState) => {
    setCheckedIds([])
    setMigrationState(state)
    setParams((old) => ({ ...old, page: 1, draftVersion: undefined }))
    setSelection(undefined)
    setJump(undefined)
  }
  const nextPending = async () => {
    const version = items.data?.draftVersion
    if (pendingRequest.current || version === undefined) return
    pendingRequest.current = true
    setNextPendingBusy(true)
    setNextPendingError(false)
    const fetchPage = (page: number) => {
      const query = {
        page,
        pageSize: 1,
        reviewState: 'PENDING_REVIEW' as const,
        draftVersion: version
      }
      return client.fetchQuery({
        queryKey: keys.items(reportId, query),
        queryFn: () => getAssessmentReviewItems(reportId, query)
      })
    }
    try {
      let page = pendingCursor.current?.version === version ? pendingCursor.current.page : 1
      let result = await fetchPage(page)
      if (result.items[0]?.id === itemId && result.total > 1) {
        page = (page % result.total) + 1
        result = await fetchPage(page)
      }
      if (result.items[0]?.reviewState === 'PENDING_REVIEW' && result.draftVersion === version) {
        selectItem(result.items[0].id)
        pendingCursor.current = { version, page: (page % result.total) + 1 }
      } else {
        refresh()
        setNextPendingError(true)
      }
    } catch {
      setNextPendingError(true)
      refresh()
    } finally {
      pendingRequest.current = false
      setNextPendingBusy(false)
    }
  }
  return {
    checkedIds,
    setCheckedIds,
    synchronize,
    items,
    detail,
    context,
    fileItems,
    loadingFileSelection,
    params,
    migrationState,
    itemId,
    file,
    startLine,
    navigationVersion,
    conflict: isAxiosError(items.error) && items.error.response?.status === 409,
    filter,
    filterMigrationState,
    paginate,
    refresh,
    sourceLine,
    selectItem,
    nextPending,
    nextPendingBusy,
    nextPendingError,
    selectFile: (location: ReviewLocation) => navigate({ kind: 'file', location }),
    selectLocatedItem: (id: string, location: ReviewLocation) =>
      navigate({ kind: 'item', id, location }),
    selectEvidenceLocation: (location: ReviewLocation) => {
      if (itemId) navigate({ kind: 'item', id: itemId, location })
    },
    jumpToLine: (line: number) => {
      if (!file) return
      setJump({ fileKey: file.fileKey, line })
      setNavigationVersion((version) => version + 1)
    }
  }
}

export function useAssessmentSourceTree(reportId: string, active = true, parentKey?: string) {
  const [folders, setFolders] = useState<Array<{ key: string; name: string }>>([])
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(1)
  const params = {
    parentKey: keyword ? undefined : (folders.at(-1)?.key ?? parentKey),
    keyword: keyword || undefined,
    page,
    pageSize: 50
  }
  const query = useQuery({
    queryKey: keys.sourceFiles(reportId, params),
    enabled: active,
    queryFn: () => getAssessmentSourceFiles(reportId, params)
  })
  return {
    query,
    folders,
    keyword,
    page,
    search: (value: string) => {
      setKeyword(value.trim())
      setPage(1)
    },
    enter: (key: string, name: string) => {
      setFolders((old) => (keyword ? [{ key, name }] : [...old, { key, name }]))
      setKeyword('')
      setPage(1)
    },
    back: () => {
      if (keyword) setKeyword('')
      else setFolders((old) => old.slice(0, -1))
      setPage(1)
    },
    changePage: setPage
  }
}
export type AssessmentReviewBrowser = ReturnType<typeof useAssessmentReviewBrowser>
