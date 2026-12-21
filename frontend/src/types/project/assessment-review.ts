import type { PageResponse } from '@/types'
import type { SourceWorkspace } from '@/types/project/source-workspace'
import type { ProjectTask, ProjectTaskStatus } from '@/types/project/task'

export type AssessmentMode = 'STANDARD' | 'AI_ENHANCED'
export type AssessmentSourceType =
  | 'KB_FINDING'
  | 'DEPENDENCY_RESULT'
  | 'FLOATING_POINT_FINDING'
  | 'MEMORY_ORDER_FINDING'
  | 'AI_MIGRATION_RESULT'
export type ReviewState = 'PENDING_REVIEW' | 'TO_FIX' | 'EXCLUDED'
export type ConfirmationState =
  'UNCONFIRMED' | 'NEEDS_CONFIRMATION' | 'CONFIRMED_EMPTY' | 'CONFIRMED_WITH_ITEMS'

export interface CurrentFixList {
  available: boolean
  reportId: string | null
  confirmationId: string | null
  draftVersion: number | null
  itemCount: number
  reasonCode: string
}

export interface EnhancementSuggestionAdjustment {
  severity?: string | null
  actionable?: boolean | null
  blocking?: boolean | null
  suggestion?: string | null
  suggestionEn?: string | null
}

export interface EnhancementSuggestion {
  itemId: string
  verdict: 'KEEP' | 'REMOVE' | 'ADJUST' | 'INSERT'
  confidence: number
  reason: string
  reasonEn: string
  sourceRefs: string[]
  adjustment: EnhancementSuggestionAdjustment | null
  state: 'PROPOSED' | 'ACCEPTED' | 'OVERTURNED'
}

export interface AssessmentRunSummary {
  reportId: string
  sourceRevisionId: string
  generationSequence: number
  publishState: string
  mode: AssessmentMode
  aiSummary: Record<string, unknown>
  taskId: string
  status: ProjectTaskStatus
  title: string
  createdAt: string
  draftVersion: number | null
  reviewRevision: number | null
  /** AI 增强节（AI_ENHANCED 报告发布时携带；STANDARD 为空） */
  enhancementSummary?: EnhancementSummary | null
}

export interface EnhancementSummary {
  section: string
  counts: { KEEP: number; REMOVE: number; ADJUST: number }
  removed: Array<{ itemId: string; title: string; reason: string; reasonEn: string }>
}

export interface AssessmentGenerationBaseline {
  regenerationBaseReportId: string | null
  regenerationBaseDraftVersion: number | null
  currentReport: AssessmentRunSummary | null
  latestGeneration: AssessmentRunSummary | null
  currentFixList: CurrentFixList
}

export interface AssessmentSource {
  type: AssessmentSourceType
  available: boolean
  runId: string | null
  status: string | null
  resultVersion: string | null
  executionContext: Record<string, unknown>
  finishedAt: string | null
  reasonCode: string | null
  rawFindingCount: number
  candidateCount: number
  inheritedExcludedCount: number
  aiInputCount: number
  dischargedCount?: number
}

export interface AssessmentReadiness extends AssessmentGenerationBaseline {
  sourceRevisionId: string | null
  sourceBaseline?: {
    status: string
    reasonCode: string | null
    details?: { message?: string }
  }
  sourceWorkspace?: SourceWorkspace
  selectionToken: string
  canGenerate: boolean
  canGenerateStandard: boolean
  canGenerateAi: boolean
  recommendedMode: AssessmentMode
  generationInProgress: boolean
  aiBlockers: Array<{
    code: string
    message: string
    messageEn: string
    recoveryAction: string
  }>
  sources: AssessmentSource[]
  currentReportId: string | null
  latestGenerationId: string | null
}

export interface AssessmentLatest extends AssessmentGenerationBaseline {
  context: { sourceRevisionId: string | null }
  freshness: 'CURRENT' | 'EMPTY' | 'STALE'
  execution: AssessmentRunSummary | null
  result: AssessmentRunSummary | null
}

export interface AssessmentGenerateRequest {
  sourceRevisionId?: string | null
  mode: AssessmentMode
  selectionToken: string
  baseReportId: string | null
  expectedDraftVersion: number | null
}

export type AssessmentGenerationTask = ProjectTask & { reportId: string }

export interface ReviewCounts {
  total: number
  pendingReviewCount: number
  toFixCount: number
  excludedCount: number
  manualCount: number
}

export interface ReviewAvailability {
  writable: boolean
  contextValid: boolean
  readOnlyReason: string | null
}

export interface ReviewDraft extends ReviewAvailability {
  draftSummary: ReviewCounts & { version: number }
  currentConfirmationId: string | null
  previousConfirmationId: string | null
  confirmationState: ConfirmationState
}

/** 原始证据和 AI 输出按来源保留，由来源详情解释其字段。 */
export interface ReviewItem {
  id: string
  reportId: string
  origin: 'SCANNER' | 'MANUAL'
  sourceType: AssessmentSourceType | null
  sourceRunId: string | null
  sourceRefId: string | null
  title: string
  titleEn: string | null
  fileKey: string | null
  relativePath: string | null
  startLine: number | null
  startColumn: number | null
  endLine: number | null
  endColumn: number | null
  reviewState: ReviewState
  restoreState: ReviewState | null
  exclusionReason: string | null
  exclusionReasonEn: string | null
  hasManualDecision: boolean
  originalSnapshot: Record<string, unknown>
  originalEvidence?: Record<string, unknown>
  aiReview: Record<string, unknown> | null
  enhancement?: EnhancementSuggestion | null
  manualDetails: Record<string, unknown> | null
  inheritance: Record<string, unknown>
  locations?: Array<Record<string, unknown>>
  riskLevel?: string | null
  findingKind?: string | null
  groupKey?: string | null
  sourceContentHash: string | null
  snippetHash: string | null
  createdBy: string
  createdAt: string
}

export interface ReviewListParams {
  page?: number
  pageSize?: number
  draftVersion?: number
  reviewState?: ReviewState
  origin?: ReviewItem['origin']
  sourceType?: AssessmentSourceType
  findingKind?: string
  riskLevel?: string
  fileKey?: string
  keyword?: string
  enhancement?: 'PROPOSED' | 'REMOVE' | 'ADJUST' | 'INSERT'
  sortBy?: 'createdAt' | 'path' | 'line' | 'riskLevel' | 'reviewState' | 'title'
  sortOrder?: 'asc' | 'desc'
}

export type ReviewItemsResponse = PageResponse<ReviewItem> &
  ReviewDraft & { draftVersion: number; filteredSummary: ReviewCounts }
export type ReviewItemDetail = ReviewItem &
  ReviewAvailability & { draftVersion: number; history?: PageResponse<Record<string, unknown>> }
export type ReviewPatchItem =
  | { id: string; action: 'INCLUDE' | 'RESTORE' }
  | { id: string; action: 'EXCLUDE'; reason: string; reasonEn?: string }
  | { id: string; action: 'ACCEPT_ENHANCEMENT' | 'OVERTURN_ENHANCEMENT' }
  | { id: string; action: 'CONFIRM_INSERT' }
export interface ReviewPatchRequest {
  expectedVersion: number
  items: ReviewPatchItem[]
}
export type ReviewPatchResponse = ReviewDraft & { changedItems: ReviewItem[] }

/** 行与 UTF-16 列均从 1 开始，终点不包含在选区内。 */
export interface SourceSelectionRange {
  startLine: number
  startColumn: number
  endLine: number
  endColumn: number
}
export interface ManualReviewItemRequest {
  expectedVersion: number
  fileKey: string
  sourceContentHash: string
  range: SourceSelectionRange
  title?: string
  titleEn?: string
  description: string
  descriptionEn?: string
  repairReason: string
  repairReasonEn?: string
}
export type ManualReviewItemResponse = ReviewDraft & { item: ReviewItem }

export interface AssessmentInputPreview {
  id: string
  sourceType: AssessmentSourceType
  sourceRunId: string
  title: string
  titleEn: string | null
  riskLevel: string | null
  relativePath: string | null
  startLine: number | null
  fileKey: string | null
  inheritedExcluded: boolean
  aiIncluded: boolean
  aiReason: 'REVIEW_REQUIRED' | 'INHERITED_EXCLUSION'
}

export interface AssessmentSourceNode {
  fileKey: string
  path: string
  name: string
  parentKey: string | null
  kind: 'DIRECTORY' | 'FILE'
  contextAvailable: boolean
  reasonCode: string | null
  findingCount: number
  pendingReviewCount: number
  toFixCount: number
  excludedCount: number
}
export interface SourceFilesParams {
  parentKey?: string
  keyword?: string
  page?: number
  pageSize?: number
}
export interface SourceContextParams {
  startLine?: number
  endLine?: number
}
export interface AssessmentSourceContext {
  fileKey: string
  path: string
  sourceRevisionId: string
  contentHash: string | null
  totalLines: number | null
  contextAvailable: boolean
  startLine?: number
  endLine?: number
  reasonCode?: string
  message?: string
  messageEn?: string
  lines: Array<{ lineNumber: number; text: string }>
}

export interface FixListConfirmation {
  id: string
  draftVersion: number
  itemCount: number
  reviewedItemCount: number
  confirmedAt: string
  confirmedBy: string
}
export interface FixListConfirmationMetadata extends FixListConfirmation {
  reportId: string
  htmlArtifactId: string | null
  jsonArtifactId: string | null
  excludedCount: number
  pendingReviewCount: number
  confirmationState: 'CONFIRMED_EMPTY' | 'CONFIRMED_WITH_ITEMS'
}

export type FixListConfirmationResult = FixListConfirmationMetadata & {
  confirmationId: string
  availableForCurrentWorkflow: boolean
  confirmationState: 'CONFIRMED_EMPTY' | 'CONFIRMED_WITH_ITEMS'
}
/** 确认接口的条目外壳与草稿列表不同；snapshot 是数据库原始字段快照。 */
export interface ConfirmedReviewItem {
  itemId: string
  reviewState: ReviewState
  snapshot: Record<string, unknown>
}
export type FixListConfirmationDetail = FixListConfirmationMetadata &
  PageResponse<ConfirmedReviewItem> & {
    confirmationId: string
    availableForCurrentWorkflow: boolean
  }

export type AssessmentReviewMetadata = AssessmentRunSummary &
  Partial<ReviewDraft> & { writable: boolean }
