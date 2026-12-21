import type { PageResponse } from '@/types'
import type {
  AssessmentGenerateRequest,
  AssessmentGenerationTask,
  AssessmentInputPreview,
  AssessmentLatest,
  AssessmentReadiness,
  AssessmentSourceContext,
  AssessmentSourceNode,
  FixListConfirmation,
  FixListConfirmationDetail,
  FixListConfirmationResult,
  ManualReviewItemRequest,
  ManualReviewItemResponse,
  ReviewItemDetail,
  ReviewItemsResponse,
  ReviewListParams,
  ReviewPatchRequest,
  ReviewPatchResponse,
  SourceContextParams,
  SourceFilesParams
} from '@/types/project/assessment-review'

import request from '../request'

const evaluation = (projectId: string) => `/projects/${projectId}/reports/evaluation`
const report = (reportId: string) => `/reports/${reportId}`
const writeConfig = (key: string) => ({ headers: { 'Idempotency-Key': key } })

export function getAssessmentReadiness(projectId: string, sourceRevisionId?: string) {
  return request.get<AssessmentReadiness>(`${evaluation(projectId)}/readiness`, {
    params: { sourceRevisionId }
  })
}

export function getAssessmentInputPreview(
  projectId: string,
  params: ReviewListParams & { sourceRevisionId?: string } = {}
) {
  return request.get<PageResponse<AssessmentInputPreview>>(
    `${evaluation(projectId)}/input-preview`,
    {
      params,
      suppressErrorToast: true
    }
  )
}

export function generateAssessment(
  projectId: string,
  body: AssessmentGenerateRequest,
  idempotencyKey: string
) {
  return request.post<AssessmentGenerationTask>(
    evaluation(projectId),
    body,
    writeConfig(idempotencyKey)
  )
}

export function getAssessmentLatest(projectId: string, sourceRevisionId?: string) {
  return request.get<AssessmentLatest>(`${evaluation(projectId)}/latest`, {
    params: { sourceRevisionId }
  })
}

export function getAssessmentReviewItems(
  reportId: string,
  params: ReviewListParams = {},
  signal?: AbortSignal
) {
  return request.get<ReviewItemsResponse>(`${report(reportId)}/review-items`, {
    params,
    ...(signal ? { signal } : {})
  })
}

export function getAssessmentReviewItem(
  reportId: string,
  itemId: string,
  params: { include?: 'history'; historyPage?: number; historyPageSize?: number } = {}
) {
  return request.get<ReviewItemDetail>(`${report(reportId)}/review-items/${itemId}`, { params })
}

export function patchAssessmentReviewItems(
  reportId: string,
  body: ReviewPatchRequest,
  idempotencyKey: string
) {
  return request.patch<ReviewPatchResponse>(
    `${report(reportId)}/review-items`,
    body,
    writeConfig(idempotencyKey)
  )
}

export function addAssessmentManualItem(
  reportId: string,
  body: ManualReviewItemRequest,
  idempotencyKey: string
) {
  return request.post<ManualReviewItemResponse>(
    `${report(reportId)}/review-items`,
    body,
    writeConfig(idempotencyKey)
  )
}

export function getAssessmentSourceFiles(reportId: string, params: SourceFilesParams = {}) {
  return request.get<PageResponse<AssessmentSourceNode>>(`${report(reportId)}/source-files`, {
    params
  })
}

export function getAssessmentSourceContext(
  reportId: string,
  fileKey: string,
  params: SourceContextParams = {}
) {
  return request.get<AssessmentSourceContext>(
    `${report(reportId)}/source-files/${encodeURIComponent(fileKey)}/context`,
    { params }
  )
}

export function confirmAssessmentFixList(
  reportId: string,
  expectedVersion: number,
  idempotencyKey: string
) {
  return request.post<FixListConfirmationResult>(
    `${report(reportId)}/fix-list-confirmations`,
    { expectedVersion },
    writeConfig(idempotencyKey)
  )
}

export function getAssessmentConfirmations(
  reportId: string,
  params: { page?: number; pageSize?: number } = {}
) {
  return request.get<PageResponse<FixListConfirmation>>(
    `${report(reportId)}/fix-list-confirmations`,
    {
      params
    }
  )
}

export function getAssessmentConfirmation(
  reportId: string,
  confirmationId: string,
  params: { page?: number; pageSize?: number; scope?: 'ALL' | 'TO_FIX' } = {}
) {
  return request.get<FixListConfirmationDetail>(
    `${report(reportId)}/fix-list-confirmations/${confirmationId}`,
    { params }
  )
}

export function getAssessmentConfirmationDownloadUrl(
  reportId: string,
  confirmationId: string,
  format: 'HTML' | 'JSON'
) {
  return `/api${report(reportId)}/download?format=${format}&confirmationId=${encodeURIComponent(confirmationId)}`
}

export function searchReportSource(
  reportId: string,
  fileKey: string,
  keyword: string,
  caseSensitive: boolean,
  signal: AbortSignal
) {
  return request.get<{
    available: boolean
    fileKey: string
    sourceRevisionId: string
    contentHash: string | null
    matches: { lineNumber: number; startColumn: number; preview: string }[]
    truncated: boolean
  }>(report(reportId) + '/source-files/' + encodeURIComponent(fileKey) + '/search', {
    params: { keyword, caseSensitive, limit: 100 },
    signal,
    suppressErrorToast: true
  })
}
