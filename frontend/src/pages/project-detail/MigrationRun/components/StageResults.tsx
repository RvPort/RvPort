import { type ReactNode, useLayoutEffect, useMemo, useRef, useState } from 'react'
import {
  CheckCircleOutlined,
  CloseCircleOutlined,
  DownloadOutlined,
  DownOutlined,
  LoadingOutlined
} from '@ant-design/icons'
import { Alert, Button, Dropdown } from 'antd'

import type { AiMigrationOptimization, AiMigrationVerification } from '@/types/project/ai-migration'
import { formatDateTime } from '@/utils/display'

import ArtifactDownload from '../../components/ArtifactDownload'
import RunElapsed from '../../components/RunElapsed'
import TaskLogLink from '../../components/TaskLogLink'
import { rememberReadingPosition } from '../../utils/readingPosition'
import { parseMigrationPatch, summarizeMigrationPatch } from '../patch'
import { isActiveMigration } from '../runs'
import ResultChangeCard from './ResultChangeCard'
import { StageActivity } from './RunActivity'
import { StageReviewContext } from './stageReview'

import styles from '../index.module.scss'
import results from './Results.module.scss'

type StageRecord = AiMigrationVerification | AiMigrationOptimization
type StageName = 'AI 构建验证' | 'AI 性能优化'

export function StageHistoryEntry({
  name,
  record,
  label,
  children
}: {
  name: StageName
  record: StageRecord
  label: string
  children: ReactNode
}) {
  const [visited, setVisited] = useState(false)
  const [expanded, setExpanded] = useState(false)
  return (
    <details
      onToggle={(event) => {
        if (event.currentTarget.open) setVisited(true)
      }}
    >
      <summary>
        {label} · {formatDateTime(record.createdAt)} ·{' '}
        <code title={record.id}>{record.id.slice(0, 8)}</code>
        {record.taskId && (
          <>
            {' '}
            · <TaskLogLink projectId={record.projectId} taskId={record.taskId} label="查看日志" />
          </>
        )}
      </summary>
      {visited && children}
      {record.taskId && (
        <details onToggle={(event) => setExpanded(event.currentTarget.open)}>
          <summary>执行记录</summary>
          {expanded && <StageActivity name={name} record={record} />}
        </details>
      )}
    </details>
  )
}

export default function StageResults({
  name,
  label,
  record,
  downloads,
  actions,
  activeActions,
  launchNotice,
  onEdit,
  onRefresh,
  children,
  patch,
  review,
  history,
  passed,
  failed,
  stats
}: {
  name: StageName
  label: string
  record: StageRecord
  passed?: boolean
  failed?: boolean
  stats?: string
  downloads: { label: string; href: string }[]
  actions?: ReactNode
  activeActions?: ReactNode
  launchNotice?: ReactNode
  onRefresh: () => void
  onEdit?: () => void
  children?: ReactNode
  patch?: string
  review?: (path?: string) => ReactNode
  history?: ReactNode
}) {
  const active = isActiveMigration(record.status)
  // 运行中订阅，结束后继续收尾。直接打开已完成的结果时，选中记录才加载回放。
  const [activityMounted, setActivityMounted] = useState(active)
  const [selection, setSelection] = useState<'summary' | 'changes' | 'record'>()
  const [reviewing, setReviewing] = useState<{ path?: string }>()
  const restore = useRef<() => void>(undefined)
  const back = useRef<HTMLButtonElement>(null)
  const parsed = useMemo(() => parseMigrationPatch(patch ?? ''), [patch])
  const summary = useMemo(() => summarizeMigrationPatch(parsed, false), [parsed])
  const changes = summary.files.length > 0
  const tab =
    selection === 'record' && record.taskId
      ? 'record'
      : changes && selection === 'changes'
        ? 'changes'
        : 'summary'
  const open = (trigger: HTMLElement, path?: string) => {
    restore.current = rememberReadingPosition(trigger)
    setReviewing({ path })
  }
  useLayoutEffect(() => {
    if (reviewing) back.current?.focus()
    else {
      restore.current?.()
      restore.current = undefined
    }
  }, [reviewing])
  const publication = record.summary?.sourcePublication
  const reviewingNow = Boolean(reviewing && review)
  return (
    <div className={styles.stageContent} data-stage-review={reviewingNow || undefined}>
      {active ? (
        <header className={styles.overview} data-active>
          <div className={styles.statusLine}>
            <h3 aria-live="polite" data-status="processing">
              <LoadingOutlined aria-hidden />
              {label}
            </h3>
            <RunElapsed startedAt={record.startedAt} active />
          </div>
          {activeActions}
        </header>
      ) : (
        <div className={results.panels} hidden={reviewingNow}>
          <header className={styles.overview}>
            <div className={styles.statusLine}>
              <h3
                aria-live="polite"
                data-status={passed ? 'success' : failed ? 'error' : undefined}
              >
                {passed ? (
                  <CheckCircleOutlined aria-hidden />
                ) : failed ? (
                  <CloseCircleOutlined aria-hidden />
                ) : null}
                {label}
              </h3>
              {stats ? (
                <span title={formatDateTime(record.finishedAt ?? record.createdAt)}>{stats}</span>
              ) : (
                <span>
                  {record.finishedAt ? (failed ? '结束于' : '完成于') : '发起于'}{' '}
                  {formatDateTime(record.finishedAt ?? record.createdAt)}
                </span>
              )}
            </div>
            <div className={styles.verifyHeader}>
              {record && onEdit && <Button onClick={onEdit}>编辑修复结果</Button>}
              {downloads.length > 0 && (
                <Dropdown
                  trigger={['click']}
                  menu={{
                    items: downloads.map(({ label, href }) => ({
                      key: href,
                      label: <ArtifactDownload href={href}>{label}</ArtifactDownload>
                    }))
                  }}
                >
                  <Button icon={<DownloadOutlined aria-hidden />}>
                    下载产物 <DownOutlined aria-hidden />
                  </Button>
                </Dropdown>
              )}
              {actions}
            </div>
          </header>
          {launchNotice}
          {publication?.status === 'PUBLISHED' && (
            <p className={styles.verifyStats} role="status">
              已发布到项目源码 {publication.projectCommit?.slice(0, 8)}，请在源码管理确认分析基线。
              <a href={`/projects/${record.projectId}/workflow/assets`}>前往源码管理</a>
            </p>
          )}
          {publication?.status === 'FAST_FORWARD_BLOCKED' && (
            <Alert
              type="warning"
              title="项目源码已前进，改动未自动发布，请在源码管理核对最新版本。"
            />
          )}
          {(publication?.status === 'PUBLISH_FAILED' ||
            publication?.status === 'WORKSPACE_UNAVAILABLE') && (
            <Alert
              type="warning"
              title={publication.reason || '未能自动发布改动，请在源码管理核对。'}
            />
          )}
          {record?.summary?.failureReason && (
            <p role="alert" className={styles.verifyFailure}>
              {record.summary.failureReason}
            </p>
          )}
          {record && (
            <nav className={results.tabs} aria-label={name + '成果'}>
              <button
                type="button"
                aria-pressed={tab === 'summary'}
                onClick={() => setSelection('summary')}
              >
                {name === 'AI 构建验证' ? '验证结论' : '优化结论'}
              </button>
              {changes && (
                <button
                  type="button"
                  aria-pressed={tab === 'changes'}
                  onClick={() => setSelection('changes')}
                >
                  代码变更 <span>{summary.files.length}</span>
                </button>
              )}
              {record.taskId && (
                <>
                  <button
                    type="button"
                    aria-pressed={tab === 'record'}
                    onClick={() => {
                      setActivityMounted(true)
                      setSelection('record')
                    }}
                  >
                    执行记录
                  </button>
                </>
              )}
            </nav>
          )}
          {changes && (
            <div className={results.scrollBody} hidden={tab !== 'changes'}>
              <ResultChangeCard patch={summary} lines={parsed.files} onReview={open} />
            </div>
          )}
          <div
            hidden={tab !== 'summary'}
            className={`${styles.stageSummary} ${results.scrollBody}`}
          >
            <StageReviewContext.Provider
              value={changes && review ? { files: parsed.files, open } : undefined}
            >
              {children}
            </StageReviewContext.Provider>
            {history}
          </div>
        </div>
      )}
      {active && !record.taskId && <p role="status">正在等待任务输出…</p>}
      {record.taskId && (active || activityMounted) && (
        <StageActivity
          name={name}
          record={record}
          hidden={reviewingNow || (!active && tab !== 'record')}
          onRefresh={onRefresh}
        />
      )}
      {reviewingNow && review && (
        <>
          <Button
            ref={back}
            className={styles.returnReview}
            onClick={() => setReviewing(undefined)}
          >
            退出审阅
          </Button>
          {review(reviewing?.path)}
        </>
      )}
    </div>
  )
}
