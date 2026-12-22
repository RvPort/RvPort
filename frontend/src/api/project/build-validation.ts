import type { PageResponse } from '@/types'
import type {
  CreateProjectBuildValidationRequest,
  ProjectBuildValidation,
  ProjectDomainLatest
} from '@/types/project'
import type { ProjectTaskStatus } from '@/types/project/task'
import type {
  ProjectTaskLogContentResponse,
  ProjectTaskLogContentType,
  ProjectTaskLogIncrementResponse
} from '@/types/project/task-log'

import request from '../request'
import { getKbPreviewBuildLatest, isKbPreviewProject } from './kbPreview'
import type { BackendTask } from './shared'

export function getProjectBuildValidations(
  projectId: string,
  params: {
    includeStale?: boolean
    currentOnly?: boolean
    page: number
    pageSize: number
    sourceRevisionId?: string
    environmentId?: string
    buildScope?: 'BOTH' | 'SOURCE_ONLY'
    status?: ProjectTaskStatus
    createdFrom?: string
    createdTo?: string
    sortBy?: string
    sortDirection?: 'asc' | 'desc'
  }
) {
  return request.get<PageResponse<ProjectBuildValidation>>(`/projects/${projectId}/builds`, {
    params
  })
}

export function getProjectBuildValidation(buildId: string) {
  return request.get<ProjectBuildValidation>(`/builds/${buildId}`)
}

export function getProjectBuildValidationLatest(
  projectId: string,
  mode: 'SOURCE_ONLY' | 'VALIDATION'
) {
  if (mode === 'SOURCE_ONLY' && isKbPreviewProject(projectId)) {
    return Promise.resolve(getKbPreviewBuildLatest(projectId))
  }
  return request.get<ProjectDomainLatest<ProjectBuildValidation>>(
    `/projects/${projectId}/builds/latest`,
    { params: { mode } }
  )
}

export function createProjectBuildValidations(
  projectId: string,
  data: CreateProjectBuildValidationRequest
) {
  return request
    .post<{ builds: ProjectBuildValidation[] }>(`/projects/${projectId}/builds`, data)
    .then((response) => response.builds)
}

export function cancelProjectBuildValidation(buildId: string) {
  return request.post<BackendTask>(`/builds/${buildId}/cancel`)
}

export function getProjectTask(taskId: string, config?: { suppressErrorToast?: boolean }) {
  return request.get<BackendTask>(`/tasks/${taskId}`, config)
}

// 合并预览可能借用 stdout 或 stderr 的编号，下载前须核对实际日志类型。
export function getCombinedTaskLog(taskId: string, signal: AbortSignal) {
  return request.get<
    PageResponse<{ id: string; projectId: string; taskId: string; logType: string }>
  >(`/tasks/${taskId}/logs`, {
    params: { logType: 'COMBINED', page: 1, pageSize: 1 },
    signal,
    suppressErrorToast: true
  })
}

export function getProjectTaskLogContent(
  taskId: string,
  params: { lines?: number; offset?: number; type: ProjectTaskLogContentType },
  config?: { signal?: AbortSignal; suppressErrorToast?: boolean }
) {
  const offsetKey = `${params.type}Offset`

  return request.get<ProjectTaskLogContentResponse>(`/tasks/${taskId}/log-content`, {
    ...config,
    params: {
      types: params.type,
      lines: params.lines,
      [offsetKey]: params.offset
    }
  })
}

export function getProjectTaskLogIncrements(
  taskId: string,
  params: { afterEventId: number; limit?: number }
) {
  return request.get<ProjectTaskLogIncrementResponse>(`/tasks/${taskId}/log-increments`, {
    params,
    suppressErrorToast: true
  })
}

export function getProjectTaskLogDownloadUrl(taskId: string, logId: string) {
  return `/api/tasks/${encodeURIComponent(taskId)}/logs/${encodeURIComponent(logId)}/download`
}
