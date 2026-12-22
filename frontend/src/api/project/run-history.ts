import type { PageResponse } from '@/types'
import type { ProjectTestComparison } from '@/types/project'
import type {
  CompareInput,
  Comparison,
  Deployment,
  Difference,
  Finding,
  FixRun,
  PackageResult,
  Recheck,
  Revision,
  Snapshot
} from '@/types/project/run-history'
import type { ProjectTask } from '@/types/project/task'

import request from '../request'

const project = (id: string) => '/projects/' + encodeURIComponent(id)
export const historySize = 10
function pageOf<T>(
  url: string,
  filters?: Record<string, string | undefined>,
  pageSize = historySize
) {
  return {
    url,
    filters,
    pageSize,
    read: (page: number, signal: AbortSignal) =>
      request.get<PageResponse<T>>(url, {
        params: { ...filters, page, pageSize },
        signal
      })
  }
}
export const histories = {
  tasks: (id: string, status?: string, type?: string, pageSize = historySize) =>
    pageOf<ProjectTask>(project(id) + '/tasks', { status, type }, pageSize),
  deployments: (id: string) => pageOf<Deployment>(project(id) + '/source-deployments'),
  revisions: (id: string) => pageOf<Revision>(project(id) + '/sources'),
  snapshots: (id: string) =>
    pageOf<Snapshot>('/environments/' + encodeURIComponent(id) + '/snapshots'),
  fixes: (id: string) => pageOf<FixRun>(project(id) + '/dependency-auto-fixes'),
  packages: (id: string) =>
    pageOf<PackageResult>('/dependency-auto-fixes/' + encodeURIComponent(id) + '/items'),
  findings: (id: string) =>
    pageOf<Finding>('/test-comparisons/' + encodeURIComponent(id) + '/findings'),
  differences: (kind: 'rechecks' | 'report-comparisons', id: string) =>
    pageOf<Difference>('/' + kind + '/' + encodeURIComponent(id) + '/diff-items')
}
export const getRecheck = (id: string, signal: AbortSignal) =>
  request.get<Recheck>(project(id) + '/source/compare/latest', { signal })
export const recheck = (id: string) => request.post<ProjectTask>(project(id) + '/rechecks/latest')
export const compareReports = (id: string, body: CompareInput) =>
  request.post<ProjectTask>('/reports/' + encodeURIComponent(id) + '/comparisons', body)
export const getComparison = (id: string, signal: AbortSignal) =>
  request.get<Comparison>('/report-comparisons/' + encodeURIComponent(id), { signal })
export const getTestComparison = (id: string, signal: AbortSignal) =>
  request.get<ProjectTestComparison & { agentOutputArtifactId?: string; inputTruncated: boolean }>(
    '/test-comparisons/' + encodeURIComponent(id),
    { signal }
  )
export const cancelRun = (kind: 'source-deployments' | 'test-comparisons', id: string) =>
  request.post<ProjectTask>('/' + kind + '/' + encodeURIComponent(id) + '/cancel')
