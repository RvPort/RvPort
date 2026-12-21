import { screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import { parseMigrationPatch, summarizeMigrationPatch } from '../patch'
import { samplePatch } from '../testFixtures'
import ChangeCard from './ResultChangeCard'

function render(text = samplePatch, truncated = false) {
  const onReview = vi.fn()
  const patch = parseMigrationPatch(text)
  renderWithQueryClient(
    <ChangeCard
      patch={summarizeMigrationPatch(patch, truncated)}
      lines={patch.files}
      onReview={onReview}
    />
  )
  return { card: within(screen.getByRole('region', { name: '迁移变更' })), onReview }
}

it('previews the first diff, expands files independently and keeps review after folding', async () => {
  const { card, onReview } = render()
  expect(card.getByText('2 个文件有改动')).toBeVisible()
  expect(card.getByText('a_new')).toBeVisible()
  expect(card.queryByText('b_new')).not.toBeInTheDocument()
  const b = card.getByTitle('b/main.c')
  await userEvent.click(b)
  expect(b).toHaveAttribute('aria-expanded', 'true')
  expect(card.getByText('b_new')).toBeVisible()
  expect(card.getByText('a_old')).toBeVisible()
  await userEvent.click(card.getByRole('button', { name: '全部收起' }))
  expect(card.queryByText('b_new')).not.toBeInTheDocument()
  expect(card.getByText('+2')).toBeVisible()
  await userEvent.click(card.getByRole('button', { name: '专注审阅' }))
  expect(onReview).toHaveBeenCalledWith(card.getByRole('button', { name: '专注审阅' }))
  await userEvent.click(card.getByRole('button', { name: '审阅 b/main.c' }))
  expect(onReview).toHaveBeenLastCalledWith(
    card.getByRole('button', { name: '审阅 b/main.c' }),
    'b/main.c'
  )
})

it('expands more than three files and never totals a truncated preview', async () => {
  const text = ['a', 'b', 'c', 'd', 'e']
    .map((dir) =>
      samplePatch.split('diff -ruN baseline/b')[0].trimEnd().replaceAll('/a/', `/${dir}/`)
    )
    .join('\n')
  const { card } = render(text, true)
  expect(card.queryByText('+5')).not.toBeInTheDocument()
  expect(card.getAllByRole('listitem')).toHaveLength(5)
  await userEvent.click(card.getByRole('button', { name: '全部展开' }))
  expect(card.getAllByText('a_new')).toHaveLength(5)
  await userEvent.click(card.getByRole('button', { name: '全部收起' }))
  expect(card.queryByText('a_new')).not.toBeInTheDocument()
})
it('bounds a long preview and opens the exact file for the rest', async () => {
  const { card, onReview } = render(
    [
      '--- /dev/null',
      '+++ source/large.c',
      '@@ -0,0 +1,100 @@',
      ...Array.from({ length: 100 }, (_, i) => '+' + i + ';')
    ].join('\n')
  )
  expect(card.queryByText('99;')).not.toBeInTheDocument()
  await userEvent.click(card.getByRole('button', { name: /前 80 行/ }))
  expect(onReview).toHaveBeenCalledWith(card.getByRole('button', { name: /前 80 行/ }), 'large.c')
})
