import { fireEvent, render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'

import FilterForm from './FilterForm'

it('normalizes custom filter input before publishing it and tolerates an absent optional renderer', () => {
  const change = vi.fn()
  render(
    <FilterForm
      queryKey={['filters']}
      searchResetVersion={0}
      values={{ keyword: 'old', optional: '' }}
      filters={{
        fields: [
          {
            name: 'keyword',
            type: 'custom',
            normalize: (value) => String(value).trim().toLowerCase(),
            render: ({ value, filters, onChange }) => (
              <button onClick={() => onChange('  NEXT  ')}>
                {String(value)}:{filters.keyword}
              </button>
            )
          },
          { name: 'optional', type: 'custom' }
        ]
      }}
      onFieldChange={change}
    />
  )
  fireEvent.click(screen.getByRole('button', { name: 'old:old' }))
  expect(change).toHaveBeenCalledExactlyOnceWith('keyword', 'next')
})

it('offers all for select filters and publishes an unset value while keeping other filters', async () => {
  const { default: userEvent } = await import('@testing-library/user-event')
  const change = vi.fn()
  const user = userEvent.setup()
  render(
    <FilterForm
      queryKey={['all-filters']}
      searchResetVersion={0}
      values={{ role: 'SOURCE', status: 'AVAILABLE' }}
      filters={{
        fields: [
          {
            name: 'role',
            type: 'select',
            placeholder: '角色',
            options: [{ label: 'x86 源环境', value: 'SOURCE' }]
          }
        ]
      }}
      onFieldChange={change}
    />
  )
  await user.click(screen.getByRole('combobox', { name: '角色' }))
  await user.click(await screen.findByText('全部'))
  expect(change).toHaveBeenCalledWith('role', undefined)
})
