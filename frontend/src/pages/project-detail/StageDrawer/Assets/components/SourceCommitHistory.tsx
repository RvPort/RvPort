import { useState } from 'react'
import { useInfiniteQuery, useQueryClient } from '@tanstack/react-query'
import { Button } from 'antd'

import { listSourceCommits } from '@/api/project/source-workspace'
import ContentState from '@/components/ContentState'
import type { SourceCommit, SourceWorkspace } from '@/types/project/source-workspace'
import { formatDateTime } from '@/utils/display'

import { sourceWorkspaceQueryKeys } from '../../../sourceWorkspaceQueryKeys'
import { SourceCommitChanges } from './SourceCommitChanges'
import { presentSourceCommit } from './sourceCommitPresentation'

import styles from '../workspace.module.scss'

export function CommitSummary({
  commit,
  baseline,
  head,
  pending
}: {
  commit: SourceCommit
  baseline: boolean
  head: boolean
  pending: boolean
}) {
  const { title, source } = presentSourceCommit(commit)
  return (
    <>
      <span className={styles.rowTitle}>
        <strong>v{commit.sequence}</strong> {title}
      </span>
      <span className={styles.badges}>
        {baseline ? <span data-role="baseline">当前基线</span> : null}
        {head ? <span>最新提交</span> : null}
        {pending ? <span data-role="pending">待确认</span> : null}
        {commit.isInitial ? <span>初始提交</span> : null}
      </span>
      <span className={styles.meta}>
        {source} <code>{commit.commit.slice(0, 7)}</code>
        <time dateTime={commit.createdAt}>{formatDateTime(commit.createdAt)}</time>
      </span>
    </>
  )
}

export function SourceCommitHistory({
  projectId,
  workspace,
  visible
}: {
  projectId: string
  workspace: SourceWorkspace
  visible: boolean
}) {
  const [selection, select] = useState<SourceCommit>()
  const queryClient = useQueryClient()
  const queryKey = sourceWorkspaceQueryKeys.commits(
    projectId,
    workspace.headCommit,
    workspace.baselineCommit
  )
  const history = useInfiniteQuery({
    queryKey,
    queryFn: ({ pageParam, signal }) => listSourceCommits(projectId, pageParam, signal),
    enabled: visible && Boolean(workspace.headCommit),
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor ?? undefined
  })
  const commits = history.data?.pages.flatMap((page) => page.items) ?? []
  const selected =
    commits.find((commit) => commit.commit === selection?.commit) ?? selection ?? commits[0]
  const details = selected && presentSourceCommit(selected)
  const parent = selected?.parentCommit
    ? commits.find((commit) => commit.commit === selected.parentCommit)
    : undefined
  const headSequence = history.data?.pages[0]?.snapshotSequence
  const pendingSequence =
    headSequence === undefined ? Infinity : headSequence - workspace.pendingCommitCount
  const retry = () =>
    history.isFetchNextPageError
      ? queryClient.resetQueries({ queryKey, exact: true })
      : history.refetch()

  return (
    <div className={styles.historyLayout} hidden={!visible}>
      <section aria-label="版本历史" className={styles.historyPane}>
        <h3 className={styles.sectionTitle}>版本历史</h3>
        {history.isPending && visible ? (
          <ContentState kind="loading" description="正在读取提交历史" />
        ) : null}
        {history.isError ? (
          <ContentState kind="error" description="提交历史读取失败">
            <Button onClick={() => void retry()}>重新加载历史</Button>
          </ContentState>
        ) : null}
        {history.isSuccess && commits.length === 0 ? (
          <ContentState description="暂无已登记的源码提交" />
        ) : null}
        <ol className={styles.timeline}>
          {commits.map((commit) => {
            const baseline = commit.commit === workspace.baselineCommit
            const head = commit.commit === workspace.headCommit
            return (
              <li key={commit.commit} className={styles.timelineItem} data-baseline={baseline}>
                <button
                  aria-pressed={selected?.commit === commit.commit}
                  className={styles.commitButton}
                  type="button"
                  onClick={() => select(commit)}
                >
                  <CommitSummary
                    commit={commit}
                    baseline={baseline}
                    head={head}
                    pending={commit.sequence > pendingSequence}
                  />
                </button>
              </li>
            )
          })}
        </ol>
        {history.hasNextPage && !history.isFetchNextPageError ? (
          <Button loading={history.isFetchingNextPage} onClick={() => void history.fetchNextPage()}>
            加载更早提交
          </Button>
        ) : null}
      </section>
      {selected && details ? (
        <section aria-label="版本详情" className={styles.detail}>
          <h3 className={styles.detailTitle}>
            <strong>v{selected.sequence}</strong> {details.title}
          </h3>
          <p className={styles.meta}>
            {details.source}
            <code>{selected.commit}</code>
            <time dateTime={selected.createdAt}>{formatDateTime(selected.createdAt)}</time>
          </p>
          <SourceCommitChanges
            key={selected.commit}
            projectId={projectId}
            commit={selected}
            parentSequence={parent?.sequence}
            visible={visible}
          />
        </section>
      ) : null}
    </div>
  )
}
