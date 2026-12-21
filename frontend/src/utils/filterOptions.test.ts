import { describe, expect, it } from 'vitest'

import { normalizeFilterValue, withAllFilterOption } from './filterOptions'

describe('list filter options', () => {
  it('offers a single all option and preserves business options including numeric zero', () => {
    expect(
      withAllFilterOption([
        { label: '旧全部', value: '' },
        { label: '零', value: 0 },
        { label: '成功', value: 'SUCCESS' }
      ])
    ).toEqual([
      { label: '全部', value: '' },
      { label: '零', value: 0 },
      { label: '成功', value: 'SUCCESS' }
    ])
    expect(withAllFilterOption()).toEqual([{ label: '全部', value: '' }])
  })
  it('unsets only the all value', () => {
    expect(normalizeFilterValue('')).toBeUndefined()
    expect(normalizeFilterValue(undefined)).toBeUndefined()
    expect(normalizeFilterValue(0)).toBe(0)
    expect(normalizeFilterValue('SOURCE')).toBe('SOURCE')
  })
})
