import type { ReactNode } from 'react'

/** 列表筛选使用空值表示全部，不将它作为业务枚举发送。 */
export function withAllFilterOption(
  options: { label: ReactNode; value: string | number }[] = [],
  label = '全部'
) {
  return [{ label, value: '' }, ...options.filter((option) => option.value !== '')]
}

export function normalizeFilterValue<T extends string | number>(
  value: T | undefined
): T | undefined {
  return value === '' ? undefined : value
}
