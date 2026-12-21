import { getProjectTaskLogContent } from '@/api/project/build-validation'
import type { ProjectTaskLogContent, ProjectTaskLogContentType } from '@/types/project/task-log'

export const pageSize = 100
const searchBatch = 1000
export const maxMatches = 10000

export async function readPage(
  taskId: string,
  type: ProjectTaskLogContentType,
  offset: number,
  lines: number,
  signal: AbortSignal
) {
  const response = await getProjectTaskLogContent(
    taskId,
    { type, offset, lines },
    { signal, suppressErrorToast: true }
  )
  const page = response.logs[type]
  if (
    !page ||
    page.offset !== offset ||
    page.type !== type ||
    (page.hasMore && !page.returnedLines)
  )
    throw new Error('日志分页无效')
  return page
}

export function matchLines(text: string, term: string, firstLine = 1) {
  const matches: number[] = []
  const lines = text.split('\n')
  const keyword = term.toLowerCase()
  for (let i = lines.length - 1; i >= 0 && matches.length < maxMatches; i--) {
    if (lines[i].toLowerCase().includes(keyword)) matches.push(firstLine + i)
  }
  return matches
}

// 按需向前检索，跨页只保存命中行号，避免把全量日志交给编辑器。
export async function searchHistory(
  taskId: string,
  tail: ProjectTaskLogContent,
  term: string,
  signal: AbortSignal
) {
  let page = tail
  const matches: number[] = []
  while (true) {
    signal.throwIfAborted()
    const start = page.totalLines - page.offset - page.returnedLines + 1
    matches.push(...matchLines(page.content, term, start))
    if (!page.hasMore || matches.length >= maxMatches) return matches.slice(0, maxMatches)
    page = await readPage(taskId, tail.type, page.offset + page.returnedLines, searchBatch, signal)
    if (page.logId !== tail.logId || page.totalLines !== tail.totalLines)
      throw new Error('检索过程中日志已更新')
  }
}
