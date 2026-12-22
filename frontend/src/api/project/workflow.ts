import type { ProjectStageReadiness } from '@/types/project'

import request from '../request'
import { getKbPreviewReadiness, isKbPreviewProject } from './kbPreview'

export function getProjectStageReadiness(projectId: string, stageId: string) {
  if (stageId === 'kb' && isKbPreviewProject(projectId)) {
    return Promise.resolve(getKbPreviewReadiness())
  }
  return request.get<ProjectStageReadiness>(`/projects/${projectId}/readiness`, {
    params: { stageId }
  })
}
