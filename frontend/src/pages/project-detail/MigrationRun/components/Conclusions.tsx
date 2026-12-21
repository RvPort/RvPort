import { useEffect, useRef, useState } from 'react'

import ContentState from '@/components/ContentState'
import type { AiMigrationResultEntry } from '@/types/project/ai-migration'

import { normalizeMigrationPath } from '../patch'

import results from './Results.module.scss'

const PAGE_SIZE = 20
const labels = {
  DONE: '已迁移',
  NO_WORK_NEEDED: '无需迁移',
  PENDING: '未形成结论'
}

function SummaryText({ text }: { text: string }) {
  return text
    .split(/(`[^`\n]+`|\b\w+\.(?:h|hpp|c|cpp)\b|\b\w+\(\)|\b\w*_\w+\b)/g)
    .map((part, index) =>
      index % 2 ? <code key={index}>{part.startsWith('`') ? part.slice(1, -1) : part}</code> : part
    )
}

const groupedLabels = {
  DONE: '全部已迁移',
  NO_WORK_NEEDED: '均无需迁移',
  PENDING: '均未形成结论'
}

export default function Conclusions({
  entries,
  missingCount = 0,
  noChanges = false,
  targetId,
  onReview
}: {
  entries: AiMigrationResultEntry[]
  missingCount?: number
  noChanges?: boolean
  targetId?: string
  onReview?: (trigger: HTMLButtonElement, path?: string, id?: string) => void
}) {
  const [page, setPage] = useState(
    () =>
      1 +
      Math.floor(
        Math.max(
          0,
          entries.findIndex((item) => item.id === targetId)
        ) / PAGE_SIZE
      )
  )
  const selected = useRef<HTMLDetailsElement>(null)
  useEffect(() => {
    if (!selected.current) return
    selected.current.open = true
    selected.current.scrollIntoView?.({ block: 'nearest' })
  }, [targetId])
  const list = useRef<HTMLUListElement>(null)
  const first = entries[0]?.status
  const grouped = !missingCount && first && entries.every((entry) => entry.status === first)
  const outcome = grouped && (
    <span className={results.outcome} data-status={first}>
      {first === 'DONE' && (
        <svg
          aria-hidden="true"
          width="15"
          height="15"
          viewBox="0 0 20 20"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.6"
        >
          <circle cx="10" cy="10" r="8" />
          <path d="m6 10 3 3 5-6" />
        </svg>
      )}
      {entries.length === 1 && first !== 'DONE' ? labels[first] : groupedLabels[first]}
    </span>
  )
  const heading = onReview ? (
    <header className={results.tools}>
      {noChanges && <strong>本次未修改源码</strong>}
      <span>{entries.length} 条结论</span>
      {missingCount > 0 && <span>缺少 {missingCount} 条结论</span>}
      {outcome}
      {entries.length > 0 && (
        <div className={results.actions}>
          <button type="button" onClick={(event) => onReview(event.currentTarget)}>
            专注审阅
          </button>
        </div>
      )}
    </header>
  ) : (
    <h4 className={results.noteTitle}>
      变更说明
      {entries.length > 0 && <small>{entries.length}</small>}
      {outcome}
    </h4>
  )
  if (!entries.length)
    return (
      <>
        {heading}
        <ContentState description={onReview ? '本次没有逐条结论' : '此文件暂无逐条结论'} compact />
      </>
    )
  const pages = Math.ceil(entries.length / PAGE_SIZE)
  const current = Math.min(page, pages)
  function goTo(next: number) {
    setPage(next)
    list.current?.focus({ preventScroll: true })
    list.current?.scrollIntoView?.({ block: 'start' })
  }
  return (
    <>
      {heading}
      <ul
        ref={list}
        tabIndex={-1}
        className={results.notes}
        data-overview={Boolean(onReview) || undefined}
        aria-label="文件结论"
      >
        {entries.slice((current - 1) * PAGE_SIZE, current * PAGE_SIZE).map((entry) => {
          const paths = onReview && [
            ...new Set(entry.files.map(normalizeMigrationPath).filter(Boolean))
          ]
          const prefix = `${entry.status}:`
          const reason = entry.reason?.startsWith(prefix)
            ? entry.reason.slice(prefix.length).trimStart()
            : entry.reason
          const summary = entry.changeSummary || reason
          return (
            <li key={entry.id}>
              <details
                ref={entry.id === targetId ? selected : undefined}
                data-selected={entry.id === targetId || undefined}
              >
                <summary>
                  {!grouped && (
                    <span className={results.outcome} data-status={entry.status}>
                      {labels[entry.status]}
                    </span>
                  )}
                  {summary ? <SummaryText text={summary} /> : '查看结论编号'}
                </summary>
                {entry.changeSummary && reason && reason !== entry.changeSummary && (
                  <p>
                    <SummaryText text={reason} />
                  </p>
                )}
                <div>
                  结论编号 <code>{entry.id}</code>
                </div>
              </details>
              {onReview && paths && (
                <div className={results.paths}>
                  {paths.length ? (
                    paths.map((path) => (
                      <button
                        key={path}
                        type="button"
                        aria-description={summary || entry.id}
                        onClick={(event) => onReview(event.currentTarget, path, entry.id)}
                      >
                        {path}
                      </button>
                    ))
                  ) : (
                    <span>未关联文件</span>
                  )}
                </div>
              )}
            </li>
          )
        })}
      </ul>
      {pages > 1 ? (
        <nav className={results.pages} aria-label="结论分页">
          <button type="button" disabled={current === 1} onClick={() => goTo(current - 1)}>
            上一页
          </button>
          <select
            aria-label="结论页码"
            value={current}
            onChange={(event) => goTo(Number(event.target.value))}
          >
            {Array.from({ length: pages }, (_, i) => (
              <option key={i} value={i + 1}>
                {i + 1} / {pages}
              </option>
            ))}
          </select>
          <button type="button" disabled={current === pages} onClick={() => goTo(current + 1)}>
            下一页
          </button>
        </nav>
      ) : null}
    </>
  )
}
