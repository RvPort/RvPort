import type {
  AiMigrationHistoryEntry,
  AiMigrationOptimization,
  AiMigrationVerification
} from '@/types/project/ai-migration'
import type { ProjectTaskStatus } from '@/types/project/task'
import { getTaskStatusPresentation } from '@/utils/display'

import { type MigrationFlowStep, migrationStepTitles } from '../../components/migrationFlow'
import {
  isActiveVerification,
  verificationLabel
} from '../../components/VerificationPanel/presentation'
import { isActiveMigration } from '../runs'
import type { OptimizationResult } from '../stageArtifacts'

export function optimizationPresentation(
  record: AiMigrationOptimization,
  result?: OptimizationResult,
  loading = false
): Omit<MigrationFlowStep, 'title'> {
  switch (record.status) {
    case 'PENDING':
      return { label: '等待优化', status: 'process' }
    case 'RUNNING':
      return { label: '优化进行中', status: 'process' }
    case 'CANCELLED':
      return { label: '已取消', status: 'error' }
    case 'TIMEOUT':
      return { label: '执行超时', status: 'error' }
    case 'FAILED':
      return { label: '优化失败', status: 'error' }
  }
  // 任务成功只说明执行器正常退出，优化和回归结论由产物决定。
  if (!result) return { label: loading ? '正在读取结论' : '优化结论不可用', status: 'wait' }
  if (result.failed) return { label: '优化失败', status: 'error' }
  if (result.regressionFailed) return { label: '回归未通过', status: 'error' }
  return {
    label: result.hotspots.length || record.summary?.appliedCommit ? '优化完成' : '无需优化',
    status: 'finish'
  }
}

export type VerificationVersion = 'current' | 'historical' | 'unknown'

export function verificationVersion(
  record: AiMigrationVerification | undefined,
  currentHead: string | undefined,
  history: readonly AiMigrationHistoryEntry[] = []
): VerificationVersion {
  const verified = record?.summary?.verifyEndHead ?? record?.summary?.verifiedHead
  if (!currentHead || !verified) return 'unknown'
  if (currentHead === verified) return 'current'

  // 验证收尾会在已验证提交上自动发布报告。只跨过从当前 HEAD 开始的连续报告提交。
  if (history[0]?.hash !== currentHead || !history[0].current) return 'historical'
  for (const entry of history) {
    if (entry.hash === verified) return 'current'
    if (!isReportCommit(entry)) break
  }
  return 'historical'
}

export function migrationWorkflowSteps(
  status: ProjectTaskStatus,
  verification: AiMigrationVerification | undefined,
  loading: boolean,
  error: boolean,
  skipped = false,
  version: VerificationVersion = 'unknown',
  optimization?: AiMigrationOptimization,
  optimizationError = false,
  optimizationLoading = false,
  canOptimize = false,
  result?: OptimizationResult,
  resultLoading = false
): MigrationFlowStep[] {
  const migration = getTaskStatusPresentation(status, { labels: { SUCCEEDED: '已完成' } })
  const active = isActiveMigration(status)
  const verificationStep = (): MigrationFlowStep => {
    const title = migrationStepTitles[1]
    if (status !== 'SUCCEEDED')
      return { title, label: active ? '等待迁移完成' : '迁移未成功', status: 'wait' }
    if (error) return { title, label: '读取失败', status: 'error' }
    if (loading) return { title, label: '正在读取', status: 'wait' }
    if (!verification) return { title, label: skipped ? '无需验证' : '待验证', status: 'wait' }
    const label = verificationLabel(verification)
    if (isActiveVerification(verification)) return { title, label, status: 'process' }
    if (verification.status !== 'SUCCEEDED') return { title, label, status: 'error' }
    if (version === 'unknown') return { title, label: '适用版本未知', status: 'wait' }
    if (version === 'historical') return { title, label: '历史版本记录', status: 'wait' }
    const passed =
      verification.status === 'SUCCEEDED' && verification.summary?.verifyStatus === 'PASS'
    return { title, label, status: passed ? 'finish' : 'error' }
  }
  const optimizationStep = (): MigrationFlowStep => {
    const title = migrationStepTitles[2]
    if (status !== 'SUCCEEDED') return { title, label: '等待验证通过', status: 'wait' }
    if (optimizationError) return { title, label: '读取失败', status: 'error' }
    if (optimizationLoading) return { title, label: '正在读取', status: 'wait' }
    if (!optimization)
      return { title, label: canOptimize ? '待优化' : '等待验证通过', status: 'wait' }
    return { title, ...optimizationPresentation(optimization, result, resultLoading) }
  }
  return [
    {
      title: migrationStepTitles[0],
      label: migration.label,
      status: status === 'SUCCEEDED' ? 'finish' : active ? 'process' : 'error'
    },
    verificationStep(),
    optimizationStep()
  ]
}

export function isReportCommit(entry?: AiMigrationHistoryEntry) {
  return Boolean(
    entry?.hash &&
    entry.structured &&
    entry.reason === 'verify-report' &&
    entry.type === 'manual' &&
    entry.stage === 'end' &&
    entry.src === 'rvport-agent'
  )
}

// 报告发布只返回项目提交。仅当迁移仓库中的直接前一版本与验证结束版本相符，且时间唯一匹配，才关联。
export function reportVerification(
  entry?: AiMigrationHistoryEntry,
  history: AiMigrationHistoryEntry[] = [],
  records: AiMigrationVerification[] = []
) {
  if (!entry?.time || !isReportCommit(entry)) return
  const index = history.findIndex((row) => row.hash === entry.hash)
  const parent = index >= 0 && history[index + 1]?.hash
  const time = Date.parse(
    entry.time.replace(/^(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d) ([+-]\d\d)(\d\d)$/, '$1T$2$3:$4')
  )
  if (!parent || !Number.isFinite(time)) return
  const candidates = records.filter(
    (row) =>
      row.status === 'SUCCEEDED' &&
      row.summary?.verifyEndHead === parent &&
      row.summary.reportPublication &&
      row.summary.reportPublication.status !== 'SKIPPED' &&
      time >= Math.floor(Date.parse(row.startedAt ?? row.createdAt) / 1000) * 1000 &&
      row.finishedAt &&
      time <= Date.parse(row.finishedAt)
  )
  if (candidates.length === 1) return candidates[0]
}

export function reportStatus(summary?: AiMigrationVerification['summary']) {
  const publication = summary?.reportPublication
  if (publication?.status === 'PUBLISHED') return '已发布'
  if (publication?.status === 'FAILED') return '发布失败'
  if (publication?.status === 'SKIPPED')
    return publication.reason === 'SOURCE_WORKSPACE_CHANGED'
      ? '项目源码已更新，未发布'
      : '已跳过发布'
  if (summary?.reportSkipped) return '未生成'
}

export function verificationPrerequisite(
  record: AiMigrationVerification,
  latestId: string | undefined,
  version: VerificationVersion
) {
  const reasons = [
    latestId && latestId !== record.id && '最近一次验证未成功',
    record.summary?.verifyStatus === 'PARTIAL'
      ? '验证仅部分通过'
      : record.summary?.verifyStatus !== 'PASS' && '未确认验证通过',
    version === 'historical'
      ? '当前代码与验证版本不同'
      : version === 'unknown' && '无法确认验证适用版本'
  ].filter(Boolean)
  return reasons.length ? reasons.join('，') + '。建议先重新验证。' : undefined
}
