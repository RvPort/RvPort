import { Fragment, type ReactNode, useState } from 'react'
import { Pagination, Segmented, Tag } from 'antd'

import ContentState from '@/components/ContentState'
import type { AiMigrationResultEntry } from '@/types/project/ai-migration'

import type { ReviewFile } from '../patch'
import ReviewConclusions from './Conclusions'
import PatchView from './PatchView'
import { LineCounts } from './ResultChangeCard'

import styles from '../index.module.scss'

const PAGE_SIZE = 20
const labels = {
  DONE: '已迁移',
  NO_WORK_NEEDED: '无需迁移',
  PENDING: '未形成结论'
}

function Conclusions({ entries, label }: { entries: AiMigrationResultEntry[]; label?: string }) {
  const [page, setPage] = useState(1)
  if (!entries.length) return <ContentState description="此文件暂无逐条结论" compact />
  const current = Math.min(page, Math.ceil(entries.length / PAGE_SIZE))
  return (
    <Fragment>
      <ul className={styles.conclusions} aria-label="文件结论">
        {entries.slice((current - 1) * PAGE_SIZE, current * PAGE_SIZE).map((entry) => {
          const prefix = `${entry.status}:`
          const reason = entry.reason?.startsWith(prefix)
            ? entry.reason.slice(prefix.length).trimStart()
            : entry.reason
          return (
            <li key={entry.id}>
              <div className={styles.conclusionMeta}>
                <Tag>{label ?? labels[entry.status]}</Tag>
                <code title={entry.id}>{entry.id}</code>
              </div>
              {entry.changeSummary ? <p>{entry.changeSummary}</p> : null}
              {reason ? (
                <p className={entry.changeSummary ? styles.muted : undefined}>{reason}</p>
              ) : null}
            </li>
          )
        })}
      </ul>
      {entries.length > PAGE_SIZE ? (
        <Pagination
          className={styles.conclusionPages}
          current={current}
          pageSize={PAGE_SIZE}
          showSizeChanger={false}
          total={entries.length}
          onChange={setPage}
        />
      ) : null}
    </Fragment>
  )
}

export default function FileReview({
  file,
  targetId,
  stageConclusion,
  conclusionLabel,
  counts,
  unlinked,
  showUnlinked,
  onlyConclusions,
  wide,
  resultAvailable,
  diffAvailable,
  filePicker,
  notice
}: {
  counts?: { added: number; removed: number }
  stageConclusion?: boolean
  conclusionLabel?: string
  targetId?: string
  file?: ReviewFile
  unlinked: AiMigrationResultEntry[]
  showUnlinked: boolean
  onlyConclusions: boolean
  wide: boolean
  resultAvailable: boolean
  diffAvailable: boolean
  filePicker?: ReactNode
  notice?: ReactNode
}) {
  const [mode, setMode] = useState<'diff' | 'result'>(targetId ? 'result' : 'diff')
  const [split, setSplit] = useState(false)
  const effectiveMode = showUnlinked || (!diffAvailable && resultAvailable) ? 'result' : mode
  const conclusions = showUnlinked
    ? unlinked
    : stageConclusion
      ? unlinked
      : (file?.conclusions ?? [])
  const hasSelection = Boolean(file || showUnlinked)
  const path = file?.path ?? (showUnlinked ? '未关联文件的结论' : '文件审阅')
  const hasDiff = Boolean(file?.diff?.length)
  return (
    <div className={styles.fileReview}>
      <header className={styles.reviewToolbar}>
        <div className={styles.reviewFile} data-conclusions={onlyConclusions || undefined}>
          {onlyConclusions ? (
            <div className={styles.conclusionTitle}>
              <strong>逐条结论</strong>
              <span>{conclusions.length} 条</span>
            </div>
          ) : (
            <strong className={styles.filePath} title={file?.path}>
              {path}
            </strong>
          )}
        </div>
        <div className={styles.reviewActions}>
          {hasDiff && counts && <LineCounts counts={counts} />}
          {hasSelection && diffAvailable && !showUnlinked ? (
            <div className={styles.reviewModes} role="group" aria-label="文件审阅内容">
              <button
                type="button"
                aria-pressed={effectiveMode === 'diff'}
                onClick={() => setMode('diff')}
              >
                代码差异
              </button>
              {(!stageConclusion || conclusions.length > 0) && (
                <button
                  type="button"
                  aria-pressed={effectiveMode === 'result'}
                  onClick={() => setMode('result')}
                >
                  逐条结论{conclusions.length ? `（${conclusions.length}）` : ''}
                </button>
              )}
            </div>
          ) : null}
          {wide && effectiveMode === 'diff' && hasDiff ? (
            <Segmented
              aria-label="差异布局"
              size="small"
              options={[
                { label: '单列', value: 'unified' },
                { label: '并排', value: 'split' }
              ]}
              value={split ? 'split' : 'unified'}
              onChange={(value) => setSplit(value === 'split')}
            />
          ) : null}
          {filePicker}
        </div>
      </header>
      {notice}
      {hasSelection ? (
        effectiveMode === 'result' ? (
          <div className={styles.conclusionScroll}>
            <>
              {targetId ? (
                <ReviewConclusions key={targetId} entries={conclusions} targetId={targetId} />
              ) : (
                <Conclusions
                  key={file?.path ?? 'unlinked'}
                  entries={conclusions}
                  label={conclusionLabel}
                />
              )}
            </>
          </div>
        ) : file?.diff?.length ? (
          <PatchView key={file.path} path={file.path} lines={file.diff} split={wide && split} />
        ) : (
          <ContentState description="此文件暂无代码差异" compact />
        )
      ) : null}
    </div>
  )
}
