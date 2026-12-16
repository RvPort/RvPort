import request from '../request'

/** 发起 AI 增强扫描任务（执行器版，AI_ENHANCE_SCAN）。 */
export function createEnhancementScan(projectId: string, scanRunId: string, idempotencyKey: string) {
  return request.post<Record<string, string>>(
    `/projects/${projectId}/enhancement-scans`,
    { scanRunId },
    { headers: { 'Idempotency-Key': idempotencyKey } }
  )
}

/** 查询增强扫描运行详情。 */
export function getEnhancementScan(projectId: string, runId: string) {
  return request.get<Record<string, unknown>>(`/projects/${projectId}/enhancement-scans/${runId}`)
}
