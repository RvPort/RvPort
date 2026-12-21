import { expect, it } from 'vitest'

import { splitDiff } from './splitDiff'
it('pairs replacements across pages without crossing context or hunk boundaries', () => {
  const a = { hunk: 1, kind: 'DELETED', oldLine: 65, newLine: null, text: 'a' } as const
  const b = { ...a, oldLine: 66, text: 'b' }
  const c = { hunk: 1, kind: 'ADDED', oldLine: null, newLine: 77, text: 'c' } as const
  const context = { hunk: 1, kind: 'CONTEXT', oldLine: 67, newLine: 78, text: 'x' } as const
  const d = { ...c, newLine: 79 }
  const e = { ...a, hunk: 2, oldLine: 103 }
  expect(splitDiff([a, b, c, context, d, e])).toEqual([
    { hunk: 1, before: a, after: c },
    { hunk: 1, before: b },
    { hunk: 1, before: context, after: context },
    { hunk: 1, after: d },
    { hunk: 2, before: e }
  ])
  expect(splitDiff([])).toEqual([])
})
