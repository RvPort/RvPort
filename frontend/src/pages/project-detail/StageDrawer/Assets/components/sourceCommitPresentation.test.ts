import { describe, expect, it } from 'vitest'

import { presentSourceCommit } from './sourceCommitPresentation'

describe('source commit presentation', () => {
  it.each([
    ['IMPORT', '导入源码更新', '源码导入'],
    ['AI_REPAIR', 'AI 迁移修复', 'AI 修复'],
    ['AI_REVERT', '回滚 AI 迁移源码', 'AI 修复回滚'],
    ['MANUAL_REPAIR', '修复 src/foo / bar', '人工修复'],
    ['OTHER', '自定义 / custom', 'OTHER']
  ])('preserves the original title for %s', (origin, summary, source) => {
    expect(presentSourceCommit({ origin, summary })).toEqual({ title: summary, source })
  })

  it.each([
    ['MANUAL_REPAIR', '验证报告更新', 'Verification report update', '构建验证'],
    ['MANUAL_REPAIR', '人工编辑迁移结果', 'Editor manual save', '人工修复'],
    ['VERIFY_REPAIR', 'AI 构建验证修复', 'Verify reflow fix', '构建验证'],
    ['OPTIMIZE_REPAIR', 'AI 性能优化', 'Performance optimization', '性能优化']
  ])('recognizes system title %s %s', (origin, title, summaryEn, source) => {
    const summary = title + ' / ' + summaryEn
    expect(presentSourceCommit({ origin, summary, summaryEn })).toEqual({ title, source })
    expect(presentSourceCommit({ origin, summary })).toEqual({ title, source })
    expect(presentSourceCommit({ origin, summary: title, summaryEn })).toEqual({ title, source })
  })

  it('does not reclassify manual titles with conflicting English metadata or another origin', () => {
    const summary = '验证报告更新 / Verification report update'
    expect(
      presentSourceCommit({ origin: 'MANUAL_REPAIR', summary, summaryEn: 'Manual source repair' })
    ).toEqual({ title: summary, source: '人工修复' })
    expect(presentSourceCommit({ origin: 'IMPORT', summary })).toEqual({
      title: summary,
      source: '源码导入'
    })
  })
})
