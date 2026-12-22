import { expect, it } from 'vitest'

import {
  appendTaskActivity,
  groupTaskActivity,
  summarizeTaskActivity,
  type TaskActivityUpdate
} from './taskActivity'

it('retains only the latest twenty distinct progress events in server order', () => {
  const event = { id: 0, date: '2026-12-03T10:00:00Z', message: '分析源码' }
  const history = Array.from({ length: 24 }, (_, id) => ({ ...event, id, progress: id }))
  const updates = history.reduce<TaskActivityUpdate[]>(
    (updates, entry) => appendTaskActivity(updates, entry) ?? updates,
    []
  )
  expect(updates).toEqual(history.slice(4))
  expect(appendTaskActivity(updates, { ...event, id: 16, progress: 16 })).toBe(updates)
  expect(appendTaskActivity(updates, { ...event, id: 25, progress: 23 })).toBe(updates)
  expect(appendTaskActivity(updates, { ...event, id: 25, progress: 24 })?.at(-1)?.progress).toBe(24)
})

it('keeps distinct structured actions with the same summary', () => {
  const event = {
    id: 1,
    date: '2026-12-03T10:00:00Z',
    message: '修改源码',
    detail: { kind: 'file', path: 'first.c', patch: '+one' }
  } satisfies TaskActivityUpdate
  const next = { ...event, id: 2, detail: { ...event.detail, path: 'second.c' } }
  expect(appendTaskActivity([event], next)).toEqual([event, next])
  expect(appendTaskActivity([event], event)).toEqual([event])
})

it('preserves narration order and groups only consecutive actions', () => {
  const date = '2026-12-03T10:00:03Z'
  const start = { id: 1, date, message: '正在分析源码' }
  const file = {
    id: 3,
    date,
    message: '修改文件',
    detail: { kind: 'file', path: 'main.c', patch: '+new' }
  } satisfies TaskActivityUpdate
  const finish = { id: 4, date, message: '正在分析源码' }
  expect(groupTaskActivity([start, { ...start, id: 2, progress: 25 }, file, finish])).toEqual([
    { kind: 'narration', date, id: 1, text: '正在分析源码' },
    { kind: 'actions', id: 3, entries: [file] },
    { kind: 'narration', date, id: 4, text: '正在分析源码' }
  ])
})

it.each([
  ['AI_REVIEW_PROGRESS {"totalBatches":26,"validatedBatches":12}', 'AI 复核已完成 12 / 26 批'],
  ['AI_REVIEW_PROGRESS {"totalBatches":2,"validatedBatches":3}', '正在复核候选条目'],
  ['AI_REVIEW_PROGRESS truncated', '正在复核候选条目'],
  ['正在分析源码\r\n原始详情', '正在分析源码'],
  ['a'.repeat(130), 'a'.repeat(120) + '…']
])('summarizes %s for the execution feed', (input, expected) => {
  expect(summarizeTaskActivity(input)).toBe(expected)
})
