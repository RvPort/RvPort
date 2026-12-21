import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { isAxiosError } from 'axios'

import { createProjectAiMigration, getProjectAiMigrations } from '@/api/project/ai-migration'
import { getAssessmentLatest } from '@/api/project/assessment-review'
import { isKbPreviewProject } from '@/api/project/kbPreview'
import { getProjectStageReadiness } from '@/api/project/workflow'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { ApiErrorResponse } from '@/types'

import { assessmentReviewQueryKeys } from '../../assessmentReviewQueryKeys'
import {
  migrationIssue,
  migrationIssueByCode as preflightMessages
} from '../../MigrationRun/issues'
import {
  createdMigrationId,
  isActiveMigration,
  isMigrationWorkspaceLocked,
  useCurrentMigration,
  useLatestSuccessfulMigration
} from '../../MigrationRun/runs'
import { useProjectOverviewData } from '../../ProjectOverviewContext'
import { projectQueryKeys as keys } from '../../queryKeys'
import { useMigrationBindings } from '../../useMigrationBindings'

interface MigrationIssue {
  text: string
  target?: string
  requestError?: boolean
}

export function useAiMigration(
  projectId: string,
  visible: boolean,
  onOpenRun: (id: string) => void,
  showHistory: boolean
) {
  const [page, setPage] = useState(0)
  const [submissionError, setSubmissionError] = useState<MigrationIssue>()
  const [createdTaskId, setCreatedTaskId] = useState<string>()
  const overview = useProjectOverviewData(projectId)
  const source = overview.data?.currentContext.activeSourceRevision
  const sourceWorkspace = overview.data?.sourceWorkspace
  const baselinePending = sourceWorkspace?.state === 'BASELINE_PENDING'
  const migrationWorkspaceLocked = isMigrationWorkspaceLocked(sourceWorkspace?.state)
  const baselineUnavailable = baselinePending || migrationWorkspaceLocked
  const newBaselineConfirmed =
    sourceWorkspace?.state === 'READY' &&
    Boolean(
      sourceWorkspace.initialCommit &&
      sourceWorkspace.baselineCommit &&
      sourceWorkspace.baselineCommit !== sourceWorkspace.initialCommit
    )
  const sourceId = source?.id
  const client = useQueryClient()
  const enabled = visible && Boolean(projectId) && !isKbPreviewProject(projectId)
  const report = useQuery({
    queryKey: assessmentReviewQueryKeys.latest(projectId, sourceId),
    queryFn: () => getAssessmentLatest(projectId, sourceId),
    enabled: enabled && Boolean(sourceId)
  })
  const reportStale = report.data?.freshness === 'STALE'
  const currentReport = baselineUnavailable ? undefined : report.data?.currentReport
  const readiness = useQuery({
    queryKey: keys.aiMigrationReadiness(
      projectId,
      currentReport?.reportId,
      currentReport?.draftVersion
    ),
    queryFn: () => getProjectStageReadiness(projectId, 'ai-migration'),
    enabled: enabled && Boolean(currentReport),
    staleTime: 0
  })
  const reportGate = readiness.data?.prerequisites.find((item) => item.key === 'REPORT')
  const { selectedCount, projectableCount, blockedCount } = reportGate?.details ?? {}
  const counts =
    reportGate?.referenceId === currentReport?.reportId &&
    typeof selectedCount === 'number' &&
    typeof projectableCount === 'number' &&
    typeof blockedCount === 'number'
      ? { selectedCount, projectableCount, blockedCount }
      : undefined
  const mismatchedReport = Boolean(
    reportGate?.referenceId && reportGate.referenceId !== currentReport?.reportId
  )
  const { models, profile, runtime, bindings } = useMigrationBindings(enabled)
  const firstPage = useQuery({
    queryKey: keys.aiMigrationPage(projectId, 0),
    queryFn: ({ signal }) => getProjectAiMigrations(projectId, 0, signal),
    enabled
  })
  const historyPage = useQuery({
    queryKey: keys.aiMigrationPage(projectId, page),
    queryFn: ({ signal }) => getProjectAiMigrations(projectId, page, signal),
    enabled: enabled && page > 0,
    subscribed: page > 0
  })
  const runs = page === 0 ? firstPage : historyPage
  const current = useCurrentMigration(projectId, sourceId, firstPage.data, enabled)
  const previousRun = useLatestSuccessfulMigration(
    projectId,
    firstPage.data,
    enabled && !showHistory
  )
  const activeRun = isActiveMigration(current.run?.status) ? current.run : undefined
  const isChecking =
    overview.isLoading ||
    firstPage.isLoading ||
    (Boolean(sourceId) && (current.isLoading || report.isLoading)) ||
    (Boolean(currentReport) && readiness.isFetching) ||
    models.isLoading
  const baselineIssue = baselineUnavailable
    ? {
        text: baselinePending
          ? '请在源码管理中将最新提交确认为分析基线，再生成该基线的评估报告。'
          : sourceWorkspace?.reason || '请在源码管理中检查当前分析基线。',
        target: 'assets'
      }
    : undefined
  const reason: MigrationIssue | undefined =
    baselineIssue ??
    (overview.isError || report.isError || readiness.isError
      ? { text: '无法读取迁移输入，请刷新后重试。', requestError: true }
      : models.isError
        ? { text: '无法读取迁移模型和 Agent 配置，请刷新后重试。', requestError: true }
        : !source
          ? preflightMessages.SOURCE_REVISION_ACTIVE_NOT_FOUND
          : !currentReport
            ? newBaselineConfirmed
              ? { text: '请完成新基线的分析并生成评估报告，再重新发起迁移。', target: 'report' }
              : reportStale
                ? preflightMessages.AI_MIGRATION_REPORT_STALE
                : preflightMessages.AI_MIGRATION_REPORT_REQUIRED
            : currentReport.sourceRevisionId !== sourceId || mismatchedReport
              ? preflightMessages.AI_MIGRATION_REPORT_STALE
              : reportGate?.status !== 'SATISFIED' || counts?.projectableCount === 0
                ? (migrationIssue(reportGate?.reasonCode) ?? {
                    text: '无法确认可迁移条目，请刷新后重试。'
                  })
                : !profile?.enabled || profile.wireApi !== 'CHAT' || !runtime?.enabled
                  ? preflightMessages.AI_MIGRATION_MODEL_NOT_CONFIGURED
                  : undefined)

  const refreshRuns = () => client.invalidateQueries({ queryKey: keys.aiMigrations(projectId) })
  const { mutate, isPending: isCreating } = useSessionMutation({
    sessionKey: `ai-migration:${projectId}:${sourceId ?? ''}`,
    active: enabled,
    mutationFn: () => createProjectAiMigration(projectId),
    onMutate: () => setSubmissionError(undefined),
    onSuccess: async (task, _, isCurrent) => {
      // 任务已提交时锁住发起入口，运行定位失败只允许重新定位。
      setCreatedTaskId(task.id)
      const runId = await createdMigrationId(task, projectId)
      if (isCurrent() && runId) {
        void refreshRuns()
        onOpenRun(runId)
      } else if (isCurrent())
        setSubmissionError({ text: '任务已创建，暂未定位到运行。请刷新运行记录。' })
    },
    onError: (error) => {
      const data = isAxiosError<ApiErrorResponse>(error) ? error.response?.data : undefined
      const code = data?.error?.code ?? data?.code
      const known = migrationIssue(code)
      setSubmissionError(
        known ?? { text: data?.error?.message ?? '提交或定位运行失败，请刷新后重试。' }
      )
    },
    onSettled: () => {
      void refreshRuns()
    }
  })
  const locatedRun = createdTaskId
    ? runs.data?.items.find((run) => run.taskId === createdTaskId)
    : undefined
  const refresh = () => {
    if (!enabled) return
    setSubmissionError(undefined)
    setPage(0)
    void Promise.all([
      overview.refetch(),
      models.refetch(),
      report.refetch(),
      currentReport && readiness.refetch(),
      refreshRuns()
    ])
  }
  const runLookupFailed = firstPage.isError || current.isError
  const progressRunId =
    enabled &&
    !showHistory &&
    !isCreating &&
    !firstPage.isFetching &&
    !current.isFetching &&
    !runLookupFailed
      ? activeRun?.id
      : undefined
  const canCreate =
    enabled &&
    !isChecking &&
    !reason &&
    !runLookupFailed &&
    !activeRun &&
    !isCreating &&
    !createdTaskId
  return {
    baselinePending,
    baselineUnavailable,
    migrationWorkspaceLocked,
    baselineSourceId: sourceWorkspace?.baselineRevisionId ?? sourceId,
    newBaselineConfirmed,
    previousRun,
    baselineCommit: sourceWorkspace?.baselineCommit,
    source,
    currentReport,
    reportStale,
    counts,
    bindings,
    reason,
    submissionError,
    activeRun,
    progressRunId,
    currentRun: current.run,
    isChecking,
    isCreating,
    createdTaskId,
    locatedRun,
    runs,
    runLookupFailed,
    historyError: runLookupFailed || runs.isError,
    refreshRuns,
    canCreate,
    page,
    setPage,
    refresh,
    create: () => {
      if (canCreate) mutate()
    }
  }
}
