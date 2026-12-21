import { projectViewFeatures } from '@/config/project-views'

import { WORKFLOW_STAGE_IDS, type WorkflowStageId } from './Workflow/topology'

const workflowStageIds = new Set<string>(WORKFLOW_STAGE_IDS)

export function isProjectStageId(value: string): value is WorkflowStageId {
  return workflowStageIds.has(value)
}

export type ProjectView = 'workflow' | 'steps'

export interface ProjectViewLocation {
  view: ProjectView
  stageId?: WorkflowStageId
  migrationRunId?: string
  valid: boolean
}

export function resolveProjectView(path?: string): ProjectViewLocation {
  const segments = path?.split('/').filter(Boolean) ?? []

  if (
    segments.length === 4 &&
    segments[0] === 'workflow' &&
    segments[1] === 'manual' &&
    segments[2] === 'runs'
  ) {
    try {
      const migrationRunId = decodeURIComponent(segments[3])
      if (migrationRunId && !migrationRunId.includes('/')) {
        return { view: 'workflow', stageId: 'manual', migrationRunId, valid: true }
      }
    } catch {
      return { view: 'workflow', valid: false }
    }
  }

  if (segments.length === 1 && segments[0] === 'workflow') {
    return { view: 'workflow', valid: true }
  }
  if (segments.length === 2 && isProjectStageId(segments[1])) {
    if (segments[0] === 'workflow') {
      return { view: 'workflow', stageId: segments[1], valid: true }
    }
    if (segments[0] === 'steps') {
      return { view: 'steps', stageId: segments[1], valid: true }
    }
  }

  return { view: 'workflow', valid: false }
}

export function projectViewPath(projectId: string, view: ProjectView, stageId?: WorkflowStageId) {
  const base = `/projects/${encodeURIComponent(projectId)}`
  const route = projectViewFeatures.step ? view : 'workflow'
  return `${base}/${route}${stageId ? `/${stageId}` : ''}`
}

export function projectMigrationPath(projectId: string, runId: string, review = false) {
  const path = `/projects/${encodeURIComponent(projectId)}/workflow/manual/runs/${encodeURIComponent(runId)}`
  return review ? `${path}?view=review` : path
}

export const migrationReviewHistoryState = { fromMigrationHistory: true }

export function isAssessmentReportId(value?: string | null): value is string {
  return typeof value === 'string' && /^[a-z0-9-]+$/i.test(value)
}

export function projectAssessmentPath(
  projectId: string,
  target?: { reportId: string } | 'regenerate'
) {
  const path = projectViewPath(projectId, 'workflow', 'report')
  if (!target) return path
  const query = new URLSearchParams(
    target === 'regenerate' ? { regenerate: '1' } : { reportId: target.reportId }
  )
  return `${path}?${query}`
}
