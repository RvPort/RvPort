import { type ReactNode, useEffect, useMemo, useRef, useState } from 'react'

import { getProjectTaskLogDownloadUrl } from '@/api/project/build-validation'
import type { BackendTask } from '@/api/project/shared'
import MonacoEditor from '@/components/MonacoEditor'
import type { ProjectTaskLogContentType } from '@/types/project/task-log'

import type { TaskLogStreamResult } from '../StageDrawer/hooks/useTaskLogStream'
import { composeTaskLogContent } from '../StageDrawer/utils/taskLog'
import { displayLine, formatLog } from './formatLog'
import LogHeader from './LogHeader'
import LogIcon from './LogIcon'
import { maxMatches, pageSize } from './logPages'
import { useLogWindow, usePages } from './useTaskLogs'

import styles from './index.module.scss'

type Props = {
  task: BackendTask
  type: ProjectTaskLogContentType
  historical: boolean
  stream: TaskLogStreamResult
  children: (preview: boolean) => ReactNode
  projectName?: string
  taskError: boolean
  onRefresh: () => void
  onWrap: () => void
  formatted?: boolean
  onFormat: () => void
  wrap: boolean
  initialLine: number
}

export default function LogReader({
  task,
  type,
  historical,
  stream,
  formatted,
  onFormat,
  wrap,
  initialLine,
  children,
  projectName,
  taskError,
  onRefresh,
  onWrap
}: Props) {
  const [input, setInput] = useState('')
  const [keyword, setKeyword] = useState('')
  const [match, setMatch] = useState(0)
  const [line, setLine] = useState(
    historical && Number.isSafeInteger(initialLine) && initialLine > 0 ? initialLine : 0
  )
  const [target, setTarget] = useState(line ? String(line) : '')
  const searchRef = useRef<HTMLInputElement>(null)
  const jumpRef = useRef<HTMLInputElement>(null)
  useEffect(() => {
    function shortcut(event: KeyboardEvent) {
      if (!(event.metaKey || event.ctrlKey) || event.altKey || event.shiftKey || event.isComposing)
        return
      const key = event.key.toLowerCase()
      const field = key === 'f' ? searchRef.current : key === 'g' ? jumpRef.current : null
      if (!field) return
      event.preventDefault()
      event.stopPropagation()
      field.focus()
      field.select()
    }
    window.addEventListener('keydown', shortcut, true)
    return () => window.removeEventListener('keydown', shortcut, true)
  }, [])
  const live = stream.buffers[type]
  const { history, combined, preview, text, start, total, first, matches, search, remote } =
    useLogWindow(task, type, historical, live, keyword)
  const selected = keyword ? (matches[match] ?? matches[0]) : line
  const valid = Boolean(selected && selected <= total)
  const offset =
    valid && selected < start ? Math.floor((total - selected) / pageSize) * pageSize : 0
  const focused = usePages(task.id, type, offset > 0, offset || -1)
  const reader = offset ? focused : history
  const pages = reader.data?.pages
  const last = pages?.at(-1)
  const from = offset && last ? total - last.offset - last.returnedLines + 1 : start
  const content = offset ? composeTaskLogContent(pages ?? []) : text
  const view = useMemo(
    () => (formatted ? formatLog(content, from) : undefined),
    [formatted, content, from]
  )
  const highlight = valid
    ? view
      ? displayLine(view, selected, keyword)
      : selected - from + 1
    : undefined
  const loading = historical && (reader.isPending || (type === 'merged' && combined.isPending))
  const failed = historical && reader.isError
  const truncated = !historical && stream.truncated
  const checking = remote && search.isFetching
  const move = (delta: number) => setMatch((i) => (i + delta + matches.length) % matches.length)
  return (
    <>
      <LogHeader
        task={task}
        projectName={projectName}
        type={type}
        line={historical && !preview && valid ? selected : undefined}
      />
      {taskError && (
        <div role="alert">
          任务状态刷新失败。<button onClick={onRefresh}>重试</button>
        </div>
      )}
      <div className={styles.reader}>
        <div className={styles.toolbar}>
          {children(preview && !combined.isPending)}
          <small>{preview ? '预览' : historical ? '完整日志' : '实时输出'}</small>
          <form
            className={styles.search}
            onSubmit={(e) => {
              e.preventDefault()
              if (keyword && keyword === input.trim() && matches.length) move(1)
              else {
                setKeyword(input.trim())
                setMatch(0)
                setLine(0)
                setTarget('')
              }
            }}
          >
            <div className={styles.field}>
              <button aria-label="搜索" title="搜索" disabled={!input.trim()}>
                <LogIcon name="search" />
              </button>
              <input
                ref={searchRef}
                aria-keyshortcuts="Control+f Meta+f"
                type="search"
                aria-label="搜索日志"
                placeholder={preview ? '搜索预览' : historical ? '搜索全部日志' : '搜索实时输出'}
                value={input}
                onChange={(e) => {
                  setInput(e.target.value)
                  setKeyword('')
                  setMatch(0)
                }}
              />
            </div>
            {keyword && (
              <>
                <span role="status">
                  {checking
                    ? '检索中…'
                    : search.isError
                      ? '检索失败'
                      : matches.length
                        ? `${Math.min(match + 1, matches.length)} / ${matches.length}`
                        : '未找到'}
                </span>
                {search.isError ? (
                  <button type="button" onClick={() => void search.refetch()}>
                    重试搜索
                  </button>
                ) : (
                  matches.length > 0 && (
                    <>
                      <button type="button" aria-label="上一条匹配" onClick={() => move(-1)}>
                        ↑
                      </button>
                      <button type="button" aria-label="下一条匹配" onClick={() => move(1)}>
                        ↓
                      </button>
                    </>
                  )
                )}
              </>
            )}
          </form>
          <div className={styles.actions}>
            {formatted !== undefined && (
              <button
                type="button"
                className={styles.format}
                title={formatted ? '关闭格式化，查看原始日志' : '格式化 JSON 日志'}
                aria-pressed={formatted}
                onClick={onFormat}
              >
                格式化
              </button>
            )}
            <button aria-label="自动换行" title="自动换行" aria-pressed={wrap} onClick={onWrap}>
              <LogIcon name="wrap" />
            </button>
            <button aria-label="刷新" title="刷新" onClick={onRefresh}>
              <LogIcon name="reload" />
            </button>
            {historical && first?.logId && !preview && (
              <a
                aria-label="下载日志"
                title="下载日志"
                href={getProjectTaskLogDownloadUrl(task.id, first.logId)}
                download
              >
                <LogIcon name="download" />
              </a>
            )}
          </div>
        </div>
        {preview && !loading && (
          <p className={styles.notice}>
            {combined.isError
              ? '无法核对合并日志，当前仅作预览。'
              : '合并输出为两路日志的末尾预览。'}
            请切换至标准输出或标准错误，搜索和下载各自的完整日志。
          </p>
        )}
        {matches.length === maxMatches && (
          <p role="status">仅展示最近 {maxMatches} 条匹配，请缩小搜索范围。</p>
        )}
        {truncated && <p role="status">早期实时日志已省略，任务结束后可检索完整日志。</p>}
        {!historical && stream.error && (
          <p role="alert">
            实时日志连接失败。<button onClick={stream.retry}>重试</button>
          </p>
        )}
        {failed && (
          <p role="alert">
            日志加载失败。{!offset && live && !first ? '已保留最后收到的实时内容。' : ''}
            <button
              onClick={() =>
                void (reader.isFetchNextPageError
                  ? reader.fetchNextPage()
                  : reader.isFetchPreviousPageError
                    ? reader.fetchPreviousPage()
                    : reader.refetch())
              }
            >
              重试
            </button>
          </p>
        )}
        {line > total && first && !loading && <p role="alert">指定行号超出当前日志范围。</p>}
        <div className={styles.body}>
          {loading ? (
            <p role="status">正在读取日志…</p>
          ) : content.trim() || reader.hasNextPage ? (
            <MonacoEditor
              className={styles.editor}
              key={String(offset) + ':' + String(valid)}
              ariaLabel="任务日志正文"
              language={view ? 'rvport-log-json' : 'rvport-log'}
              value={view?.text ?? content}
              lineNumbers={view?.numbers}
              readOnly
              lineNumberOffset={from}
              totalLines={total}
              wordWrap={wrap ? 'on' : 'off'}
              hasEarlierContent={historical && reader.hasNextPage}
              isFetchingEarlierContent={reader.isFetchingNextPage}
              onLoadEarlierContent={() => reader.fetchNextPage()}
              highlightedLineNumbers={highlight ? [highlight] : undefined}
              revealLineNumber={highlight}
              scrollToBottomOnValueChange={valid ? false : 'follow'}
            />
          ) : failed || (!historical && stream.error) ? null : (
            <p role="status">{historical ? '此通道暂无日志。' : '正在等待日志输出…'}</p>
          )}
        </div>
        <footer className={styles.footer}>
          <span>
            {historical
              ? preview
                ? '合并预览'
                : first
                  ? (view ? '原始日志共 ' : '共 ') + total + ' 行'
                  : ''
              : stream.connectionStatus === 'reconnecting'
                ? '正在重连…'
                : stream.connectionStatus === 'connecting'
                  ? '正在连接…'
                  : '实时更新'}
          </span>
          {valid && <span>第 {selected} 行</span>}
          {reader.hasNextPage && (
            <button disabled={reader.isFetching} onClick={() => void reader.fetchNextPage()}>
              加载更早日志
            </button>
          )}
          {reader.hasPreviousPage && (
            <button disabled={reader.isFetching} onClick={() => void reader.fetchPreviousPage()}>
              加载后续日志
            </button>
          )}
          {valid && (
            <button
              onClick={() => {
                setKeyword('')
                setInput('')
                setLine(0)
                setTarget('')
              }}
            >
              回到最新
            </button>
          )}
          <form
            className={styles.jump}
            onSubmit={(e) => {
              e.preventDefault()
              setLine(Number(target))
              setKeyword('')
              setInput('')
            }}
          >
            <input
              ref={jumpRef}
              aria-keyshortcuts="Control+g Meta+g"
              aria-label="跳转行号"
              placeholder="行号"
              type="number"
              min={1}
              max={total || 1}
              value={target}
              onChange={(e) => setTarget(e.target.value)}
            />
            <button disabled={!target || !total}>跳转</button>
          </form>
        </footer>
      </div>
    </>
  )
}
