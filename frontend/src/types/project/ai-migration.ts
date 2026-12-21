import type { ProjectTaskStatus } from './task'

export type AiMigrationArtifactKind = 'diff' | 'result'
export type AiMigrationDownloadKind = AiMigrationArtifactKind | 'source' | 'patch-series'

export interface AiMigrationHistoryEntry {
  hash: string
  shortHash: string
  message: string
  type: string | null
  stage: string | null
  src: string | null
  reason: string | null
  label: string
  structured: boolean
  time: string
  current: boolean
}

export interface AiMigrationRollbackRequest {
  target: 'working-tree' | 'commit' | 'hard'
  commitHash?: string
  expectedProjectHeadCommit: string
  expectedWorkspaceVersion: number
}

export interface AiMigrationRollbackResponse {
  state: 'COMPLETED' | 'FAILED' | 'RECOVERY_REQUIRED'
  reasonCode: string | null
  head: string | null
  artifactTypes: string[]
}

export interface AiMigrationEditorWorkspace {
  aiCommit: string
  head: string
  files: string[]
}

export interface AiMigrationEdit {
  path: string
  content: string
}

export interface AiMigrationSavedCommit {
  baseCommit: string
  commit: string
  runHead?: string
  published?: boolean | 'true' | 'false' | null
  projectCommit?: string
  sourceRevisionId?: string
}

export interface AiMigrationRun {
  id: string
  projectId: string
  taskId: string | null
  scanRunId: string | null
  sourceRevisionId: string | null
  reportId?: string | null
  status: ProjectTaskStatus
  summary: {
    missingCount?: number
    artifactVersion?: number
    migrationProjectionState?: string
    sourcePublication?: { status?: string; commit?: string | null }
  } | null
  itemCount: number
  doneCount: number
  falsePositiveCount: number
  pendingCount: number
  createdAt: string
  artifacts: Array<{ id: string; artifactType: string; summary?: { runCommit?: string } | null }>
}

export interface AiMigrationArtifactContent {
  kind: AiMigrationArtifactKind
  filename: string
  content: string
  truncated: boolean
}

/** 构建验证运行（后端 AiMigrationVerifyResponse）：summary 键由后端 Verdict/Runtime 写入。 */
export type AiMigrationVerificationStatus =
  'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'TIMEOUT'

export interface AiMigrationVerificationArtifact {
  id: string
  artifactType: string
  contentType?: string | null
  sizeBytes: number
  summary: { artifactVersion?: number } | null
  createdAt: string
}

export interface AiMigrationVerification {
  id: string
  projectId: string
  taskId: string | null
  migrationRunId: string
  status: AiMigrationVerificationStatus
  summary: {
    verifiedHead?: string | null
    verifyEndHead?: string | null
    verifyStatus?: 'PASS' | 'PARTIAL' | 'FAIL'
    verifyPartial?: boolean
    finalLine?: string | null
    failureReason?: string | null
    targetCount?: number
    passedCases?: number
    failedCases?: number
    skippedCases?: number
    roundsExceeded?: boolean
    reportSkipped?: boolean
    reportPublication?: {
      status: 'PUBLISHED' | 'SKIPPED' | 'FAILED'
      reason?: string
      projectCommit?: string
      sourceRevisionId?: string
      targets?: number
    }
    sourcePublication?: AiMigrationSourcePublication
  } | null
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  artifacts: AiMigrationVerificationArtifact[]
}

/** 验证修复 diff 预览（后端 FixDiffView）：hasFixes=false 时后四项为 null。 */
/** 验证报告（docs/verification/<目标>/）单目标视图：文本未读取到的字段为 null。 */
export interface AiMigrationVerifyReportView {
  target: string
  report: string | null
  coverage: string | null
}

export interface AiMigrationFixDiff {
  hasFixes: boolean
  baseRef?: string | null
  headRef?: string | null
  reason?: string | null
  files?: string[] | null
  patch?: string | null
}

export type AiMigrationResultStatus = 'DONE' | 'NO_WORK_NEEDED' | 'PENDING'

export interface AiMigrationResultEntry {
  id: string
  status: AiMigrationResultStatus
  changeSummary?: string
  files: string[]
  reason?: string
}

export interface AiMigrationResult {
  expectedCount: number
  missingCount: number
  unknownIds: string[]
  duplicateIds: string[]
  entries: AiMigrationResultEntry[]
}

/** 性能优化第三步：AI_MIGRATION_OPTIMIZE 任务运行状态（对齐 verify 状态集）。 */
export type AiMigrationOptimizationStatus =
  'PENDING' | 'RUNNING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'TIMEOUT'

export interface OptimizationRegression {
  correctness?: 'PASS' | 'FAIL' | 'NOT_RUN'
  l2_regress?: 'PASS' | 'FAIL' | 'NOT_RUN'
  note?: string
}

/** optimize_result.json 的单热点条目（技能 §6.1 schema 子集，前端表格消费）。 */
export interface AiMigrationOptimizeHotspot {
  hotspot: string
  files?: string[]
  tier?: 'hot' | 'warm' | 'cold'
  conclusion?: string
  regression?: OptimizationRegression
  strategy?: string
  environment?: string
  comparisons?: { label: string; before: number; after: number }[]
}

/** 发布状态（源码管理 BASELINE_PENDING 语义；OPTIMIZE/VERIFY 自动发布共用形态）。 */
export interface AiMigrationSourcePublication {
  status:
    'PUBLISHED' | 'NO_FIX' | 'FAST_FORWARD_BLOCKED' | 'PUBLISH_FAILED' | 'WORKSPACE_UNAVAILABLE'
  projectCommit?: string
  sourceRevisionId?: string
  published?: boolean
  reason?: string
  workspaceState?: string
}

/** 性能优化 diff 预览（appliedCommit 相对父提交；hasDiff=false 时后两项为 null）。 */
export interface AiMigrationOptimizeDiff {
  hasDiff: boolean
  files: string[] | null
  patch: string | null
}

/** 性能优化运行（含归档产物；summary 携带热点数与 verifiedHead 锚点）。 */
export interface AiMigrationOptimization {
  id: string
  projectId: string
  taskId: string | null
  migrationRunId: string
  verifyRunId: string | null
  status: AiMigrationOptimizationStatus
  summary: {
    verifiedHead?: string
    hotspotCount?: number
    firstHotspot?: string | null
    failureReason?: string | null
    appliedCommit?: string
    sourcePublication?: AiMigrationSourcePublication
  } | null
  createdAt: string
  startedAt?: string | null
  finishedAt?: string | null
  artifacts: AiMigrationVerificationArtifact[]
}
