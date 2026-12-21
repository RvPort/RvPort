import { expect, it } from 'vitest'

import { parseOptimization, parseVerification } from './stageArtifacts'

it('preserves zero and omits invalid statistics', () => {
  const result = parseVerification({
    targets: [
      {
        name: 'main',
        entries: [{}],
        caseStats: { passed: 0, failed: -1 },
        coverage: { line: 0, branch: 101 }
      }
    ]
  })
  expect(result.targets[0]).toMatchObject({
    entryCount: 1,
    passed: 0,
    failed: undefined,
    line: 0,
    branch: undefined
  })
  expect(() => parseVerification({})).toThrow()
  expect(() => parseVerification({ targets: [{}] })).toThrow()
})
it('rejects invalid optimization results and keeps explicit failures', () => {
  for (const result of [
    null,
    {},
    { status: 'DONE' },
    { status: 'DONE', hotspots: [{}] },
    { status: 'UNKNOWN', hotspots: [] }
  ]) {
    expect(() => parseOptimization(result)).toThrow()
  }
  expect(parseOptimization({ status: 'FAIL: BLOCKED' })).toMatchObject({
    failed: true,
    reason: 'BLOCKED'
  })
  expect(
    parseOptimization({ status: 'DONE', hotspots: [], regression: { l2_regress: 'FAIL' } })
      .regressionFailed
  ).toBe(true)
})
it('shows selected strategy and complete comparisons only', () => {
  const result = parseOptimization({
    status: 'DONE',
    hotspots: [
      {
        hotspot: 'add',
        files: ['main.c'],
        ab_variants: [{ winner: true, kind: 'vectorize' }],
        metrics: { ipc_baseline: 0, ipc_variant: 1.2, instret_per_elem_variant: 3 }
      }
    ]
  })
  expect(result.hotspots[0]).toMatchObject({
    strategy: 'vectorize',
    comparisons: [{ before: 0, after: 1.2 }]
  })
})

it('reads legacy optimization exits only when status is blank and requires explicit hotspots for success', () => {
  expect(parseOptimization({ result: 'DONE', hotspots: [] }).failed).toBe(false)
  expect(parseOptimization({ status: ' ', result: 'FAIL: UNSUPPORTED' })).toMatchObject({
    failed: true,
    reason: 'UNSUPPORTED'
  })
  expect(parseOptimization({ status: 'FAIL', result: 'DONE', hotspots: [] }).failed).toBe(true)
  expect(() => parseOptimization({ result: 'DONE' })).toThrow()
  expect(() => parseOptimization({ status: 'UNKNOWN', result: 'DONE', hotspots: [] })).toThrow()
})

it('omits empty repair metadata but preserves real attempts and deduplicates paths', () => {
  const data = parseVerification({
    targets: [
      { name: 'a', reflow: { repaired: false, rounds: 0, reason: '', files: [] } },
      {
        name: 'b',
        reflow: { repaired: false, rounds: 2, reason: '未收敛', files: ['x', 'x', null] }
      }
    ]
  })
  expect(data.targets[0].reflow).toBeUndefined()
  expect(data.targets[1].reflow).toEqual({
    repaired: false,
    rounds: 2,
    reason: '未收敛',
    files: ['x']
  })
})
