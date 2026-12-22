import { expect, it, vi } from 'vitest'

import { getProjectTaskLogContent } from '@/api/project/build-validation'
import type { ProjectTaskLogContent } from '@/types/project/task-log'

import { migrationSnapshotActivity, readMigrationTaskSnapshot } from './migrationSnapshot'

vi.mock('@/api/project/build-validation', () => ({ getProjectTaskLogContent: vi.fn() }))

const user = { timestamp: 101, role: 'user', content: [{ type: 'text', text: '开始迁移' }] }
const text = (text: string) => ({ type: 'text', text })
const assistant = (content: object[], stopReason = 'toolUse') => ({
  role: 'assistant',
  content,
  stopReason
})
const finish = assistant([text('完成')], 'stop')
const call = (id: string, name = 'bash', args: object = { command: 'make' }) => ({
  type: 'toolCall',
  id,
  name,
  arguments: args
})
const result = (toolCallId: string, toolName = 'bash') => ({
  role: 'toolResult',
  toolName,
  toolCallId,
  isError: false,
  content: [text(toolCallId)]
})
const snapshot = (messages: object[]) =>
  '[STDOUT] ' + JSON.stringify({ type: 'agent_end', messages })

it('restores calls in start order, pairs reversed results and keeps Bash in each originating turn', () => {
  const entries = migrationSnapshotActivity(
    snapshot([
      user,
      assistant([text('准备'), call('a'), call('b')]),
      result('b'),
      result('a'),
      assistant([call('c')]),
      { ...result('c'), isError: true, details: { exitCode: 2 } },
      assistant([call('r', 'read', { path: 'main.c' })]),
      result('r', 'read'),
      assistant([call('w', 'edit', { path: 'main.c' })]),
      { ...result('w', 'edit'), details: { diff: '+ok' } },
      finish
    ])
  )
  const turns = entries!.transcript.turns
  expect(turns.map((t) => t.actions.map((a) => (a.kind === 'message' ? a.text : a.id)))).toEqual([
    ['开始迁移', '准备', 'a', 'b'],
    ['c'],
    ['r'],
    ['w'],
    ['完成']
  ])
  expect(turns.every((t) => t.ended)).toBe(true)
  expect(turns[0].actions.slice(2)).toMatchObject(
    ['a', 'b'].map((output) => ({ output, done: true, failed: false }))
  )
  expect(turns[1].actions[0]).toMatchObject({ exitCode: 2, failed: true })
  expect(turns[2].actions[0]).toMatchObject({ name: 'read', target: 'main.c' })
  expect(turns[3].actions[0]).toMatchObject({ name: 'edit', patch: '+ok' })
})

it.each([
  '',
  '{broken',
  snapshot([]),
  snapshot([finish]),
  snapshot([user, assistant([], 'stop')]),
  snapshot([user, assistant([], 'length')]),
  snapshot([user, result('orphan'), finish]),
  snapshot([user, assistant([call('a')]), finish]),
  snapshot([user, assistant([call('a')]), result('a', 'write'), finish]),
  snapshot([user, assistant([call('a'), call('a')]), result('a'), finish]),
  snapshot([user, assistant([call('a', 'bash', {})]), result('a'), finish]),
  snapshot([user, finish]) + '\n' + JSON.stringify({ type: 'agent_start' }),
  snapshot([user, finish]) + '\n' + snapshot([user, finish]),
  JSON.stringify({ type: 'tool_execution_start', toolCallId: 'missing' }) +
    '\n' +
    snapshot([user, finish])
])('rejects an incomplete or ambiguous tail %#', (tail) => {
  expect(migrationSnapshotActivity(tail)).toBeUndefined()
})

it.each([
  { firstTime: 101, sameFile: true, matches: true },
  { firstTime: 99, sameFile: true, matches: false },
  { firstTime: 101, sameFile: false, matches: false }
])('checks the task input for a partial window %#', async ({ firstTime, sameFile, matches }) => {
  const tail: ProjectTaskLogContent = {
    type: 'stdout',
    logId: 'log-1',
    lines: 20,
    offset: 0,
    returnedLines: 20,
    totalLines: 300,
    content: snapshot([user, finish]),
    hasMore: true
  }
  const head = {
    ...tail,
    logId: sameFile ? tail.logId : 'other',
    hasMore: false,
    content: JSON.stringify({ type: 'message_start', message: { ...user, timestamp: firstTime } })
  }
  const read = vi.mocked(getProjectTaskLogContent)
  read
    .mockClear()
    .mockResolvedValueOnce({ logs: { stdout: tail } })
    .mockResolvedValueOnce({ logs: { stdout: head } })
  const signal = new AbortController().signal
  const entries = await readMigrationTaskSnapshot('task-1', signal)
  expect(read.mock.calls.map(([id, params]) => [id, params])).toEqual([
    ['task-1', { type: 'stdout', lines: 20, offset: 0 }],
    ['task-1', { type: 'stdout', lines: 6, offset: 294 }]
  ])
  if (matches)
    expect(entries?.turns[0].actions.at(-1)).toMatchObject({ kind: 'message', text: '完成' })
  else expect(entries).toBeUndefined()
})
