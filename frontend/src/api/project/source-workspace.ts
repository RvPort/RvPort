import type { PageResponse } from '@/types'
import type {
  CommitText,
  RepairBase,
  SourceAnalysisChain,
  SourceBaselineConfirmation,
  SourceBaselineConfirmationResult,
  SourceCommitFile,
  SourceCommitPage,
  SourceCommitPair,
  SourceDiffContent,
  SourceDiffPage,
  SourceEdit,
  SourceSession
} from '@/types/project/source-workspace'

import request from '../request'

const workspaceUrl = (projectId: string) => `/projects/${projectId}/source-workspace`
const writeConfig = (key: string) => ({ headers: { 'Idempotency-Key': key } })

export function listSourceCommits(projectId: string, cursor: string | null, signal?: AbortSignal) {
  return request.get<SourceCommitPage>(`${workspaceUrl(projectId)}/commits`, {
    params: { cursor, limit: 20 },
    signal
  })
}

export function listSourceDiffFiles(
  projectId: string,
  pair: SourceCommitPair,
  cursor: string | null,
  signal?: AbortSignal
) {
  return request.get<SourceDiffPage>(`${workspaceUrl(projectId)}/diff`, {
    params: { ...pair, cursor, limit: 100 },
    signal
  })
}

export function getSourceDiffContent(
  projectId: string,
  pair: SourceCommitPair,
  fileKey: string,
  cursor: string | null,
  signal?: AbortSignal
) {
  return request.get<SourceDiffContent>(
    `${workspaceUrl(projectId)}/diff/${encodeURIComponent(fileKey)}`,
    { params: { ...pair, cursor, limit: 200 }, signal }
  )
}

export function initializeSourceWorkspace(projectId: string, revisionId: string, key: string) {
  return request.post(
    `${workspaceUrl(projectId)}/initialize`,
    { expectedSourceRevisionId: revisionId },
    writeConfig(key)
  )
}

export function confirmSourceBaseline(
  projectId: string,
  body: SourceBaselineConfirmation,
  key: string
) {
  return request.post<SourceBaselineConfirmationResult>(
    `${workspaceUrl(projectId)}/baseline-confirmations`,
    body,
    writeConfig(key)
  )
}

export function getSourceAnalysisChain(projectId: string, chainId: string, signal?: AbortSignal) {
  return request.get<SourceAnalysisChain>(
    `${workspaceUrl(projectId)}/analysis-chains/${encodeURIComponent(chainId)}`,
    { signal }
  )
}

export function resumeSourceAnalysis(
  projectId: string,
  chainId: string,
  expectedChainVersion: number,
  key: string
) {
  return request.post<SourceAnalysisChain>(
    workspaceUrl(projectId) + '/analysis-chains/' + encodeURIComponent(chainId) + '/resume',
    { expectedChainVersion },
    writeConfig(key)
  )
}

export function listSourceCommitFiles(
  projectId: string,
  commit: string,
  parentKey: string | undefined,
  keyword: string,
  page: number,
  signal?: AbortSignal
) {
  return request.get<PageResponse<SourceCommitFile>>(
    `${workspaceUrl(projectId)}/commits/${encodeURIComponent(commit)}/files`,
    {
      params: { parentKey, keyword: keyword || undefined, page, pageSize: 100 },
      signal
    }
  )
}

export function readCommitText(
  projectId: string,
  commit: string,
  fileKey: string,
  startLine: number,
  signal: AbortSignal
) {
  return request.get<CommitText>(
    workspaceUrl(projectId) +
      '/commits/' +
      encodeURIComponent(commit) +
      '/files/' +
      encodeURIComponent(fileKey) +
      '/context',
    { params: { startLine, lineCount: 500 }, signal }
  )
}
const repairs = (id: string) => workspaceUrl(id) + '/repair-sessions'
export function beginRepair(id: string, base: RepairBase, key: string) {
  return request.post<SourceSession>(repairs(id), base, writeConfig(key))
}
export function submitRepair(
  id: string,
  session: SourceSession,
  summary: string,
  operations: SourceEdit[],
  key: string
) {
  return request.post<{ status: 'PUBLISHED' | 'NO_CHANGES'; commit: string }>(
    repairs(id) + '/' + encodeURIComponent(session.sessionId) + '/commits',
    {
      expectedHeadCommit: session.baseCommit,
      expectedWorkspaceVersion: session.workspaceVersion,
      summary,
      operations
    },
    writeConfig(key)
  )
}
export function abortRepair(id: string, sessionId: string, key: string) {
  return request.post(
    repairs(id) + '/' + encodeURIComponent(sessionId) + '/abort',
    undefined,
    writeConfig(key)
  )
}
