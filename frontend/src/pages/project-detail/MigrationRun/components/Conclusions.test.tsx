import { screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import Conclusions from './Conclusions'

it('moves focus to the new conclusions and bounds the last page', async () => {
  const entries = Array.from({ length: 21 }, (_, i) => ({
    id: `entry-${i}`,
    status: 'DONE' as const,
    files: []
  }))
  renderWithQueryClient(<Conclusions entries={entries} />)
  expect(screen.getByRole('button', { name: '上一页' })).toBeDisabled()
  expect(screen.getAllByRole('listitem')).toHaveLength(20)
  await userEvent.click(screen.getByRole('button', { name: '下一页' }))
  expect(screen.getByRole('list', { name: '文件结论' })).toHaveFocus()
  expect(screen.getByText('entry-20')).not.toBeVisible()
  await userEvent.click(screen.getByText('查看结论编号'))
  expect(screen.getByText('entry-20')).toBeVisible()
  expect(screen.getByRole('button', { name: '下一页' })).toBeDisabled()
  await userEvent.selectOptions(screen.getByRole('combobox', { name: '结论页码' }), '1')
  await userEvent.click(screen.getAllByText('查看结论编号')[0])
  expect(screen.getByText('entry-0')).toBeVisible()
})

it('summarizes completed file notes and expands the original reason and identifier', async () => {
  renderWithQueryClient(
    <Conclusions
      entries={[
        {
          id: 'rule-42',
          status: 'DONE',
          files: [],
          changeSummary: '替换 add_vectors 中的 `__m256`',
          reason: 'DONE: 目标平台需要 RVV'
        }
      ]}
    />
  )
  expect(screen.getByText('全部已迁移')).toBeVisible()
  expect(screen.getByText('add_vectors').tagName).toBe('CODE')
  expect(screen.getByText('__m256').tagName).toBe('CODE')
  expect(screen.getByText('rule-42')).not.toBeVisible()
  await userEvent.click(screen.getByText('add_vectors'))
  expect(screen.getByText('目标平台需要 RVV')).toBeVisible()
  expect(screen.getByText('rule-42')).toBeVisible()
})
it('keeps different outcomes visible and does not claim success for empty results', () => {
  const { rerender } = renderWithQueryClient(
    <Conclusions
      entries={[
        { id: 'a', files: [], status: 'DONE', changeSummary: '改动' },
        { id: 'b', files: [], status: 'NO_WORK_NEEDED', reason: '已有支持' },
        { id: 'c', files: [], status: 'PENDING', reason: '需核对' }
      ]}
    />
  )
  expect(screen.queryByText('全部已迁移')).toBeNull()
  for (const status of ['已迁移', '无需迁移', '未形成结论'])
    expect(screen.getByText(status)).toBeVisible()
  rerender(<Conclusions entries={[]} />)
  expect(screen.queryByText('全部已迁移')).toBeNull()
  expect(screen.getByText('此文件暂无逐条结论')).toBeVisible()
})
it.each([
  ['NO_WORK_NEEDED', '均无需迁移', '无需迁移'],
  ['PENDING', '均未形成结论', '未形成结论']
] as const)(
  'groups %s across a file and the overview without hiding navigation',
  async (status, heading, label) => {
    const entries = ['a', 'b'].map((id) => ({
      id,
      status,
      files: ['src/a.cpp'],
      changeSummary: '更新 dot_product',
      reason: '补充原因'
    }))
    const onReview = vi.fn()
    const { rerender } = renderWithQueryClient(<Conclusions entries={entries} />)
    expect(screen.getByText(heading)).toBeVisible()
    expect(screen.queryByText(label)).toBeNull()
    rerender(<Conclusions entries={entries} onReview={onReview} />)
    expect(screen.getByText(heading)).toBeVisible()
    expect(screen.getByText('a')).not.toBeVisible()
    const link = screen.getAllByRole('button', { name: 'src/a.cpp' })[0]
    await userEvent.click(link)
    expect(onReview).toHaveBeenCalledWith(link, 'src/a.cpp', 'a')
    expect(screen.getByText('a')).not.toBeVisible()
    await userEvent.click(screen.getAllByText('dot_product')[0])
    expect(screen.getAllByText('补充原因')[0]).toBeVisible()
    expect(screen.getByText('a')).toBeVisible()
    expect(screen.getByText('b')).not.toBeVisible()
  }
)
it('keeps incomplete results and mixed pages from claiming all items were migrated', () => {
  const entries = Array.from({ length: 21 }, (_, i) => ({
    id: String(i),
    status: 'DONE' as const,
    files: [],
    reason: '已完成'
  }))
  const { rerender } = renderWithQueryClient(
    <Conclusions entries={entries} missingCount={1} onReview={vi.fn()} />
  )
  expect(screen.getByText('缺少 1 条结论')).toBeVisible()
  expect(screen.queryByText('全部已迁移')).toBeNull()
  rerender(<Conclusions entries={[...entries, { id: 'last', status: 'PENDING', files: [] }]} />)
  expect(screen.queryByText('全部已迁移')).toBeNull()
  expect(screen.getAllByText('已迁移')).toHaveLength(20)
})
it('keeps file names and calls intact in single conclusions', () => {
  renderWithQueryClient(
    <Conclusions
      entries={[
        {
          id: 'single',
          files: [],
          status: 'NO_WORK_NEEDED',
          reason: '查看 riscv_vector.h 和 load()'
        }
      ]}
    />
  )
  expect(screen.getByText('riscv_vector.h').tagName).toBe('CODE')
  expect(screen.getByText('load()').tagName).toBe('CODE')
  expect(screen.getByText('无需迁移')).toBeVisible()
})

it('reveals a linked conclusion on a later page and allows collapsing it', async () => {
  const entries = Array.from({ length: 22 }, (_, i) => ({
    id: 'id-' + i,
    status: 'DONE' as const,
    files: [],
    changeSummary: 'note ' + i
  }))
  renderWithQueryClient(<Conclusions entries={entries} targetId="id-21" />)
  expect(screen.getByText('id-21')).toBeVisible()
  expect(screen.getByText('id-20')).not.toBeVisible()
  await userEvent.click(screen.getByText('note 21'))
  expect(screen.getByText('id-21')).not.toBeVisible()
})
