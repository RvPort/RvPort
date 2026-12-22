import { histories } from '@/api/project/run-history'
import { formatDateTime } from '@/utils/display'

import { HistoryButton, RunHistory } from '../../../components/RunHistory'
import TaskLogLink from '../../../components/TaskLogLink'
import { inProgress, statusText } from '../../../utils/runStatus'
export default function FixHistory({ projectId }: { projectId: string }) {
  return (
    <HistoryButton title="自动修复记录">
      <RunHistory source={histories.fixes(projectId)}>
        {(run) => (
          <>
            <strong>
              {statusText(run.status)} · {formatDateTime(run.createdAt)}
            </strong>
            <small>
              分析 {run.dependencyAnalysisRunId.slice(0, 8)} · 选择 {run.selectedCount} 项 · 成功{' '}
              {run.succeededCount} · 失败 {run.failedCount} · 跳过 {run.skippedCount}
            </small>
            {run.errorSummary}
            <div>
              <TaskLogLink projectId={projectId} taskId={run.taskId} label="修复日志" />{' '}
              {run.rerunDependencyAnalysisTaskId && (
                <TaskLogLink
                  projectId={projectId}
                  taskId={run.rerunDependencyAnalysisTaskId}
                  label={'重新分析日志 ' + (run.rerunDependencyAnalysisRunId?.slice(0, 8) ?? '')}
                />
              )}
            </div>
            <HistoryButton title="软件包结果">
              <RunHistory live={inProgress(run.status)} source={histories.packages(run.id)}>
                {(item) => (
                  <>
                    <strong>
                      {item.installPackageName || item.sourceProviderPackage} ·{' '}
                      {statusText(item.status)}
                    </strong>
                    {item.errorSummary}
                    {item.exitCode != null && <small>退出码 {item.exitCode}</small>}
                  </>
                )}
              </RunHistory>
            </HistoryButton>
          </>
        )}
      </RunHistory>
    </HistoryButton>
  )
}
