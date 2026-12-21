import type { ProjectSourceArtifact } from '@/types/project'

export function getSourceDisplayName(source: ProjectSourceArtifact | null | undefined) {
  if (!source) return null
  if (source.type === 'ARCHIVE') return source.fileName ?? null

  const repositoryUrl = source.repositoryUrl?.replace(/[\\/]+$/, '')
  const repositoryName = repositoryUrl?.split(/[/:]/).filter(Boolean).at(-1)
  return repositoryName?.replace(/\.git$/i, '') || null
}
