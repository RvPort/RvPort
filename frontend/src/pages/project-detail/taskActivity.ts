export type TaskActivityDetail =
  | { kind: 'narration'; text: string }
  | { kind: 'fileOperation'; path: string; operation: 'read' | 'edit' | 'write'; failed?: boolean }
  | { kind: 'command'; command: string; output?: string; exitCode?: number; failed?: boolean }
  | { kind: 'file'; path: string; patch: string; additions?: number; deletions?: number }

export interface TaskActivityUpdate {
  id: number
  date: string
  message: string
  progress?: number | null
  detail?: TaskActivityDetail
}

export type ExecutionEntry = Omit<TaskActivityUpdate, 'id'> & { id: number | string }

type TaskActivityBlock =
  | { kind: 'narration'; id: ExecutionEntry['id']; text: string; date: string }
  | {
      kind: 'fileOperation'
      id: ExecutionEntry['id']
      detail: Extract<TaskActivityDetail, { kind: 'fileOperation' }>
    }
  | { kind: 'actions'; id: ExecutionEntry['id']; entries: ExecutionEntry[] }

export function summarizeTaskActivity(message: string) {
  const firstLine = message.trim().split(/\r?\n/, 1)[0].trim()
  const reviewPrefix = 'AI_REVIEW_PROGRESS'
  if (firstLine === reviewPrefix || firstLine.startsWith(`${reviewPrefix} `)) {
    try {
      const progress: unknown = JSON.parse(firstLine.slice(reviewPrefix.length))
      if (
        progress &&
        typeof progress === 'object' &&
        'validatedBatches' in progress &&
        'totalBatches' in progress &&
        typeof progress.validatedBatches === 'number' &&
        typeof progress.totalBatches === 'number' &&
        Number.isInteger(progress.validatedBatches) &&
        Number.isInteger(progress.totalBatches) &&
        progress.validatedBatches >= 0 &&
        progress.totalBatches > 0 &&
        progress.validatedBatches <= progress.totalBatches
      ) {
        return `AI 复核已完成 ${progress.validatedBatches} / ${progress.totalBatches} 批`
      }
    } catch {
      // 任务进度可能只返回事件名称。
    }
    return '正在复核候选条目'
  }

  return firstLine.length > 120 ? `${firstLine.slice(0, 120)}…` : firstLine
}

export function groupTaskActivity(updates: ExecutionEntry[]) {
  const blocks: TaskActivityBlock[] = []
  for (const update of updates) {
    const { id, message, detail } = update
    const previous = blocks.at(-1)
    if (detail?.kind === 'fileOperation') {
      blocks.push({ kind: 'fileOperation', id, detail })
      continue
    }
    if (detail?.kind === 'command' || detail?.kind === 'file') {
      if (previous?.kind === 'actions') previous.entries.push(update)
      else blocks.push({ kind: 'actions', id, entries: [update] })
      continue
    }

    const text = detail?.kind === 'narration' ? detail.text.trim() : summarizeTaskActivity(message)
    if (text && (previous?.kind !== 'narration' || previous.text !== text)) {
      blocks.push({ kind: 'narration', id, text, date: update.date })
    }
  }
  return blocks
}

export function appendTaskActivity(
  updates: TaskActivityUpdate[] | undefined,
  update: TaskActivityUpdate
) {
  const previous = updates?.at(-1)
  if (previous && update.id <= previous.id) return updates
  if (
    previous?.message === update.message &&
    previous.progress === update.progress &&
    !previous.detail &&
    !update.detail
  )
    return updates
  return [...(updates ?? []).slice(-19), update]
}
