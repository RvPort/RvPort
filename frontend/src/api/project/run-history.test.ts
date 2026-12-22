import { expect, it, vi } from 'vitest'

import request from '../request'
import { cancelRun, compareReports, histories, recheck } from './run-history'
import { abortRepair, beginRepair, resumeSourceAnalysis, submitRepair } from './source-workspace'
vi.mock('../request', () => ({ default: { get: vi.fn(), post: vi.fn() } }))
it('scopes the records and preserves pagination, filters and cancellation', () => {
  const signal = new AbortController().signal
  const cases = [
    [histories.fixes('p'), '/projects/p/dependency-auto-fixes'],
    [histories.snapshots('env'), '/environments/env/snapshots'],
    [histories.packages('run'), '/dependency-auto-fixes/run/items'],
    [histories.deployments('p'), '/projects/p/source-deployments'],
    [histories.findings('id'), '/test-comparisons/id/findings'],
    [histories.differences('rechecks', 'check'), '/rechecks/check/diff-items'],
    [
      histories.differences('report-comparisons', 'compare'),
      '/report-comparisons/compare/diff-items'
    ],
    [histories.revisions('p'), '/projects/p/sources']
  ] as const
  for (const [source, url] of cases) {
    source.read(3, signal)
    expect(request.get).toHaveBeenLastCalledWith(url, { params: { page: 3, pageSize: 10 }, signal })
  }
  histories.tasks('p', undefined, undefined, 5).read(2, signal)
  expect(request.get).toHaveBeenLastCalledWith('/projects/p/tasks', {
    params: { page: 2, pageSize: 5 },
    signal
  })
  histories.tasks('p', 'FAILED', 'KB_SCAN').read(1, signal)
  expect(request.get).toHaveBeenLastCalledWith('/projects/p/tasks', {
    params: { page: 1, pageSize: 10, type: 'KB_SCAN', status: 'FAILED' },
    signal
  })
})
it('sends both confirmation IDs only for confirmed lists', () => {
  const body = {
    basis: 'CONFIRMED_FIX_LIST' as const,
    baseReportId: 'left',
    baseConfirmationId: 'a',
    targetConfirmationId: 'b'
  }
  compareReports('right', body)
  expect(request.post).toHaveBeenLastCalledWith('/reports/right/comparisons', body)
  cancelRun('test-comparisons', 't')
  expect(request.post).toHaveBeenLastCalledWith('/test-comparisons/t/cancel')
  cancelRun('source-deployments', 'deployment')
  expect(request.post).toHaveBeenLastCalledWith('/source-deployments/deployment/cancel')
  recheck('p')
  expect(request.post).toHaveBeenLastCalledWith('/projects/p/rechecks/latest')
})
it('uses the issued session version and a separate idempotency key per write', () => {
  const root = '/projects/p/source-workspace/'
  const config = (key: string) => ({ headers: { 'Idempotency-Key': key } })
  const base = { expectedHeadCommit: 'head', expectedWorkspaceVersion: 8, confirmationId: 'fix' }
  beginRepair('p', base, 'a')
  expect(request.post).toHaveBeenLastCalledWith(root + 'repair-sessions', base, config('a'))
  const operations = [
    { path: 'a', action: 'DELETE' as const, expectedAbsent: false, expectedContentHash: 'hash' }
  ]
  submitRepair(
    'p',
    { sessionId: 's', baseCommit: 'head', workspaceVersion: 9, expiresAt: '' },
    'fix',
    operations,
    'b'
  )
  expect(request.post).toHaveBeenLastCalledWith(
    root + 'repair-sessions/s/commits',
    { expectedWorkspaceVersion: 9, expectedHeadCommit: 'head', summary: 'fix', operations },
    config('b')
  )
  abortRepair('p', 's', 'c')
  expect(request.post).toHaveBeenLastCalledWith(
    root + 'repair-sessions/s/abort',
    undefined,
    config('c')
  )
  resumeSourceAnalysis('p', 'chain', 7, 'd')
  expect(request.post).toHaveBeenLastCalledWith(
    root + 'analysis-chains/chain/resume',
    { expectedChainVersion: 7 },
    config('d')
  )
})
