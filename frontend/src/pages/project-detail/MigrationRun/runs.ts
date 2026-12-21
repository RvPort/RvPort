import { useQuery } from '@tanstack/react-query'

import { getProjectAiMigrations } from '@/api/project/ai-migration'
import type { PageResponse } from '@/types'
import type {
  AiMigrationDownloadKind,
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationVerification
} from '@/types/project/ai-migration'
import type { SourceWorkspaceState } from '@/types/project/source-workspace'
import type { ProjectTask } from '@/types/project/task'

import { projectQueryKeys as keys } from '../queryKeys'

export function isMigrationWorkspaceLocked(state?: SourceWorkspaceState) {
  return state === 'EDITING' || state === 'RECOVERY_REQUIRED'
}

export function isActiveMigration(status?: string) {
  return status === 'PENDING' || status === 'QUEUED' || status === 'RUNNING'
}

const ACTIVE_VERIFY_STATUSES = new Set(['PENDING', 'RUNNING'])

/** 最新一条进行中的构建验证；列表按 createdAt 倒序返回，首个命中即为 active。 */
export function findActiveOptimization(
  optimizations: AiMigrationOptimization[] | undefined
): AiMigrationOptimization | undefined {
  return optimizations?.find(({ status }) => status === 'PENDING' || status === 'RUNNING')
}

export function findActiveVerification(
  verifications: AiMigrationVerification[] | undefined
): AiMigrationVerification | undefined {
  return verifications?.find(({ status }) => ACTIVE_VERIFY_STATUSES.has(status))
}

const migrationArtifactTypes = {
  diff: 'MIGRATION_DIFF',
  result: 'MIGRATION_RESULT',
  source: 'MIGRATION_SOURCE',
  'patch-series': 'MIGRATION_PATCH_SERIES'
} satisfies Record<AiMigrationDownloadKind, string>

export function findMigrationArtifact(
  run: AiMigrationRun | undefined,
  kind: AiMigrationDownloadKind
) {
  const version = run?.summary?.artifactVersion
  if (!run || !version || version < 1 || !Number.isSafeInteger(version)) return undefined

  // The original agent conclusions stay at V1 across rollbacks.
  const type = `${migrationArtifactTypes[kind]}_V${kind === 'result' ? 1 : version}`
  const artifact = run.artifacts.find((entry) => entry.artifactType === type)
  return artifact && { id: artifact.id, version, runCommit: artifact.summary?.runCommit }
}

export function migrationEntry(run: AiMigrationRun) {
  if (isActiveMigration(run.status)) {
    return { hint: 'AI 迁移中', actionLabel: '查看进度' }
  }
  if (run.status === 'SUCCEEDED') {
    const hint = findMigrationArtifact(run, 'diff') ? '补丁已生成' : '迁移任务已完成'
    return { hint, actionLabel: '查看结果' }
  }
  const hint =
    run.status === 'TIMEOUT' ? '迁移超时' : run.status === 'CANCELLED' ? '迁移已取消' : '迁移失败'
  return { hint, actionLabel: '查看运行' }
}

async function findRun(
  projectId: string,
  signal: AbortSignal | undefined,
  match: (run: AiMigrationRun) => boolean,
  prefer: (run: AiMigrationRun) => boolean,
  firstPage = 0
) {
  let latest: AiMigrationRun | undefined
  for (let page = firstPage; ; page++) {
    const response = await getProjectAiMigrations(projectId, page, signal)
    const matches = response.items.filter((run) => run.projectId === projectId && match(run))
    latest ??= matches[0]
    const preferred = matches.find(prefer)
    if (preferred) return preferred
    if (response.items.length === 0 || (page + 1) * response.pageSize >= response.total)
      return latest
  }
}

export function useLatestSuccessfulMigration(
  projectId: string,
  firstPage: PageResponse<AiMigrationRun> | undefined,
  enabled: boolean
) {
  const succeeded = (run: AiMigrationRun) =>
    run.projectId === projectId && run.status === 'SUCCEEDED'
  const latest = firstPage?.items.find(succeeded)
  const searchOlderPages = Boolean(
    enabled && !latest && firstPage?.items.length && firstPage.total > firstPage.pageSize
  )
  const older = useQuery({
    queryKey: keys.recentSuccessfulMigration(projectId),
    queryFn: async ({ signal }) =>
      (await findRun(projectId, signal, succeeded, () => true, 1)) ?? null,
    enabled: searchOlderPages
  })
  return latest ?? (searchOlderPages ? older.data : undefined)
}

export function useCurrentMigration(
  projectId: string,
  sourceId: string | undefined,
  firstPage: PageResponse<AiMigrationRun> | undefined,
  enabled: boolean
) {
  const matches = firstPage?.items.filter(
    (run) => run.projectId === projectId && run.sourceRevisionId === sourceId
  )
  const active = matches?.find((run) => isActiveMigration(run.status))
  const searchOlderPages = Boolean(
    enabled &&
    sourceId &&
    !active &&
    firstPage?.items.length &&
    firstPage.total > firstPage.pageSize
  )
  const older = useQuery({
    queryKey: keys.aiMigrationCurrent(projectId, sourceId),
    queryFn: async ({ signal }) =>
      (await findRun(
        projectId,
        signal,
        (run) => run.sourceRevisionId === sourceId,
        (run) => isActiveMigration(run.status),
        1
      )) ?? null,
    enabled: searchOlderPages
  })
  const olderRun = searchOlderPages ? older.data : undefined
  return {
    run: active ?? (isActiveMigration(olderRun?.status) ? olderRun : (matches?.[0] ?? olderRun)),
    isLoading: searchOlderPages && older.isLoading,
    isFetching: searchOlderPages && older.isFetching,
    isError: searchOlderPages && older.isError
  }
}

export async function createdMigrationId(task: ProjectTask, projectId: string) {
  if (task.projectId !== projectId) return undefined
  if (task.resource?.type === 'ai_migration_run' && typeof task.resource.id === 'string') {
    return task.resource.id || undefined
  }
  return (
    await findRun(
      projectId,
      undefined,
      (run) => run.taskId === task.id,
      () => true
    )
  )?.id
}
