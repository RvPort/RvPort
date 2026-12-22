import type {
  AiMigrationHistoryEntry,
  AiMigrationRun,
  AiMigrationSavedCommit,
  AiMigrationSourcePublication
} from '@/types/project/ai-migration'

import { publicationState } from '../utils/migrationPublication'

export function migrationCounts(run: AiMigrationRun) {
  return run.falsePositiveCount > 0 && run.doneCount === 0 && run.pendingCount === 0
    ? `${run.falsePositiveCount} 条均无需迁移`
    : [
        `${run.doneCount} 条已迁移`,
        run.falsePositiveCount > 0 ? `${run.falsePositiveCount} 条无需迁移` : null,
        run.pendingCount > 0 ? `${run.pendingCount} 条待处理` : null
      ]
        .filter(Boolean)
        .join('，')
}

export function runPublication(run: AiMigrationRun) {
  const publication = run.summary?.sourcePublication
  switch (publication?.status) {
    case 'PUBLISHED':
      return { label: '已发布', commit: publication.commit }
    case 'NO_CHANGES':
      return { label: '无变更', commit: publication.commit }
    default:
      return { label: '发布状态未知' }
  }
}

export function versionPublication(
  run: AiMigrationRun,
  current?: AiMigrationHistoryEntry,
  saved?: AiMigrationSavedCommit,
  stage?: AiMigrationSourcePublication
) {
  if (!current) return '发布状态未知'
  if (stage?.status === 'PUBLISHED') return '已发布'
  if (stage?.status === 'FAST_FORWARD_BLOCKED') return '项目源码已前进，未自动发布'
  if (stage?.status === 'PUBLISH_FAILED' || stage?.status === 'WORKSPACE_UNAVAILABLE')
    return '发布失败'
  if (current.reason === 'stage-end-success') return runPublication(run).label
  if (current.reason !== 'editor-save') return '发布状态未知'
  switch (publicationState(saved?.published)) {
    case 'published':
      return '已发布'
    case 'unpublished':
      return '仅保存到迁移工作区'
    default:
      return '已保存，发布状态未知'
  }
}
