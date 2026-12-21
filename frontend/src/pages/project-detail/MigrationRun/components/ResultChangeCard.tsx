import { useState } from 'react'

import type { PatchLine } from '../patch'
import type { summarizeMigrationPatch } from '../patch'

import styles from './Results.module.scss'

type Summary = ReturnType<typeof summarizeMigrationPatch>

export function LineCounts({ counts }: { counts: { added: number; removed: number } }) {
  return (
    <span className={styles.counts}>
      <span aria-label={`新增 ${counts.added} 行`}>+{counts.added}</span>
      <span aria-label={`删除 ${counts.removed} 行`}>−{counts.removed}</span>
    </span>
  )
}

// 概览保留补丁行号，不为每个文件创建编辑器。完整预览使用专注审阅。
const previewLimit = 80

function PatchPreview({ lines }: { lines: PatchLine[] }) {
  if (!lines.length) return <p>未读取到差异内容。</p>
  return (
    <div className={styles.preview}>
      {lines.slice(0, previewLimit).map(({ kind, text, before, after }, index) => (
        <div key={index} data-kind={kind}>
          <span>{before}</span>
          <span>{after}</span>
          <span>{kind === 'added' ? '+' : kind === 'removed' ? '−' : ''}</span>
          <code>{text}</code>
        </div>
      ))}
    </div>
  )
}

export default function ChangeCard({
  patch,
  lines,
  onReview
}: {
  patch: Summary
  lines: Map<string, PatchLine[]>
  onReview: (trigger: HTMLButtonElement, path?: string) => void
}) {
  const { files, totals } = patch
  const [open, setOpen] = useState(() => {
    const first = files.find(({ path }) => lines.get(path)?.length)
    return new Set(first ? [first.path] : [])
  })
  const anyOpen = files.some(({ path }) => open.has(path))
  const allOpen = files.every(({ path }) => open.has(path))
  return (
    <section aria-label="迁移变更">
      <header className={styles.tools}>
        <strong>{totals ? `${files.length} 个文件有改动` : '补丁预览'}</strong>
        {totals && <LineCounts counts={totals} />}
        <div className={styles.actions}>
          <button
            type="button"
            aria-disabled={allOpen}
            onClick={() => !allOpen && setOpen(new Set(files.map((f) => f.path)))}
          >
            全部展开
          </button>
          <button
            type="button"
            aria-disabled={!anyOpen}
            onClick={() => anyOpen && setOpen(new Set())}
          >
            全部收起
          </button>
          <button
            type="button"
            className={styles.review}
            onClick={(event) => onReview(event.currentTarget)}
          >
            专注审阅
          </button>
        </div>
      </header>
      <ul className={styles.files}>
        {files.map(({ path, counts }) => {
          const expanded = open.has(path)
          const data = lines.get(path) ?? []
          return (
            <li key={path}>
              <div className={styles.row}>
                <button
                  type="button"
                  aria-expanded={expanded}
                  title={path}
                  onClick={() => {
                    const next = new Set(open)
                    if (expanded) next.delete(path)
                    else next.add(path)
                    setOpen(next)
                  }}
                >
                  <code>{path}</code>
                  {counts && <LineCounts counts={counts} />}
                </button>
                <button
                  type="button"
                  aria-label={`审阅 ${path}`}
                  onClick={(event) => onReview(event.currentTarget, path)}
                >
                  审阅
                </button>
              </div>
              {expanded && (
                <>
                  <PatchPreview lines={data} />
                  {data.length > previewLimit && (
                    <button type="button" onClick={(event) => onReview(event.currentTarget, path)}>
                      已显示前 {previewLimit} 行，进入专注审阅
                    </button>
                  )}
                </>
              )}
            </li>
          )
        })}
      </ul>
    </section>
  )
}
