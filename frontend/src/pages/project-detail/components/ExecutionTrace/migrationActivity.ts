function object(value: unknown): Record<string, unknown> {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {}
}

function text(value: unknown) {
  return typeof value === 'string' ? value : ''
}

function toolOutput(result: unknown) {
  const { content } = object(result)
  return Array.isArray(content)
    ? content
        .map(object)
        .filter((part) => part.type === 'text')
        .map((part) => text(part.text))
        .join('\n')
    : text(result)
}

export type MigrationMessage = {
  id: string
  kind: 'message'
  role: 'user' | 'assistant'
  text: string
}
export type MigrationTool = {
  id: string
  kind: 'tool'
  name: string
  args: Record<string, unknown>
  target: string
  output: string
  done: boolean
  failed?: boolean
  exitCode?: number
  patch?: string
}
export type MigrationAction = MigrationMessage | MigrationTool
export interface MigrationTurn {
  id: number
  explicit: boolean
  ended: boolean
  actions: MigrationAction[]
}
export interface MigrationTranscript {
  turns: MigrationTurn[]
  incomplete: boolean
}

const lifecycleEvents = new Set([
  'agent_start',
  'agent_end',
  'turn_start',
  'turn_end',
  'message_start',
  'message_update',
  'message_end',
  'tool_execution_start',
  'tool_execution_update',
  'tool_execution_end'
])

export function isMigrationEvent(type: unknown) {
  return typeof type === 'string' && lifecycleEvents.has(type)
}

export function isExecutorMetadata(line: string) {
  return !line || line.startsWith('MODEL_EXECUTION ') || line.startsWith('[执行器输出] exit=')
}

export function createMigrationActivityCollector() {
  const turns: MigrationTurn[] = []
  const calls = new Map<string, MigrationTool>()
  let turn: MigrationTurn | undefined
  let message: MigrationMessage | undefined
  let incomplete = false
  let sequence = 0

  function begin(explicit: boolean) {
    turn = { id: turns.length + 1, explicit, ended: false, actions: [] }
    turns.push(turn)
    message = undefined
    return turn
  }

  function add(action: MigrationAction) {
    const current = turn ?? begin(false)
    current.actions.push(action)
  }

  function updateMessage(role: MigrationMessage['role'], content: string, delta = false) {
    if (!content) return
    if (!message || message.role !== role) {
      const current = turn ?? begin(false)
      message = { id: `message-${++sequence}`, kind: 'message', role, text: '' }
      current.actions.push(message)
    }
    message.text = delta ? message.text + content : content
  }

  function result(call: MigrationTool, value: unknown, error: unknown, final: boolean) {
    const output = toolOutput(value)
    if (output || final) call.output = output || call.output
    if (!final) return
    const details = object(object(value).details)
    call.done = true
    if (typeof details.exitCode === 'number') call.exitCode = details.exitCode
    call.failed = error === true || (call.exitCode !== undefined && call.exitCode !== 0)
    if (typeof details.diff === 'string') call.patch = details.diff
  }

  function append(event: Record<string, unknown>) {
    const callId = text(event.toolCallId)
    if (event.type === 'turn_start') {
      if (turn) incomplete = true
      begin(true)
    } else if (event.type === 'turn_end') {
      if (turn) turn.ended = true
      turn = undefined
      message = undefined
    } else if (event.type === 'message_start' || event.type === 'message_end') {
      const payload = object(event.message)
      if (event.type === 'message_start') message = undefined
      if (payload.role === 'user' || payload.role === 'assistant') {
        updateMessage(payload.role, text(payload.content) || toolOutput(payload))
      } else if (payload.role === 'toolResult' && event.type === 'message_end') {
        const call = calls.get(text(payload.toolCallId))
        if (!call) incomplete = true
        else if (!call.done || !call.output)
          result(call, payload, payload.isError ?? call.failed, true)
      }
      if (event.type === 'message_end') message = undefined
    } else if (event.type === 'message_update') {
      const part = object(event.assistantMessageEvent)
      if (part.type === 'text_delta') updateMessage('assistant', text(part.delta), true)
    } else if (event.type === 'tool_execution_start') {
      if (callId && calls.has(callId)) return
      const name = text(event.toolName)
      const args = object(event.args)
      const target = text(args.command) || text(args.path) || text(args.file_path)
      if (!callId || !name || !target) incomplete = true
      const call: MigrationTool = {
        id: callId || `tool-${++sequence}`,
        kind: 'tool',
        name,
        args,
        target,
        output: '',
        done: false
      }
      message = undefined
      add(call)
      if (callId) calls.set(callId, call)
    } else if (event.type === 'tool_execution_end' || event.type === 'tool_execution_update') {
      const call = calls.get(callId)
      if (!call) incomplete = true
      else if (!call.done) {
        const final = event.type === 'tool_execution_end'
        result(call, final ? event.result : event.partialResult, event.isError, final)
      }
    } else if (!isMigrationEvent(event.type)) incomplete = true
  }

  function snapshot(ended: boolean): MigrationTranscript {
    return {
      turns: turns.map((t) => ({ ...t, actions: t.actions.map((action) => ({ ...action })) })),
      incomplete:
        incomplete ||
        (ended && (!turns.length || !!turn?.explicit || [...calls.values()].some((c) => !c.done)))
    }
  }
  return { append, snapshot }
}

/** 从 stdout 回放 pi 事件，普通任务日志仍由原始日志面板展示。 */
export function createMigrationActivityReader() {
  const collector = createMigrationActivityCollector()
  let partial = ''
  let unparsed = false
  return (chunk: string, ended = false): MigrationTranscript => {
    const lines = (partial + chunk).split('\n')
    partial = ended ? '' : (lines.pop() ?? '')
    for (const raw of lines) {
      const line = raw.replace(/^(?:\[STDOUT\]\s*)+/, '').trimStart()
      if (isExecutorMetadata(line)) continue
      try {
        collector.append(object(JSON.parse(line)))
      } catch {
        unparsed = true
      }
    }
    const transcript = collector.snapshot(ended)
    return { ...transcript, incomplete: transcript.incomplete || unparsed }
  }
}
