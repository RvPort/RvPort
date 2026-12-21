import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'

import ReviewListFilters from './ReviewListFilters'

it.each([
  ['筛选问题状态', 'reviewState'],
  ['筛选问题来源', 'sourceType'],
  ['筛选条目来源', 'origin'],
  ['筛选 AI 建议', 'enhancement'],
  ['筛选迁移状态', 'migrationState']
])('clears %s through an explicit all option', async (label, key) => {
  const filter = vi.fn()
  const migration = vi.fn()
  const user = userEvent.setup()
  render(
    <ReviewListFilters
      params={{
        reviewState: 'TO_FIX',
        sourceType: 'KB_FINDING',
        origin: 'SCANNER',
        enhancement: 'REMOVE'
      }}
      filter={filter}
      migrationState="NOT_MIGRATED"
      onMigrationStateChange={migration}
    />
  )
  await user.click(screen.getByRole('combobox', { name: label }))
  await user.click(await screen.findByRole('option', { name: '全部' }))
  if (key === 'migrationState') expect(migration).toHaveBeenCalledWith(undefined)
  else expect(filter).toHaveBeenCalledWith(key, undefined)
})

it('requests pending insert suggestions and omits the filter for standard reports', async () => {
  const filter = vi.fn()
  const props = { params: {}, filter, onMigrationStateChange: vi.fn() }
  const user = userEvent.setup()
  const { rerender } = render(<ReviewListFilters {...props} />)
  await user.click(screen.getByRole('combobox', { name: '筛选 AI 建议' }))
  await user.click(await screen.findByRole('option', { name: '待处理 · 新增' }))
  expect(filter).toHaveBeenCalledWith('enhancement', 'INSERT')
  rerender(<ReviewListFilters {...props} showSuggestions={false} />)
  expect(screen.queryByRole('combobox', { name: '筛选 AI 建议' })).not.toBeInTheDocument()
})
