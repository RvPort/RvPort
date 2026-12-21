import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { isAxiosError } from 'axios'

import {
  getAiMigrationHistory,
  getAiMigrationRepoFile,
  rollbackAiMigration
} from '@/api/project/ai-migration'
import { listSourceCommits } from '@/api/project/source-workspace'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { AiMigrationRollbackRequest, AiMigrationRun } from '@/types/project/ai-migration'

import { assessmentReviewQueryKeys } from '../assessmentReviewQueryKeys'
import { projectQueryKeys as keys } from '../queryKeys'
import { sourceWorkspaceQueryKeys } from '../sourceWorkspaceQueryKeys'
import { isActiveMigration } from './runs'
import { sourcePath } from './sourcePath'

type RollbackAttempt = { key: string; body: AiMigrationRollbackRequest }

export function useMigrationVersion(projectId: string, run?: AiMigrationRun) {
  const [selected, select] = useState<string>()
  const history = useQuery({
    queryKey: [...keys.aiMigrationHistory(projectId, run?.id ?? ''), run?.status],
    queryFn: ({ signal }) => getAiMigrationHistory(run!.id, signal),
    enabled: Boolean(run),
    retry: false
  })
  // 选择历史提交只改变预览，不能将列表首项或手动选择的提交当成当前版本。
  const heads = history.data?.filter((item) => item.current && item.hash)
  const current = history.isSuccess && heads?.length === 1 ? heads[0] : undefined
  const entry = history.data?.find((item) => item.hash === selected) ?? current ?? history.data?.[0]
  return { entry, current, history, select }
}

export function useMigrationHistory(
  projectId: string,
  run: AiMigrationRun,
  path: string,
  version: ReturnType<typeof useMigrationVersion>
) {
  const client = useQueryClient()
  const [error, setError] = useState<string>()
  const [rolledBack, setRolledBack] = useState(false)
  const { entry, history, select } = version
  const normalizedPath = sourcePath(path)
  const safePath = Boolean(normalizedPath)
  const file = useQuery({
    queryKey: keys.aiMigrationRepoFile(projectId, run.id, path, entry?.hash),
    queryFn: ({ signal }) => getAiMigrationRepoFile(run.id, normalizedPath!, entry!.hash, signal),
    enabled: safePath && Boolean(entry),
    retry: false
  })
  const [attempt, setAttempt] = useState<RollbackAttempt>()
  const workspace = useQuery({
    queryKey: [...sourceWorkspaceQueryKeys.history(projectId), 'rollback-confirmation', run.id],
    queryFn: ({ signal }) => listSourceCommits(projectId, null, signal),
    enabled: false,
    retry: false
  })
  const prepareRollback = () => {
    if (attempt) return
    setError(undefined)
    setRolledBack(false)
    void workspace.refetch()
  }
  const rollback = useSessionMutation({
    sessionKey: `migration-rollback:${projectId}:${run.id}`,
    active: !isActiveMigration(run.status),
    mutationFn: async ({ key, body, resume }: RollbackAttempt & { resume: boolean }, isCurrent) => {
      // 服务端校验项目版本。首次提交前另行复核运行 HEAD，恢复同一操作时沿用原请求。
      if (!resume) {
        const rows = await getAiMigrationHistory(run.id).catch(() => undefined)
        const heads = rows?.filter((row) => row.current)
        if (
          !isCurrent() ||
          heads?.length !== 1 ||
          heads[0].hash !== version.current?.hash ||
          (body.commitHash && !rows?.some((row) => row.hash === body.commitHash))
        ) {
          throw new Error('ROLLBACK_SCOPE_UNCONFIRMED')
        }
      }
      return rollbackAiMigration(run.id, body, key)
    },
    onMutate: (submission) => {
      setAttempt(submission)
      setError(undefined)
      setRolledBack(false)
    },
    onSuccess: async (response) => {
      if (response.state !== 'COMPLETED') {
        if (response.state === 'FAILED') {
          setAttempt(undefined)
          void workspace.refetch()
          setError('回滚失败' + (response.reasonCode ? '：' + response.reasonCode : '。'))
        } else {
          setError('回滚尚未完成，可重试同一请求以恢复操作。')
        }
        return
      }
      setAttempt(undefined)
      select(response.head ?? undefined)
      setRolledBack(true)
      await Promise.all([
        client.invalidateQueries({ queryKey: keys.aiMigrations(projectId) }),
        client.invalidateQueries({ queryKey: keys.aiMigrationArtifacts(projectId, run.id) }),
        client.invalidateQueries({ queryKey: sourceWorkspaceQueryKeys.history(projectId) }),
        client.invalidateQueries({ queryKey: keys.overview(projectId) }),
        client.invalidateQueries({ queryKey: assessmentReviewQueryKeys.project(projectId) }),
        client.invalidateQueries({ queryKey: assessmentReviewQueryKeys.reports() })
      ])
    },
    onError: (failure) => {
      if (failure instanceof Error && failure.message === 'ROLLBACK_SCOPE_UNCONFIRMED') {
        setAttempt(undefined)
        void history.refetch()
        void workspace.refetch()
        setError('无法确认迁移版本仍与所选范围一致，未提交回滚。请核对后重新确认。')
        return
      }
      const status = isAxiosError(failure) ? failure.response?.status : undefined
      if (status && status >= 400 && status < 500 && status !== 408 && status !== 429) {
        setAttempt(undefined)
        void workspace.refetch()
        void history.refetch()
        const message = isAxiosError(failure) ? failure.response?.data?.error?.message : undefined
        setError(
          status === 403
            ? '没有权限回滚此运行。'
            : message || '回滚请求被拒绝，请核对最新版本后重新确认。'
        )
      } else {
        setError('未收到回滚结果，可重试同一请求。')
      }
    }
  })
  return {
    history,
    entry,
    select,
    file,
    safePath,
    rollback,
    error,
    rolledBack,
    workspace,
    attempt,
    prepareRollback
  }
}
