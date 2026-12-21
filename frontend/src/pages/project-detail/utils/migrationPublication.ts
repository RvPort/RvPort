import type { QueryClient } from '@tanstack/react-query'

import type { AiMigrationSavedCommit } from '@/types/project/ai-migration'

import { projectQueryKeys as keys } from '../queryKeys'
import { sourceWorkspaceQueryKeys } from '../sourceWorkspaceQueryKeys'

export function publicationState(value: unknown): 'published' | 'unpublished' | 'unknown' {
  if (value === true || value === 'true') return 'published'
  if (value === false || value === 'false') return 'unpublished'
  return 'unknown'
}

export function savedRunHead(result: AiMigrationSavedCommit) {
  return result.runHead?.trim() || result.commit
}

export function savedPublicationMessage(result: AiMigrationSavedCommit) {
  switch (publicationState(result.published)) {
    case 'published':
      return `已保存并发布到项目源码${result.projectCommit ? `（${result.projectCommit.slice(0, 8)}）` : ''}`
    case 'unpublished':
      return '已保存到运行仓库，尚未发布到项目源码。请前往源码管理核对当前版本。'
    default:
      return '已保存，发布状态未知。请前往源码管理回查。'
  }
}

// 源码事件连接可用时由共享 SSE 刷新；否则 mutation 补刷新。
export function refreshPublishedSource(
  client: QueryClient,
  projectId: string,
  eventsConnected: boolean
) {
  if (eventsConnected) return
  for (const queryKey of [
    keys.overview(projectId),
    keys.readinessPrefix(projectId),
    keys.workflow(projectId),
    sourceWorkspaceQueryKeys.history(projectId)
  ]) {
    void client.invalidateQueries({ queryKey })
  }
}
