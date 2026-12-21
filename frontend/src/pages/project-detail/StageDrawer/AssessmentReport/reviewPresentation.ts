import type {
  AssessmentSourceContext,
  AssessmentSourceType,
  EnhancementSuggestion,
  ReviewItem,
  ReviewState
} from '@/types/project/assessment-review'

export const reviewRisks: Record<string, { label: string; color: string }> = {
  CRITICAL: { label: '严重', color: 'red' },
  HIGH: { label: '高风险', color: 'volcano' },
  MEDIUM: { label: '中风险', color: 'orange' },
  LOW: { label: '低风险', color: 'blue' },
  INFO: { label: '信息', color: 'default' },
  COMMENT: { label: '说明', color: 'default' }
}

export const suggestionLabels: Record<EnhancementSuggestion['verdict'], string> = {
  KEEP: '建议保留',
  REMOVE: '建议排除',
  ADJUST: '建议调整',
  INSERT: '建议新增'
}

export const suggestionStates: Record<EnhancementSuggestion['state'], string> = {
  PROPOSED: '待处理',
  ACCEPTED: '已采纳',
  OVERTURNED: '未采纳'
}

export const reviewStateLabels: Record<ReviewState, string> = {
  PENDING_REVIEW: '待复核',
  TO_FIX: '待修复',
  EXCLUDED: '已排除'
}
export const reviewStateColors: Record<ReviewState, 'warning' | 'success' | 'default'> = {
  PENDING_REVIEW: 'warning',
  TO_FIX: 'success',
  EXCLUDED: 'default'
}
export function sourceReviewStatus(counts: {
  toFixCount: number
  pendingReviewCount: number
  excludedCount: number
}) {
  if (counts.toFixCount > 0) return { state: 'TO_FIX' as const, count: counts.toFixCount }
  if (counts.pendingReviewCount > 0)
    return { state: 'PENDING_REVIEW' as const, count: counts.pendingReviewCount }
  if (counts.excludedCount > 0) return { state: 'EXCLUDED' as const, count: counts.excludedCount }
  return undefined
}
export const reviewSourceLabels: Record<AssessmentSourceType, string> = {
  KB_FINDING: '知识库扫描',
  DEPENDENCY_RESULT: '依赖分析',
  FLOATING_POINT_FINDING: '浮点分析',
  MEMORY_ORDER_FINDING: '内存序分析',
  AI_MIGRATION_RESULT: 'AI 迁移结果'
}
const migrationStates = {
  NOT_MIGRATED: { label: '未迁移', color: 'default' },
  MIGRATED: { label: '已迁移', color: 'success' },
  MIGRATION_NO_WORK: { label: '无需迁移', color: 'default' },
  MIGRATION_PENDING: { label: '迁移待处理', color: 'warning' },
  MIGRATION_FAILED: { label: '迁移失败', color: 'error' }
}
export type MigrationReviewState = keyof typeof migrationStates
export const migrationStateOptions = Object.entries(migrationStates).map(([value, { label }]) => ({
  value: value as MigrationReviewState,
  label
}))

export function migrationPresentation(item: ReviewItem) {
  const state = item.originalSnapshot.migrationState
  return typeof state === 'string' && Object.hasOwn(migrationStates, state)
    ? migrationStates[state as MigrationReviewState]
    : undefined
}

export function itemMigrationRunId(item: ReviewItem) {
  const id = item.originalSnapshot.migrationRunId
  return typeof id === 'string' && /^[a-z0-9-]+$/i.test(id) ? id : undefined
}
export function itemSource(item: ReviewItem) {
  return item.origin === 'MANUAL'
    ? '人工补充'
    : item.sourceType
      ? reviewSourceLabels[item.sourceType]
      : '分析发现'
}
export interface ReviewLocation {
  fileKey: string
  path: string
  line: number
}
export function fileIssuePageIndices(total: number, current: number): Array<number | null> {
  if (total <= 0) return []
  if (total <= 7) return Array.from({ length: total }, (_, index) => index)
  const start = Math.max(1, Math.min(current - 1, total - 4))
  const indices = [0, start, start + 1, start + 2, total - 1]
  const result: Array<number | null> = []
  for (const index of indices) {
    const previous = result.at(-1)
    if (typeof previous === 'number' && index - previous > 1) result.push(null)
    result.push(index)
  }
  return result
}
export function reviewLocations(item?: ReviewItem): ReviewLocation[] {
  if (!item) return []
  const candidates = [
    ...(item.fileKey
      ? [{ fileKey: item.fileKey, path: item.relativePath, startLine: item.startLine }]
      : []),
    ...(Array.isArray(item.locations) ? item.locations : [])
  ]
  const result = new Map<string, ReviewLocation>()
  for (const location of candidates) {
    if (typeof location.fileKey !== 'string' || !location.fileKey) continue
    const line =
      typeof location.startLine === 'number' &&
      Number.isInteger(location.startLine) &&
      location.startLine > 0
        ? location.startLine
        : 1
    const path = typeof location.path === 'string' ? location.path : location.fileKey
    const key = `${location.fileKey}:${line}`
    if (!result.has(key)) result.set(key, { fileKey: location.fileKey, path, line })
  }
  return [...result.values()]
}
export function sourceReason(code?: string | null) {
  const reasons: Record<string, string> = {
    BINARY_FILE: '该文件为二进制文件，无法显示文本源码。',
    INVALID_UTF8: '该文件不是可读取的 UTF-8 文本。',
    FILE_TOO_LARGE: '该文件超过源码浏览大小限制。',
    PATH_UNSAFE: '该源码路径不可安全读取。',
    SOURCE_CONTENT_CHANGED: '固定源码内容校验失败，无法显示。',
    SOURCE_CONTEXT_UNAVAILABLE: '该报告版本的源码内容不可用。'
  }
  return reasons[code ?? ''] ?? '该报告版本的源码内容不可用。'
}

export function validSourceContext(
  value: AssessmentSourceContext,
  revision: string,
  fileKey?: string
) {
  return (
    value.sourceRevisionId === revision &&
    (!fileKey || value.fileKey === fileKey) &&
    typeof value.contentHash === 'string' &&
    Number.isInteger(value.startLine) &&
    (value.startLine ?? 0) > 0 &&
    Array.isArray(value.lines) &&
    value.lines.every(
      (line, index) =>
        line.lineNumber === (value.startLine ?? 1) + index && typeof line.text === 'string'
    ) &&
    value.lines.length === (value.endLine ?? 0) - (value.startLine ?? 1) + 1
  )
}

const evidenceReasons: Readonly<Record<string, string>> = {
  'input-or-relation-unknown': '目前无法确认输入或相关条件，证据不足以判断迁移影响。',
  'candidate-evidence-not-sufficient': '候选项证据不足，需要进一步核对。'
}

export function reviewEvidenceText(text: string) {
  return Object.hasOwn(evidenceReasons, text) ? evidenceReasons[text] : text
}
