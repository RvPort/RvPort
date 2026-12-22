import { useQuery } from '@tanstack/react-query'

import { getOptimizationResult, getVerificationResult } from '@/api/project/ai-migration'
import type { AiMigrationOptimization, AiMigrationVerification } from '@/types/project/ai-migration'

import { projectQueryKeys as keys } from '../queryKeys'
import { parseOptimization, parseVerification } from './stageArtifacts'

export function useVerificationResult(record?: AiMigrationVerification) {
  const artifact = record?.artifacts.find((item) =>
    /^VERIFY_RESULT(_V\d+)?$/.test(item.artifactType)
  )
  const available = Boolean(
    record && ['SUCCEEDED', 'FAILED', 'TIMEOUT'].includes(record.status) && artifact
  )
  const query = useQuery({
    queryKey: keys.stageResult(record?.projectId, 'verify', record?.id, artifact?.id),
    queryFn: async ({ signal }) =>
      parseVerification(await getVerificationResult(record!.id, signal)),
    enabled: available,
    retry: false,
    staleTime: Infinity
  })
  return { available, query }
}

export function useOptimizationResult(record?: AiMigrationOptimization) {
  const artifact = record?.artifacts.find((item) =>
    /^OPTIMIZE_RESULT(_V\d+)?$/.test(item.artifactType)
  )
  const available = Boolean(record && record.status === 'SUCCEEDED' && artifact)
  const query = useQuery({
    queryKey: keys.stageResult(record?.projectId, 'optimize', record?.id, artifact?.id),
    queryFn: async ({ signal }) =>
      parseOptimization(await getOptimizationResult(record!.id, signal)),
    enabled: available,
    retry: false,
    staleTime: Infinity
  })
  return { available, query }
}
