import { expect, it, vi } from 'vitest'

import { createTestQueryClient } from '@/test/test-utils'

import {
  publicationState,
  refreshPublishedSource,
  savedPublicationMessage,
  savedRunHead
} from './migrationPublication'

it.each([true, 'true'])('accepts explicit published value %s', (value) => {
  expect(publicationState(value)).toBe('published')
})
it.each([false, 'false'])('keeps explicit unpublished value %s', (value) => {
  expect(publicationState(value)).toBe('unpublished')
})
it.each([undefined, null, '', 'FALSE', 1, {}, 'yes'])(
  'does not infer publication from %s',
  (value) => {
    expect(publicationState(value)).toBe('unknown')
  }
)
it('uses the run HEAD for continued editing, never the project commit', () => {
  expect(
    savedRunHead({ baseCommit: 'base', commit: 'saved', runHead: 'head', projectCommit: 'project' })
  ).toBe('head')
  expect(savedRunHead({ baseCommit: 'base', commit: 'saved' })).toBe('saved')
})
it('distinguishes saved, published and legacy results', () => {
  const saved = { baseCommit: 'base', commit: 'saved' }
  expect(savedPublicationMessage(saved)).toContain('发布状态未知')
  expect(savedPublicationMessage({ ...saved, published: 'false' })).toContain('尚未发布')
  expect(
    savedPublicationMessage({ ...saved, published: true, projectCommit: '123456789' })
  ).toContain('12345678')
})
it('refreshes source facts only as the disconnected-event fallback', () => {
  const client = createTestQueryClient()
  const invalidate = vi.spyOn(client, 'invalidateQueries')
  refreshPublishedSource(client, 'p', true)
  expect(invalidate).not.toHaveBeenCalled()
  refreshPublishedSource(client, 'p', false)
  expect(invalidate).toHaveBeenCalledWith({ queryKey: ['project-source-commits', 'p'] })
  expect(invalidate).toHaveBeenCalledWith({ queryKey: ['project-overview', 'p'] })
})
