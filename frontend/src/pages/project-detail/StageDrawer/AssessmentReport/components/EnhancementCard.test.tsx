import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'
import type { EnhancementSuggestion } from '@/types/project/assessment-review'

import { EnhancementCard } from './EnhancementCard'

const base: EnhancementSuggestion = {
  itemId: 'item-1',
  verdict: 'ADJUST',
  confidence: 0.85,
  reason: '源码核实：位于条件编译分支内',
  reasonEn: 'Verified: guarded by conditional compilation',
  sourceRefs: ['source:key:hash:2-6'],
  adjustment: { severity: 'low', suggestion: '降级为提示', suggestionEn: 'Downgrade to hint' },
  state: 'PROPOSED'
}

describe('EnhancementCard', () => {
  it('shows the proposed changes, bilingual evidence and unique references', async () => {
    const decide = vi.fn()
    renderWithQueryClient(
      <EnhancementCard
        enhancement={{
          ...base,
          sourceRefs: ['ref', 'ref'],
          adjustment: { ...base.adjustment, actionable: false, blocking: true }
        }}
        currentRiskLevel="MEDIUM"
        onDecision={decide}
      />
    )
    expect(screen.getByText('AI 建议调整')).toBeVisible()
    expect(screen.getByText('置信度 85%')).toBeVisible()
    expect(screen.getByText('风险等级 中风险 → 低风险')).toBeVisible()
    expect(screen.getByText('可操作性 不可操作')).toBeVisible()
    expect(screen.getByText('是否阻塞 是')).toBeVisible()
    expect(screen.getByText(base.reason)).toBeVisible()
    await userEvent.click(screen.getByText('英文说明'))
    expect(screen.getByText(base.reasonEn)).toBeVisible()
    expect(screen.getByText('Downgrade to hint')).toBeVisible()
    await userEvent.click(screen.getByText('证据引用（1）'))
    expect(screen.getByText('ref')).toBeVisible()
    await userEvent.click(screen.getByRole('button', { name: '采纳调整' }))
    expect(decide).toHaveBeenCalledWith(true)
  })

  it.each([
    ['ACCEPTED', '已采纳'],
    ['OVERTURNED', '未采纳']
  ] as const)('shows %s without actions or repeated evidence', (state, label) => {
    renderWithQueryClient(
      <EnhancementCard
        enhancement={{ ...base, verdict: 'KEEP', reasonEn: base.reason, sourceRefs: [], state }}
        onDecision={vi.fn()}
      />
    )
    expect(screen.getByText(label)).toBeVisible()
    expect(screen.queryByRole('button')).not.toBeInTheDocument()
    expect(screen.queryByText('英文说明')).not.toBeInTheDocument()
    expect(screen.queryByText(/证据引用/)).not.toBeInTheDocument()
  })
})

it.each([
  ['TO_FIX', 'REMOVE', '移出待修复清单'],
  ['EXCLUDED', 'REMOVE', '替换当前排除原因'],
  ['EXCLUDED', 'KEEP', '不会恢复该问题']
] as const)('explains the effect on %s when accepting %s', (reviewState, verdict, message) => {
  renderWithQueryClient(
    <EnhancementCard
      enhancement={{ ...base, verdict }}
      reviewState={reviewState}
      onDecision={vi.fn()}
    />
  )
  expect(screen.getByText(new RegExp(message))).toBeVisible()
})
