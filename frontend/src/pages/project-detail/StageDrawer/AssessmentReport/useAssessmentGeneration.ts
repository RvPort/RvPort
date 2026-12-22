import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { isAxiosError } from 'axios'

import { getModelStageAssignments } from '@/api/admin/models'
import { getProjectEvaluationReport } from '@/api/project/assessment-report'
import {
  generateAssessment,
  getAssessmentInputPreview,
  getAssessmentLatest,
  getAssessmentReadiness
} from '@/api/project/assessment-review'
import { getProjectTask } from '@/api/project/build-validation'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import { modelQueryKeys } from '@/pages/admin/models/queryKeys'
import { getAuthGeneration } from '@/store/authSession'
import type { AssessmentGenerateRequest, AssessmentMode } from '@/types/project/assessment-review'
import { feedback } from '@/utils/feedback'
import { generateUuid } from '@/utils/uuid'

import { assessmentReviewQueryKeys as keys } from '../../assessmentReviewQueryKeys'
import { useProjectTaskEventsConnected } from '../../projectTaskEventConnection'
import { projectQueryKeys } from '../../queryKeys'

const running = (status?: string | null) => ['PENDING', 'QUEUED', 'RUNNING'].includes(status ?? '')
const terminal = (status?: string | null) =>
  ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMEOUT'].includes(status ?? '')

export function useAssessmentGeneration(projectId: string, active: boolean) {
  const client = useQueryClient()
  const enabled = active && Boolean(projectId)
  const eventsConnected = useProjectTaskEventsConnected(projectId)
  const modelAssignments = useQuery({
    queryKey: modelQueryKeys.assignments(),
    queryFn: getModelStageAssignments,
    enabled
  })
  const readiness = useQuery({
    queryKey: keys.readiness(projectId),
    queryFn: () => getAssessmentReadiness(projectId),
    staleTime: 0,
    enabled
  })
  const latest = useQuery({
    queryKey: keys.latest(projectId),
    queryFn: () => getAssessmentLatest(projectId),
    staleTime: 0,
    enabled,
    refetchInterval: (query) =>
      enabled && !eventsConnected && running(query.state.data?.latestGeneration?.status)
        ? 15000
        : false
  })
  const ready = readiness.data
  const baselinePending =
    ready?.sourceBaseline?.reasonCode === 'SOURCE_BASELINE_PENDING' ||
    ready?.sourceWorkspace?.state === 'BASELINE_PENDING'
  const baselineUnavailable =
    baselinePending ||
    ready?.sourceWorkspace?.state === 'EDITING' ||
    ready?.sourceWorkspace?.state === 'RECOVERY_REQUIRED' ||
    Boolean(ready?.sourceBaseline && ready.sourceBaseline.status !== 'SATISFIED')
  const validReadiness = Boolean(
    ready &&
    Array.isArray(ready.sources) &&
    Array.isArray(ready.aiBlockers) &&
    typeof ready.selectionToken === 'string' &&
    typeof ready.canGenerateStandard === 'boolean' &&
    typeof ready.canGenerateAi === 'boolean'
  )
  const scope = `${projectId}:${ready?.sourceRevisionId}:${getAuthGeneration()}`
  const [accepted, setAccepted] = useState<{
    scope: string
    taskId: string
    previousTaskId?: string
    mode: AssessmentMode
    sourceRevisionId?: string | null
  }>()
  const latestGeneration = latest.data?.latestGeneration
  const latestTaskId = latestGeneration?.taskId
  const acceptedTask =
    accepted?.scope === scope && (!latestTaskId || latestTaskId === accepted.previousTaskId)
      ? accepted
      : undefined
  const currentTaskId = acceptedTask?.taskId ?? latestTaskId
  const task = useQuery({
    queryKey: keys.task(currentTaskId ?? ''),
    queryFn: () => getProjectTask(currentTaskId ?? ''),
    meta: { projectId },
    enabled: enabled && Boolean(currentTaskId),
    refetchInterval: (query) =>
      enabled && !eventsConnected && (!query.state.data || running(query.state.data.status))
        ? 15000
        : false
  })
  const preview = useQuery({
    queryKey: keys.preview(projectId, {
      sourceRevisionId: ready?.sourceRevisionId ?? undefined,
      pageSize: 5
    }),
    queryFn: () =>
      getAssessmentInputPreview(projectId, {
        sourceRevisionId: ready?.sourceRevisionId ?? undefined,
        pageSize: 5
      }),
    enabled:
      enabled && validReadiness && !baselineUnavailable && Boolean(ready?.canGenerateStandard)
  })
  const reportId = latest.data?.currentReport?.reportId
  const report = useQuery({
    queryKey: projectQueryKeys.evaluationReport(reportId),
    queryFn: () => getProjectEvaluationReport(reportId ?? ''),
    enabled: enabled && Boolean(reportId) && !baselineUnavailable
  })
  useEffect(() => {
    if (!enabled || !terminal(task.data?.status)) return
    void client.invalidateQueries({ queryKey: keys.project(projectId) })
    void client.invalidateQueries({ queryKey: projectQueryKeys.evaluationReports(projectId) })
    if (reportId)
      void client.invalidateQueries({ queryKey: projectQueryKeys.evaluationReport(reportId) })
  }, [client, enabled, projectId, reportId, task.data?.id, task.data?.status])

  const intent = useRef<{ scope: string; body: string; key: string } | undefined>(undefined)
  const mutation = useSessionMutation({
    sessionKey: `assessment-generation:${scope}:${ready?.selectionToken}`,
    active: enabled,
    mutationFn: ({ body, key }: { body: AssessmentGenerateRequest; key: string }) =>
      generateAssessment(projectId, body, key),
    onSuccess: async (created, { body }) => {
      intent.current = undefined
      setAccepted({
        scope,
        taskId: created.id,
        previousTaskId: latestTaskId,
        mode: body.mode,
        sourceRevisionId: body.sourceRevisionId
      })
      feedback.success('评估报告生成任务已创建')
      await client.invalidateQueries({ queryKey: keys.project(projectId) })
      void client.invalidateQueries({ queryKey: projectQueryKeys.evaluationReports(projectId) })
    },
    onError: (error) => {
      if (isAxiosError(error) && error.response?.status === 409) {
        intent.current = undefined
        void client.invalidateQueries({ queryKey: keys.project(projectId) })
      }
    }
  })
  const latestStatus = acceptedTask ? undefined : latestGeneration?.status
  const status = terminal(latestStatus) ? latestStatus : (task.data?.status ?? latestStatus)
  const busy =
    mutation.isPending ||
    running(status) ||
    (!terminal(status) && Boolean(acceptedTask || ready?.generationInProgress))
  const publishing = status === 'SUCCEEDED' && latestStatus !== 'SUCCEEDED'
  const available =
    enabled &&
    validReadiness &&
    !readiness.isError &&
    !latest.isError &&
    !readiness.isPending &&
    !latest.isPending &&
    !baselineUnavailable &&
    !busy &&
    !publishing
  const canGenerate = (mode: AssessmentMode) =>
    Boolean(
      available && (mode === 'AI_ENHANCED' ? ready?.canGenerateAi : ready?.canGenerateStandard)
    )
  const generate = async (mode: AssessmentMode) => {
    if (!ready || !canGenerate(mode)) return
    const body: AssessmentGenerateRequest = {
      sourceRevisionId: ready.sourceRevisionId,
      mode,
      selectionToken: ready.selectionToken,
      baseReportId: ready.regenerationBaseReportId,
      expectedDraftVersion: ready.regenerationBaseDraftVersion
    }
    const serialized = JSON.stringify(body)
    if (intent.current?.scope !== scope || intent.current.body !== serialized) {
      intent.current = { scope, body: serialized, key: generateUuid() }
    }
    return mutation.mutateAsync({ body, key: intent.current.key })
  }
  const submittedRun =
    (mutation.isPending ? mutation.variables?.body : undefined) ?? acceptedTask ?? latestGeneration
  return {
    modelAssignments,
    readiness,
    latest,
    preview,
    report,
    task,
    submittedRun,
    baselinePending,
    baselineUnavailable,
    status,
    busy,
    publishing,
    canGenerate,
    generate,
    invalidReadiness: Boolean(ready) && !validReadiness,
    loading: enabled && (readiness.isPending || latest.isPending),
    refresh: () =>
      Promise.all([
        readiness.refetch(),
        latest.refetch(),
        ...(currentTaskId ? [task.refetch()] : []),
        ...(reportId && !baselineUnavailable ? [report.refetch()] : [])
      ])
  }
}
