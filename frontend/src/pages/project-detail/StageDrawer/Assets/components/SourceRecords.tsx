import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Button, Flex, Spin } from 'antd'

import { getRecheck, histories, recheck } from '@/api/project/run-history'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import { formatDateTime } from '@/utils/display'

import { Differences } from '../../../components/ComparisonResults'
import { CancelRun, HistoryButton, Retry, RunHistory } from '../../../components/RunHistory'
import TaskLogLink from '../../../components/TaskLogLink'
import { runHistoryKeys } from '../../../runHistoryKeys'
import { inProgress, statusText } from '../../../utils/runStatus'
function LatestRecheck({ projectId }: { projectId: string }) {
  const q = useQuery({
    queryKey: runHistoryKeys.detail('recheck', projectId),
    queryFn: ({ signal }) => getRecheck(projectId, signal),
    refetchOnMount: 'always',
    refetchInterval: (q) => (q.state.data?.status === 'RUNNING' ? 3000 : false)
  })
  const start = useSessionMutation({
    sessionKey: projectId,
    active: true,
    mutationFn: () => recheck(projectId),
    onSettled: () => {
      void q.refetch()
    }
  })
  if (q.isError) return <Retry retry={q.refetch} />
  if (!q.data) return <Spin />
  const { previousRevision: prev, currentRevision: current, status, recheckRun: run } = q.data
  if (!prev) return <p>暂无可比较的上一源码版本。</p>
  return (
    <>
      <p>
        上一版本 {prev.versionLabel || prev.id.slice(0, 8)} → 当前版本{' '}
        {current.versionLabel || current.id.slice(0, 8)} ·{' '}
        {status === 'NOT_STARTED' ? '未复检' : statusText(status)}
      </p>
      <p>复检比较两版已确认的修复清单。两侧都需要有有效确认记录。</p>
      {(status === 'NOT_STARTED' || status === 'FAILED') && (
        <Button disabled={q.isFetching} loading={start.isPending} onClick={() => start.mutate()}>
          发起复检
        </Button>
      )}{' '}
      {run?.taskId && <TaskLogLink taskId={run.taskId} projectId={projectId} />}
      {status === 'SUCCEEDED' && run && <Differences kind="rechecks" id={run.id} />}
    </>
  )
}
export default function SourceRecords({ projectId }: { projectId: string }) {
  const client = useQueryClient()
  const deployments = histories.deployments(projectId)
  return (
    <Flex wrap gap={8}>
      <HistoryButton title="源码版本">
        <RunHistory source={histories.revisions(projectId)}>
          {(row) => (
            <>
              <strong>
                {row.versionLabel || row.id.slice(0, 8)} {row.active && '· 当前基线'}
              </strong>
              <small>
                {formatDateTime(row.createdAt)} · {row.id}
              </small>
              {row.versionNote}
            </>
          )}
        </RunHistory>
      </HistoryButton>
      <HistoryButton title="版本复检">
        <LatestRecheck projectId={projectId} />
      </HistoryButton>
      <HistoryButton title="部署记录">
        <p>构建验证时自动部署源码。</p>
        <RunHistory source={deployments}>
          {(row) => (
            <>
              <strong>
                {row.environment?.name ?? '运行环境'} · {statusText(row.status)} ·{' '}
                {formatDateTime(row.createdAt)}
              </strong>
              <small>
                源码 {row.sourceRevisionId.slice(0, 8)} · 配置版本{' '}
                {row.environmentConfigVersion ?? '未知'}{' '}
                {row.currentRuntimeEnvironment ? '' : '（历史配置）'} · {row.fileCount ?? '—'}{' '}
                个文件
              </small>
              <code>{row.remotePath}</code>
              <div>
                <TaskLogLink projectId={projectId} taskId={row.taskId} />
                {inProgress(row.status) && (
                  <CancelRun
                    id={row.id}
                    kind="source-deployments"
                    refresh={() =>
                      void client.invalidateQueries({
                        queryKey: ['project-history', deployments.url]
                      })
                    }
                  />
                )}
              </div>
            </>
          )}
        </RunHistory>
      </HistoryButton>
    </Flex>
  )
}
