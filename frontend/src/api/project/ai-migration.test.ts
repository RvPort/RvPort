import { beforeEach, expect, it, vi } from 'vitest'

const request = vi.hoisted(() => ({ get: vi.fn(), post: vi.fn() }))
vi.mock('../request', () => ({ default: request }))

import {
  createProjectAiMigration,
  getAiMigrationArtifactContent,
  getAiMigrationArtifactDownloadUrl,
  getAiMigrationHistory,
  getAiMigrationManualCommits,
  getAiMigrationRepoFile,
  getOptimizationResult,
  getVerificationResult,
  rollbackAiMigration
} from './ai-migration'

beforeEach(() => vi.clearAllMocks())

it('leaves authoritative report selection to the backend', () => {
  createProjectAiMigration('project')
  expect(request.post).toHaveBeenCalledWith(
    '/projects/project/ai-migrations',
    {},
    { suppressErrorToast: true }
  )
})

it('sends the confirmed fix-list identity when launching from a confirmation', () => {
  createProjectAiMigration('project', 'confirmed-1')
  expect(request.post).toHaveBeenCalledWith(
    '/projects/project/ai-migrations',
    { confirmationId: 'confirmed-1' },
    { suppressErrorToast: true }
  )
})

it('reads history and an exact file revision with cancellation', () => {
  const signal = new AbortController().signal
  getAiMigrationHistory('run', signal)
  getAiMigrationManualCommits('run', signal)
  expect(request.get).toHaveBeenCalledWith('/ai-migrations/run/editor/commits', {
    signal,
    suppressErrorToast: true
  })
  getAiMigrationRepoFile('run', 'source/目录/a b.c', 'commit', signal)
  expect(request.get).toHaveBeenCalledWith('/ai-migrations/run/history', {
    signal,
    suppressErrorToast: true
  })
  expect(request.get).toHaveBeenCalledWith('/ai-migrations/run/repo-file', {
    params: { path: 'source/目录/a b.c', ref: 'commit' },
    signal,
    suppressErrorToast: true
  })
})

it('reads the requested artifact version', () => {
  getAiMigrationArtifactContent('run', 'diff', 3)
  expect(request.get).toHaveBeenCalledWith('/ai-migrations/run/artifacts/diff', {
    params: { artifactVersion: 3 },
    suppressErrorToast: true
  })
})

it.each(['diff', 'result', 'source', 'patch-series'] as const)(
  'downloads %s through the authenticated API route',
  (kind) => {
    expect(getAiMigrationArtifactDownloadUrl('run', kind, 3)).toBe(
      `/api/ai-migrations/run/artifacts/${kind}/download?artifactVersion=3`
    )
  }
)

it.each(['working-tree', 'commit', 'hard'] as const)(
  'passes %s rollback without inventing a result',
  (target) => {
    const body = {
      target,
      expectedProjectHeadCommit: 'project-head',
      expectedWorkspaceVersion: 7,
      ...(target === 'working-tree' ? {} : { commitHash: 'abc' })
    }
    rollbackAiMigration('run', body, 'rollback-key')
    expect(request.post).toHaveBeenCalledWith('/ai-migrations/run/rollback', body, {
      headers: { 'Idempotency-Key': 'rollback-key' },
      suppressErrorToast: true
    })
  }
)

it('reads raw result downloads while preserving error payloads', () => {
  const { signal } = new AbortController()
  getVerificationResult('v', signal)
  getOptimizationResult('o', signal)
  expect(request.get.mock.calls.map(([path]) => path)).toEqual([
    '/ai-migrations/verifications/v/artifacts/verify_result/download',
    '/ai-migrations/optimizations/o/optimize-result'
  ])
  const config = request.get.mock.calls[0][1]
  expect(config.signal).toBe(signal)
  expect(config.transformResponse('{"targets":[]}', {}, 200)).toEqual({ data: { targets: [] } })
  expect(config.transformResponse('{"code":"DENIED"}', {}, 403)).toEqual({ code: 'DENIED' })
  expect(config.transformResponse('oops', {}, 200)).toBe('oops')
})
