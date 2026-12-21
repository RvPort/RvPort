import { expect, it, vi } from 'vitest'

import { readCommitText } from '@/api/project/source-workspace'

import { operationsFor, readDraft } from './repairDraft'
vi.mock('@/api/project/source-workspace', () => ({ readCommitText: vi.fn() }))
const file = { path: 'src/a', original: 'abc', text: 'abc', hash: 'old' }
it('guards existing edits and deletions, preserves line endings and marks additions absent', () => {
  expect(operationsFor([file])).toEqual([])
  expect(
    operationsFor([
      { ...file, ending: '\r\n', text: 'x\ny' },
      { ...file, path: 'b', hash: undefined },
      { ...file, path: 'c', deleted: true }
    ])
  ).toEqual([
    {
      path: 'src/a',
      content: 'x\r\ny',
      action: 'UPSERT',
      expectedContentHash: 'old',
      expectedAbsent: false
    },
    { path: 'b', content: 'abc', action: 'UPSERT', expectedAbsent: true },
    { path: 'c', action: 'DELETE', expectedContentHash: 'old', expectedAbsent: false }
  ])
})
it('rejects unsafe, duplicate, oversized or binary operations', () => {
  for (const path of ['../a', 'a//b', '/a', '.git/config'])
    expect(() => operationsFor([{ ...file, path, text: 'x' }])).toThrow()
  for (const text of ['x\0y', 'a'.repeat(2097153)])
    expect(() => operationsFor([{ ...file, text }])).toThrow()
  expect(() =>
    operationsFor([
      { ...file, deleted: true },
      { ...file, text: 'abc1' }
    ])
  ).toThrow()
})
it('checks commit identity and content before opening a draft', async () => {
  const item = { fileKey: 'key', path: file.path, name: 'a', kind: 'FILE' as const }
  const context = {
    fileKey: 'key',
    path: file.path,
    commit: 'sha',
    contentHash: 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
    contextAvailable: true,
    lines: [{ lineNumber: 1, text: 'abc' }],
    totalLines: 1,
    hasMore: false
  }
  const read = () => readDraft('p', 'sha', item, new AbortController().signal)
  vi.mocked(readCommitText)
    .mockResolvedValueOnce(context)
    .mockResolvedValueOnce({ ...context, commit: 'other' })
    .mockResolvedValueOnce({ ...context, contentHash: 'other' })
  expect((await read()).text).toBe('abc')
  await expect(read()).rejects.toThrow(/版本/)
  await expect(read()).rejects.toThrow(/还原/)
})
