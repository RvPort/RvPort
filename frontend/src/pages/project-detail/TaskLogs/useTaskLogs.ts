import { useState } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'

import { getCombinedTaskLog, getProjectTask } from '@/api/project/build-validation'
import { getProject } from '@/api/project/projects'
import type { BackendTask } from '@/api/project/shared'
import type { ProjectTaskLogContentType } from '@/types/project/task-log'

import { projectQueryKeys as keys } from '../queryKeys'
import { useTaskLogStream } from '../StageDrawer/hooks/useTaskLogStream'
import { composeTaskLogContent } from '../StageDrawer/utils/taskLog'
import { isTerminalTaskLogStatus } from '../StageDrawer/utils/taskLogStream'
import { matchLines, pageSize, readPage, searchHistory } from './logPages'

export function useLogTask(projectId: string, taskId: string) {
  const task = useQuery({
    queryKey: keys.logTask(projectId, taskId),
    queryFn: async () => {
      const data = await getProjectTask(taskId, { suppressErrorToast: true })
      if (data.id !== taskId || data.projectId !== projectId)
        throw new Error('任务与当前项目不匹配')
      return data
    },
    retry: false,
    gcTime: 0,
    refetchInterval: (query) =>
      query.state.data && !isTerminalTaskLogStatus(query.state.data.status) ? 10000 : false
  })
  const project = useQuery({
    queryKey: keys.detail(projectId),
    queryFn: () => getProject(projectId),
    enabled: Boolean(task.data),
    retry: false
  })
  return { task, projectName: project.data?.name }
}

export function useLogOutput(task: BackendTask, refresh: () => void) {
  const terminal = isTerminalTaskLogStatus(task.status)
  const [startedLive] = useState(!terminal)
  const stream = useTaskLogStream({
    taskId: task.id,
    enabled: startedLive,
    terminal,
    onCompleted: refresh
  })
  return { stream, historical: terminal || stream.completed }
}

export function usePages(
  taskId: string,
  type: ProjectTaskLogContentType,
  historical: boolean,
  offset: number
) {
  return useInfiniteQuery({
    queryKey: keys.logWindow(taskId, type, offset),
    initialPageParam: offset,
    queryFn: ({ pageParam, signal }) => readPage(taskId, type, pageParam, pageSize, signal),
    getNextPageParam: (page) => (page.hasMore ? page.offset + page.returnedLines : undefined),
    getPreviousPageParam: (page) =>
      page.offset > 0 ? Math.max(0, page.offset - pageSize) : undefined,
    enabled: historical,
    retry: false,
    gcTime: 0,
    refetchOnWindowFocus: false
  })
}
export function useLogWindow(
  task: BackendTask,
  type: ProjectTaskLogContentType,
  historical: boolean,
  live: string,
  keyword: string
) {
  const taskId = task.id
  const merged = historical && type === 'merged'
  const combined = useQuery({
    queryKey: keys.combinedLog(task.projectId, taskId),
    queryFn: ({ signal }) => getCombinedTaskLog(taskId, signal),
    enabled: merged,
    retry: false,
    gcTime: 0
  })
  const history = usePages(taskId, type, historical, 0)
  const pages = history.data?.pages ?? []
  const first = pages[0]
  const last = pages.at(-1)
  const resource = combined.data?.items[0]
  const preview =
    merged &&
    Boolean(first?.logId) &&
    !(
      resource &&
      resource.logType === 'COMBINED' &&
      resource.projectId === task.projectId &&
      resource.taskId === taskId &&
      resource.id === first?.logId
    )
  const text = historical && first ? composeTaskLogContent(pages) : live
  const start =
    last && !preview ? Math.max(1, last.totalLines - last.offset - last.returnedLines + 1) : 1
  const total = first && !preview ? first.totalLines : text ? text.split('\n').length : 0
  const remote = Boolean(first && !preview && first.hasMore)
  const search = useQuery({
    queryKey: keys.logSearch(taskId, type, first?.logId ?? null, keyword),
    queryFn: async ({ signal }) => {
      if (!first) return []
      return searchHistory(taskId, first, keyword, signal)
    },
    enabled: remote && Boolean(keyword),
    retry: false,
    staleTime: Infinity,
    gcTime: 0
  })
  const matches = !keyword ? [] : remote ? (search.data ?? []) : matchLines(text, keyword, start)
  return { history, combined, preview, text, start, total, first, matches, search, remote }
}
