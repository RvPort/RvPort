import { getProjectTaskLogContent } from '@/api/project/build-validation'

import {
  createMigrationActivityCollector,
  isExecutorMetadata,
  isMigrationEvent
} from './migrationActivity'

type LogObject = Record<string, unknown>

function isObject(value: unknown): value is LogObject {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
}

function validCall(block: LogObject) {
  const args = block.arguments
  if (!isObject(args) || typeof block.id !== 'string' || !block.id) return false
  if (block.name === 'bash') return typeof args.command === 'string' && Boolean(args.command)
  const path = args.path || args.file_path
  return (
    ['read', 'edit', 'write'].includes(String(block.name)) && typeof path === 'string' && !!path
  )
}

function readMessages(messages: unknown, observedCalls: Set<string>) {
  if (!Array.isArray(messages) || messages.length < 2 || !messages.every(isObject)) return
  const first = messages[0]
  const last = messages[messages.length - 1]
  const input = first.content
  const hasInput =
    typeof input === 'string'
      ? !!input
      : Array.isArray(input) &&
        input.some(
          (block: unknown) =>
            isObject(block) &&
            block.type === 'text' &&
            typeof block.text === 'string' &&
            block.text.length > 0
        )
  if (!hasInput || first.role !== 'user' || last.role !== 'assistant' || last.stopReason !== 'stop')
    return

  const collector = createMigrationActivityCollector()
  const { append } = collector
  append({ type: 'turn_start' })
  append({ type: 'message_end', message: first })
  const calls = new Map<string, string>()
  const pending = new Set<string>()
  for (const message of messages.slice(1)) {
    const blocks: unknown = message.content
    if (!Array.isArray(blocks) || !blocks.every(isObject)) return
    if (message.role === 'toolResult') {
      const id = message.toolCallId
      if (
        typeof id !== 'string' ||
        !pending.delete(id) ||
        calls.get(id) !== message.toolName ||
        typeof message.isError !== 'boolean' ||
        !blocks.every((block) => block.type === 'text' && typeof block.text === 'string')
      )
        return
      append({
        type: 'tool_execution_end',
        toolCallId: id,
        result: message,
        isError: message.isError
      })
      continue
    }
    if (message.role !== 'assistant' || pending.size) return
    if (message !== messages[1]) {
      append({ type: 'turn_end' })
      append({ type: 'turn_start' })
    }
    // Pi 先流式输出本条消息的说明，随后才真正启动其中声明的工具。
    const tools = []
    for (const block of blocks) {
      if (block.type === 'text' && typeof block.text === 'string') {
        append({
          type: 'message_update',
          assistantMessageEvent: { type: 'text_delta', delta: block.text }
        })
      } else if (block.type === 'toolCall' && validCall(block)) {
        tools.push(block)
      } else if (block.type !== 'thinking' && block.type !== 'redactedThinking') {
        return
      }
    }
    if (message !== last && (!tools.length || message.stopReason !== 'toolUse')) return
    for (const tool of tools) {
      const id = String(tool.id)
      if (calls.has(id)) return
      calls.set(id, String(tool.name))
      pending.add(id)
      append({
        type: 'tool_execution_start',
        toolCallId: id,
        toolName: tool.name,
        args: tool.arguments
      })
    }
  }
  if (pending.size || [...observedCalls].some((id) => !calls.has(id))) return
  append({ type: 'turn_end' })
  const transcript = collector.snapshot(true)
  if (
    transcript.incomplete ||
    !transcript.turns.some((t) =>
      t.actions.some((a) => a.kind === 'tool' || a.role === 'assistant')
    )
  )
    return
  return { transcript, firstMessage: first }
}

export function migrationSnapshotActivity(content: string) {
  let snapshot: LogObject | undefined
  let inputSeen = false
  const observedCalls = new Set<string>()
  for (const raw of content.split('\n')) {
    const line = raw.replace(/^(?:\[STDOUT\]\s*)+/, '').trim()
    if (line.startsWith('MODEL_EXECUTION ') && (snapshot || inputSeen)) return
    if (isExecutorMetadata(line)) continue
    let event: unknown
    try {
      event = JSON.parse(line)
    } catch {
      return
    }
    if (!isObject(event) || !isMigrationEvent(event.type) || snapshot) return
    if (
      event.type === 'message_start' &&
      isObject(event.message) &&
      event.message.role === 'user'
    ) {
      if (inputSeen) return
      inputSeen = true
    }
    if (typeof event.toolCallId === 'string') observedCalls.add(event.toolCallId)
    if (event.type === 'agent_end') snapshot = event
  }
  return readMessages(snapshot?.messages, observedCalls)
}

/** 核对同一份 stdout 的第一条输入，避免把重试留下的最后一段当作整个任务。 */
function matchesFirstInput(content: string, first: LogObject) {
  if (typeof first.timestamp !== 'number' || !Number.isFinite(first.timestamp)) return false
  for (const raw of content.split('\n')) {
    const line = raw.replace(/^(?:\[STDOUT\]\s*)+/, '').trim()
    if (!line.startsWith('{')) continue
    const event: unknown = JSON.parse(line)
    if (!isObject(event)) return false
    if (event.type === 'message_start' || event.type === 'message_end') {
      const message = event.message
      return (
        isObject(message) &&
        message.role === 'user' &&
        message.timestamp === first.timestamp &&
        JSON.stringify(message.content) === JSON.stringify(first.content)
      )
    }
    if (
      event.type === 'message_update' ||
      event.type === 'tool_execution_start' ||
      event.type === 'agent_end'
    )
      return false
  }
  return false
}

export async function readMigrationTaskSnapshot(taskId: string, signal: AbortSignal) {
  const config = { signal, suppressErrorToast: true }
  const read = async (lines: number, offset: number) =>
    (await getProjectTaskLogContent(taskId, { type: 'stdout', lines, offset }, config)).logs.stdout
  const tail = await read(20, 0)
  if (!tail || signal.aborted) return
  const snapshot = migrationSnapshotActivity(tail.content)
  if (!snapshot) return
  const transcript = snapshot.transcript
  if (!tail.hasMore) return transcript

  const headLines = 6
  if (!tail.logId || !Number.isSafeInteger(tail.totalLines) || tail.totalLines <= headLines) return
  const head = await read(headLines, tail.totalLines - headLines)
  if (
    !head ||
    signal.aborted ||
    head.hasMore ||
    head.logId !== tail.logId ||
    head.totalLines !== tail.totalLines ||
    !matchesFirstInput(head.content, snapshot.firstMessage)
  )
    return
  return transcript
}
