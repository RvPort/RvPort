import type { PageResponse } from '@/types'
import type {
  AiMigrationArtifactContent,
  AiMigrationArtifactKind,
  AiMigrationDownloadKind,
  AiMigrationEdit,
  AiMigrationEditorWorkspace,
  AiMigrationFixDiff,
  AiMigrationHistoryEntry,
  AiMigrationOptimization,
  AiMigrationOptimizeDiff,
  AiMigrationRollbackRequest,
  AiMigrationRollbackResponse,
  AiMigrationRun,
  AiMigrationSavedCommit,
  AiMigrationVerification
} from '@/types/project/ai-migration'
import type { ProjectTask } from '@/types/project/task'

import request from '../request'

export function createProjectAiMigration(projectId: string, confirmationId?: string) {
  return request.post<ProjectTask>(
    `/projects/${projectId}/ai-migrations`,
    confirmationId ? { confirmationId } : {},
    { suppressErrorToast: true }
  )
}

export function getProjectAiMigrations(projectId: string, page = 0, signal?: AbortSignal) {
  return request.get<PageResponse<AiMigrationRun>>(`/projects/${projectId}/ai-migrations`, {
    params: { page, pageSize: 20 },
    signal,
    suppressErrorToast: true
  })
}

export function getAiMigrationRun(runId: string) {
  return request.get<AiMigrationRun>(`/ai-migrations/${runId}`, { suppressErrorToast: true })
}

export function createMigrationVerification(projectId: string, migrationRunId: string) {
  return request.post<ProjectTask>(
    `/projects/${projectId}/ai-migrations/${migrationRunId}/verification`,
    {},
    { suppressErrorToast: true }
  )
}

export function getMigrationVerifications(
  projectId: string,
  migrationRunId: string,
  signal?: AbortSignal
) {
  return request.get<AiMigrationVerification[]>(
    `/projects/${projectId}/ai-migrations/${migrationRunId}/verifications`,
    { signal, suppressErrorToast: true }
  )
}

export function getAiMigrationArtifactContent(
  runId: string,
  kind: AiMigrationArtifactKind,
  artifactVersion: number
) {
  return request.get<AiMigrationArtifactContent>(`/ai-migrations/${runId}/artifacts/${kind}`, {
    params: { artifactVersion },
    suppressErrorToast: true
  })
}

export function getAiMigrationArtifactDownloadUrl(
  runId: string,
  kind: AiMigrationDownloadKind,
  artifactVersion: number
) {
  return `/api/ai-migrations/${runId}/artifacts/${kind}/download?artifactVersion=${artifactVersion}`
}

/** 构建验证产物下载地址（VERIFY_RESULT/VERIFY_SCAN_RESULT/VERIFY_REPORT；kind 对齐后端路由）。 */
export function getMigrationVerificationArtifactDownloadUrl(
  verifyRunId: string,
  kind: 'verify_result' | 'verify_scan_result' | 'verify_report'
) {
  return `/api/ai-migrations/verifications/${verifyRunId}/artifacts/${kind}/download`
}

/** 构建验证修复 diff 预览（verifiedHead..HEAD 区间补丁；hasFixes=false 时后四项为 null）。 */
export function getVerificationFixDiff(verifyRunId: string, signal?: AbortSignal) {
  return request.get<AiMigrationFixDiff>(`/ai-migrations/verifications/${verifyRunId}/fix-diff`, {
    signal,
    suppressErrorToast: true
  })
}

export function getAiMigrationHistory(runId: string, signal?: AbortSignal) {
  return request.get<AiMigrationHistoryEntry[]>(`/ai-migrations/${runId}/history`, {
    signal,
    suppressErrorToast: true
  })
}

export function getAiMigrationRepoFile(
  runId: string,
  path: string,
  ref: string,
  signal?: AbortSignal
) {
  return request.get<string>(`/ai-migrations/${runId}/repo-file`, {
    params: { path, ref },
    signal,
    suppressErrorToast: true
  })
}

export function rollbackAiMigration(runId: string, body: AiMigrationRollbackRequest, key: string) {
  return request.post<AiMigrationRollbackResponse>(`/ai-migrations/${runId}/rollback`, body, {
    headers: { 'Idempotency-Key': key },
    suppressErrorToast: true
  })
}

export function getAiMigrationEditor(runId: string, signal?: AbortSignal) {
  return request.get<AiMigrationEditorWorkspace>(`/ai-migrations/${runId}/editor`, {
    signal,
    suppressErrorToast: true
  })
}

export function getAiMigrationEditorFile(
  runId: string,
  ref: string,
  path: string,
  signal?: AbortSignal
) {
  return request.get<string>(`/ai-migrations/${runId}/editor/file`, {
    params: { ref, path },
    signal,
    suppressErrorToast: true
  })
}

export function saveAiMigrationEdits(
  runId: string,
  baseCommit: string,
  changes: AiMigrationEdit[]
) {
  return request.post<AiMigrationSavedCommit>(
    `/ai-migrations/${runId}/editor/commits`,
    { baseCommit, changes },
    { suppressErrorToast: true }
  )
}

export function getAiMigrationManualCommits(runId: string, signal?: AbortSignal) {
  return request.get<AiMigrationHistoryEntry[]>(`/ai-migrations/${runId}/editor/commits`, {
    signal,
    suppressErrorToast: true
  })
}

export function getAiMigrationManualPatchUrl(runId: string, commit: string) {
  return `/api/ai-migrations/${runId}/editor/commits/${commit}/patch?download=true`
}

/** 性能优化第三步（AI_MIGRATION_OPTIMIZE）API。 */
export function createMigrationOptimization(projectId: string, migrationRunId: string) {
  return request.post<ProjectTask>(
    `/projects/${projectId}/ai-migrations/${migrationRunId}/optimization`,
    {},
    { suppressErrorToast: true }
  )
}

export function getMigrationOptimizations(
  projectId: string,
  migrationRunId: string,
  signal?: AbortSignal
) {
  return request.get<AiMigrationOptimization[]>(
    `/projects/${projectId}/ai-migrations/${migrationRunId}/optimizations`,
    { signal, suppressErrorToast: true }
  )
}

/** 性能优化产物下载地址（OPTIMIZE_RESULT：optimize_result.json）。 */
export function getMigrationOptimizationArtifactDownloadUrl(optimizeRunId: string) {
  return `/api/ai-migrations/optimizations/${optimizeRunId}/optimize-result`
}

/** 性能优化 diff 预览（appliedCommit 相对父提交；hasDiff=false 时后两项为 null）。 */
export function getOptimizationDiff(optimizeRunId: string, signal?: AbortSignal) {
  return request.get<AiMigrationOptimizeDiff>(
    `/ai-migrations/optimizations/${optimizeRunId}/optimize-diff`,
    {
      signal,
      suppressErrorToast: true
    }
  )
}

/** 读取已发布进源码树的验证报告（docs/verification/<目标>/report.md+coverage.txt 文本）。 */
export function getVerificationReports(verifyRunId: string, signal?: AbortSignal) {
  return request.get<import('@/types/project/ai-migration').AiMigrationVerifyReportView[]>(
    `/ai-migrations/verifications/${verifyRunId}/reports`,
    { signal, suppressErrorToast: true }
  )
}

// 两个下载接口直接返回 JSON 文件。仅为成功响应补上 request 拦截器所需的 data 外层。
function readResultFile(path: string, signal: AbortSignal) {
  return request.get<unknown>(path, {
    signal,
    suppressErrorToast: true,
    transformResponse(raw: unknown, _headers, status) {
      let parsed = raw
      if (typeof raw === 'string') {
        try {
          parsed = JSON.parse(raw)
        } catch {
          return raw
        }
      }
      return status === 200 ? { data: parsed } : parsed
    }
  })
}
export function getVerificationResult(id: string, signal: AbortSignal) {
  return readResultFile(
    '/ai-migrations/verifications/' + id + '/artifacts/verify_result/download',
    signal
  )
}
export function getOptimizationResult(id: string, signal: AbortSignal) {
  return readResultFile('/ai-migrations/optimizations/' + id + '/optimize-result', signal)
}
