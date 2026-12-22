import { expect, it } from 'vitest'

import { summarizeTaskActivity } from '../../taskActivity'
import { createMigrationActivityReader } from './migrationActivity'

const migrationActivity = (log: string) =>
  createMigrationActivityReader()(log, true).turns.flatMap((t) => t.actions)

function line(event: object) {
  return '[STDOUT] ' + JSON.stringify(event)
}
const delta = (text: string) =>
  line({ type: 'message_update', assistantMessageEvent: { type: 'text_delta', delta: text } })
const start = (id: string, toolName: string, args: object) =>
  line({ type: 'tool_execution_start', toolCallId: id, toolName, args })
const end = (id: string, result: object, isError = false) =>
  line({ type: 'tool_execution_end', toolCallId: id, result, isError })

it('joins text fragments and pairs interleaved tool results with the originating action', () => {
  const entries = migrationActivity(
    [
      delta('准备'),
      delta('检查'),
      start('a', 'bash', { command: 'make' }),
      start('b', 'edit', { path: 'main.c' }),
      end('b', { details: { diff: '+line' } }),
      end('a', { content: [{ type: 'text', text: 'done' }], details: { exitCode: 0 } })
    ].join('\n')
  )
  expect(entries).toMatchObject([
    { kind: 'message', text: '准备检查' },
    { kind: 'tool', name: 'bash', target: 'make', output: 'done', exitCode: 0, failed: false },
    { kind: 'tool', name: 'edit', target: 'main.c', patch: '+line' }
  ])
})

it('keeps unconfirmed changes, failed edits and reads out of changed files', () => {
  const entries = migrationActivity(
    [
      'ordinary log',
      '[STDOUT] {broken',
      delta(''),
      start('r', 'read', { path: 'a' }),
      start('w', 'write', { path: 'b' }),
      end('w', {}, true),
      start('e', 'edit', { path: 'c' }),
      end('unknown', {}),
      line({ type: 'session' })
    ].join('\n')
  )
  expect(entries).toMatchObject([
    { kind: 'tool', name: 'read', target: 'a' },
    { kind: 'tool', name: 'write', target: 'b', failed: true },
    { kind: 'tool', name: 'edit', target: 'c' }
  ])
  expect(entries[0]).toMatchObject({ done: false })
  expect(entries[1]).toMatchObject({ done: true, failed: true })
})

it('renders a confirmed write without inventing a patch and retains earlier activity', () => {
  const log = Array.from({ length: 25 }, (_, i) =>
    [start(String(i), 'write', { file_path: 'test.c' }), end(String(i), {})].join('\n')
  ).join('\n')
  expect(migrationActivity(log)).toHaveLength(25)
  expect(migrationActivity(log).at(-1)).toMatchObject({
    name: 'write',
    target: 'test.c',
    done: true
  })
  expect(migrationActivity(log).at(-1)).not.toHaveProperty('patch')
})

it('keeps long model replies to a short first-line summary', () => {
  const log = [delta('\n'), delta('x'.repeat(150)), delta('more text')].join('\n')
  const action = migrationActivity(log)[0]
  expect(action.kind === 'message' && summarizeTaskActivity(action.text)).toBe(
    'x'.repeat(120) + '…'
  )
  expect(migrationActivity(delta('first\nsecond'))[0]).toMatchObject({
    kind: 'message',
    text: 'first\nsecond'
  })
})

it('keeps consecutive commands in their own turns and pages while preserving late results', () => {
  const read = createMigrationActivityReader()
  const commands = (ids: string[]) => ids.map((id) => start(id, 'bash', { command: id }))
  const first = [
    ...commands(['a', 'b', 'c']),
    line({ type: 'turn_end' }),
    line({ type: 'turn_start' })
  ].join('\n')
  const next = start('d', 'bash', { command: 'check' })
  read(first + '\n' + next.slice(0, 20))
  read(
    next.slice(20) +
      '\n' +
      line({ type: 'message_end', padding: 'x'.repeat(4 * 1024 * 1024) }) +
      '\n'
  )
  const entries = read(end('a', { content: [{ type: 'text', text: 'done' }] }), true).turns
  expect(entries[0].actions[0]).toMatchObject({ target: 'a', output: 'done' })
  expect(entries.map((t) => t.actions.map((e) => e.id))).toEqual([['a', 'b', 'c'], ['d']])
})

it('starts a new command group after model text or a file operation', () => {
  const command = (id: string) => start(id, 'bash', { command: id })
  const entries = migrationActivity(
    [
      command('a'),
      line({ type: 'turn_start' }),
      command('b'),
      delta('检查源码'),
      command('c'),
      start('read', 'read', { path: 'main.c' }),
      command('d'),
      start('edit', 'edit', { path: 'main.c' }),
      end('edit', {}),
      command('e'),
      end('c', {}, true)
    ].join('\n')
  )
  const order = entries.map((entry) => (entry.kind === 'message' ? entry.text : entry.id))
  expect(order).toEqual(['a', 'b', '检查源码', 'c', 'read', 'd', 'edit', 'e'])
  expect(entries.find(({ id }) => id === 'c')).toMatchObject({ failed: true })
})

it('offers diagnostics for unreadable events, unsupported tools and unfinished replay', () => {
  const read = createMigrationActivityReader()
  expect(read(start('a', 'bash', { command: 'make' }) + '\n').incomplete).toBe(false)
  expect(read('', true).incomplete).toBe(true)
  for (const line of ['{broken', 'legacy output', '{"type":"other"}', start('x', 'other', {})]) {
    expect(createMigrationActivityReader()(line + '\n').incomplete).toBe(true)
  }
  expect(createMigrationActivityReader()('', true).incomplete).toBe(true)
  expect(read(end('a', {}) + '\n[执行器输出] exit=0', true).incomplete).toBe(false)
})

it('keeps partial output and the toolResult message on the original action', () => {
  const read = createMigrationActivityReader()
  const initial = read(
    [
      line({ type: 'turn_start' }),
      line({ type: 'message_start', message: { role: 'user', content: '输入' } }),
      line({ type: 'message_end', message: { role: 'user', content: '输入' } }),
      start('file', 'read', { path: 'src.c' }),
      line({
        type: 'tool_execution_update',
        toolCallId: 'file',
        partialResult: { content: [{ type: 'text', text: '部分输出' }] }
      })
    ].join('\n') + '\n'
  )
  expect(initial.turns[0].actions).toMatchObject([
    { role: 'user', text: '输入' },
    { id: 'file', output: '部分输出', done: false }
  ])
  const finished = read(
    line({
      type: 'message_end',
      message: {
        role: 'toolResult',
        toolCallId: 'file',
        isError: true,
        content: [{ type: 'text', text: '读取失败' }]
      }
    }) +
      '\n' +
      line({ type: 'turn_end' }),
    true
  )
  expect(finished.incomplete).toBe(false)
  expect(finished.turns[0].actions).toHaveLength(2)
  expect(finished.turns[0].actions[1]).toMatchObject({
    id: 'file',
    failed: true,
    output: '读取失败'
  })
  expect(initial.turns[0].actions[1]).toMatchObject({ output: '部分输出', done: false })
})

it('opens a turn before it has output and flags a terminal log missing its turn end', () => {
  const read = createMigrationActivityReader()
  expect(read(line({ type: 'turn_start' }) + '\n').turns).toEqual([
    { id: 1, explicit: true, ended: false, actions: [] }
  ])
  expect(read('', true).incomplete).toBe(true)
})
