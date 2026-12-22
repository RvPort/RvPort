import { useQuery } from '@tanstack/react-query'
import { Spin } from 'antd'

import { getComparison, getTestComparison, histories } from '@/api/project/run-history'

import { runHistoryKeys } from '../runHistoryKeys'
import { differenceText, inProgress, statusText } from '../utils/runStatus'
import ArtifactDownload from './ArtifactDownload'
import { CancelRun, HistoryButton, Retry, RunHistory } from './RunHistory'
import TaskLogLink from './TaskLogLink'

export function Differences({ kind, id }: { kind: 'rechecks' | 'report-comparisons'; id: string }) {
  return (
    <RunHistory source={histories.differences(kind, id)} empty="未发现差异">
      {(item) => (
        <>
          <strong>
            {differenceText(item.diffStatus)} · {item.title}
          </strong>
          <small>
            {item.locationLabel} {item.matchReason}
          </small>
          {item.recommendation}
        </>
      )}
    </RunHistory>
  )
}
export function ComparisonResult({ id, projectId }: { id: string; projectId: string }) {
  const q = useQuery({
    queryKey: runHistoryKeys.detail('report', id),
    queryFn: ({ signal }) => getComparison(id, signal),
    refetchInterval: (q) => (inProgress(q.state.data?.status ?? '') ? 3000 : false)
  })
  if (q.isError) return <Retry retry={q.refetch} />
  const run = q.data
  if (!run) return <Spin />
  return (
    <>
      <p>
        {run.basis === 'CONFIRMED_FIX_LIST' ? '已确认的修复清单' : '报告内容'} ·{' '}
        {run.baseReport?.id.slice(0, 8)} → {run.targetReport?.id.slice(0, 8)}
        {run.baseConfirmationId && run.targetConfirmationId && (
          <>
            {' '}
            · 清单 {run.baseConfirmationId.slice(0, 8)} → {run.targetConfirmationId.slice(0, 8)}
          </>
        )}
      </p>
      <p>
        {statusText(run.status)} · {run.errorMessage}{' '}
        <TaskLogLink projectId={projectId} taskId={run.taskId} />
      </p>
      {run.status === 'SUCCEEDED' && <Differences kind="report-comparisons" id={id} />}
    </>
  )
}
export function TestFindings({ id, refresh }: { id: string; refresh: () => void }) {
  return (
    <HistoryButton title="比对详情">
      <TestResult id={id} refresh={refresh} />
    </HistoryButton>
  )
}
function TestResult({ id, refresh }: { id: string; refresh: () => void }) {
  const q = useQuery({
    queryKey: runHistoryKeys.detail('test', id),
    queryFn: ({ signal }) => getTestComparison(id, signal),
    refetchOnMount: 'always',
    refetchInterval: (q) => (inProgress(q.state.data?.status ?? '') ? 3000 : false)
  })
  if (q.isError) return <Retry retry={q.refetch} />
  const run = q.data
  if (!run) return <Spin />
  return (
    <>
      <strong>
        {statusText(run.status)} · {run.overallStatus ?? run.unavailableMessage ?? run.errorMessage}
      </strong>
      <p>
        {run.summary} {run.recommendation}
      </p>
      {run.inputTruncated && <p>比对输入已截断，结论仅覆盖已读取内容。</p>}
      {run.taskId && <TaskLogLink projectId={run.projectId} taskId={run.taskId} />}{' '}
      {run.agentOutputArtifactId && (
        <ArtifactDownload
          href={'/api/test-comparisons/' + encodeURIComponent(id) + '/agent-output'}
        >
          下载 Agent 原始输出
        </ArtifactDownload>
      )}
      {inProgress(run.status) && run.taskId && (
        <CancelRun
          kind="test-comparisons"
          id={id}
          refresh={() => {
            void q.refetch()
            refresh()
          }}
        />
      )}
      {!inProgress(run.status) && (
        <RunHistory source={histories.findings(id)} empty="暂无差异项">
          {(item) => (
            <>
              <strong>
                {item.title} · {item.severity}
              </strong>
              {item.description}
              <div>源端 · {item.sourceSummary || '—'}</div>
              <div>目标端 · {item.targetSummary || '—'}</div>
              {item.recommendation}
            </>
          )}
        </RunHistory>
      )}
    </>
  )
}
