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
  it('renders verdict badge, confidence and bilingual reason with source refs', async () => {
    const onAccept = vi.fn()
    const onOverturn = vi.fn()
    renderWithQueryClient(
      <EnhancementCard enhancement={base} onAccept={onAccept} onOverturn={onOverturn} />
    )
    expect(screen.getByText('ADJUST')).toBeInTheDocument()
    expect(screen.getByText(/0\.85/)).toBeInTheDocument()
    expect(screen.getByText('源码核实：位于条件编译分支内')).toBeInTheDocument()
    expect(screen.getByText('Verified: guarded by conditional compilation')).toBeInTheDocument()
    expect(screen.getByText(/source:key:hash:2-6/)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: '接受建议' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /推\s*翻/ })).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: '接受建议' }))
    expect(onAccept).toHaveBeenCalledOnce()
  })

  it('hides action buttons when state is not PROPOSED', () => {
    renderWithQueryClient(
      <EnhancementCard
        enhancement={{ ...base, state: 'ACCEPTED' }}
        onAccept={vi.fn()}
        onOverturn={vi.fn()}
      />
    )
    expect(screen.queryByRole('button', { name: '接受建议' })).not.toBeInTheDocument()
    expect(screen.getByText('已接受')).toBeInTheDocument()
  })

  it('shows original-to-adjusted diff for ADJUST', () => {
    renderWithQueryClient(
      <EnhancementCard
        enhancement={{
          ...base,
          adjustment: { severity: 'low', suggestion: '降级为提示', suggestionEn: 'Downgrade to hint' }
        }}
        currentRiskLevel="MEDIUM"
        onAccept={vi.fn()}
        onOverturn={vi.fn()}
      />
    )
    expect(screen.getByText(/MEDIUM/)).toBeInTheDocument()
    expect(screen.getByText(/→/)).toBeInTheDocument()
    expect(screen.getByText(/low/)).toBeInTheDocument()
  })
})
