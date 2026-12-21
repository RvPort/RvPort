import { useQuery } from '@tanstack/react-query'

import { getModelStageAssignments } from '@/api/admin/models'
import { modelQueryKeys } from '@/pages/admin/models/queryKeys'

export function useMigrationBindings(enabled: boolean) {
  const models = useQuery({
    queryKey: modelQueryKeys.assignments(),
    queryFn: ({ signal }) => getModelStageAssignments({ signal, suppressErrorToast: true }),
    enabled
  })
  const assignment = models.data?.find((model) => model.stage === 'AI_MIGRATION')
  const profile = assignment?.modelProfile
  const runtime = assignment?.agentRuntime
  const unavailable = models.isError ? '读取失败' : models.isPending ? '读取中' : undefined
  const bindings = {
    model: unavailable ?? profile?.name ?? '未绑定',
    agent: unavailable ?? runtime?.name ?? '未绑定'
  }
  return { models, profile, runtime, bindings }
}
