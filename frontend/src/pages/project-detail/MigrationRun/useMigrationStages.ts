import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'

import {
  createMigrationOptimization,
  createMigrationVerification,
  getMigrationOptimizations,
  getMigrationVerifications
} from '@/api/project/ai-migration'
import { cancelProjectTask } from '@/api/project/task'
import { useSessionMutation } from '@/hooks/useSessionMutation'

import { projectQueryKeys as keys } from '../queryKeys'
import { findActiveOptimization, findActiveVerification, isActiveMigration } from './runs'
import { useOptimizationResult } from './useStageResults'

function scoped<T extends { id: string; projectId: string; migrationRunId: string }>(
  items: T[],
  project: string,
  run: string
) {
  if (
    new Set(items.map((item) => item.id)).size !== items.length ||
    items.some((item) => !item.id || item.projectId !== project || item.migrationRunId !== run)
  )
    throw new Error('阶段记录与当前运行不匹配')
  return items
}

export function useMigrationStages(
  projectId: string,
  runId: string,
  ready: boolean,
  readOnly: boolean
) {
  const client = useQueryClient()
  const verification = useQuery({
    queryKey: keys.aiMigrationVerifications(projectId, runId),
    queryFn: async ({ signal }) =>
      scoped(await getMigrationVerifications(projectId, runId, signal), projectId, runId),
    enabled: ready,
    retry: false,
    refetchInterval: (q) => (findActiveVerification(q.state.data) ? 10000 : false)
  })
  const optimization = useQuery({
    queryKey: keys.aiMigrationOptimizations(projectId, runId),
    queryFn: async ({ signal }) =>
      scoped(await getMigrationOptimizations(projectId, runId, signal), projectId, runId),
    enabled: ready,
    retry: false,
    refetchInterval: (q) => (findActiveOptimization(q.state.data) ? 10000 : false)
  })
  const verifying = findActiveVerification(verification.data)
  const optimizing = findActiveOptimization(optimization.data)
  const optimizationResult = useOptimizationResult(
    ready && optimization.isSuccess ? (optimizing ?? optimization.data[0]) : undefined
  )
  const active = verifying ?? optimizing
  const pending = verification.isPending || optimization.isPending
  const known = verification.isSuccess && optimization.isSuccess
  const available = ready && !readOnly && known && !active
  // 与后端 latestSucceededVerifyRunIdByMigrationRun 一致，验证结论与任务终态分别展示。
  const prerequisite = verification.data?.find((item) => item.status === 'SUCCEEDED')
  const cancelId = ready && !readOnly && verification.isSuccess ? verifying?.taskId : undefined
  const [cancellation, setCancellation] = useState<{ id: string; error?: string }>()
  const cancel = useSessionMutation({
    sessionKey: 'verify-cancel:' + projectId + ':' + runId + ':' + cancelId,
    active: Boolean(cancelId),
    mutationFn: (id: string) => cancelProjectTask(id, { suppressErrorToast: true }),
    onMutate: () => setCancellation(undefined),
    onSuccess: (task, id) => {
      if (task.id === id && task.projectId === projectId && !isActiveMigration(task.status))
        setCancellation({ id })
      else setCancellation({ id, error: '暂时无法确认中断结果，请刷新验证记录。' })
    },
    onError: (_, id) => setCancellation({ id, error: '中断验证失败，请刷新后重试。' }),
    onSettled: () => {
      void verification.refetch()
    }
  })
  const cancelling = cancellation?.id === cancelId ? cancellation : undefined
  const lastActive = useRef<string | undefined>(undefined)
  useEffect(() => {
    if (!known) return
    if (lastActive.current && active?.id !== lastActive.current) {
      void client.invalidateQueries({ queryKey: keys.aiMigrationHistory(projectId, runId) })
      void client.invalidateQueries({ queryKey: keys.overview(projectId) })
      void client.invalidateQueries({
        queryKey: keys.aiMigrationRun(projectId, runId),
        exact: true
      })
    }
    lastActive.current = active?.id
  }, [active?.id, client, known, projectId, runId])
  const [problem, setProblem] = useState<{ stage: 'verify' | 'optimize'; error: unknown }>()
  const launchVerification = useSessionMutation({
    sessionKey: 'migration-verify:' + projectId + ':' + runId,
    active: available,
    mutationFn: () => createMigrationVerification(projectId, runId),
    onSuccess: async () => {
      await verification.refetch()
    },
    onMutate: () => setProblem(undefined),
    onError: (error) => {
      setProblem({ stage: 'verify', error })
      void verification.refetch()
    }
  })
  const launchOptimization = useSessionMutation({
    sessionKey: 'migration-optimize:' + projectId + ':' + runId,
    active: available && Boolean(prerequisite),
    mutationFn: () => createMigrationOptimization(projectId, runId),
    onSuccess: async () => {
      await optimization.refetch()
    },
    onMutate: () => setProblem(undefined),
    onError: (error) => {
      setProblem({ stage: 'optimize', error })
      void optimization.refetch()
    }
  })
  const busy = Boolean(active || launchVerification.isPending || launchOptimization.isPending)
  return {
    failure: problem?.stage,
    launchError: problem?.error,
    verification,
    optimization,
    verifying,
    cancelVerification: cancelId
      ? {
          submit: () => cancel.mutate(cancelId),
          pending: cancel.isPending || Boolean(cancelling && !cancelling.error),
          error: cancelling?.error
        }
      : undefined,
    optimizing,
    optimizationResult,
    prerequisite,
    pending,
    known,
    busy,
    canLaunch: available && !busy,
    launchVerification,
    launchOptimization
  }
}

export type MigrationStages = ReturnType<typeof useMigrationStages>
