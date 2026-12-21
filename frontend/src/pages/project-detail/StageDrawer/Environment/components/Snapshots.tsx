import { histories } from '@/api/project/run-history'
import { formatDateTime } from '@/utils/display'

import { HistoryButton, RunHistory } from '../../../components/RunHistory'
import TaskLogLink from '../../../components/TaskLogLink'
import { statusText } from '../../../utils/runStatus'
const fields = {
  osName: '系统',
  osVersion: '系统版本',
  kernelVersion: '内核',
  arch: '架构',
  packageManager: '包管理器'
}
export default function Snapshots({
  id,
  projectId,
  name
}: {
  id: string
  projectId: string
  name: string
}) {
  return (
    <HistoryButton title={name + ' · 环境快照'} label="快照">
      <RunHistory source={histories.snapshots(id)}>
        {(row, previous) => (
          <>
            <strong>
              {formatDateTime(row.collectedAt)} · 配置版本 {row.environmentConfigVersion} ·{' '}
              {statusText(row.status)}
            </strong>
            {(Object.keys(fields) as Array<keyof typeof fields>).map((field) => (
              <div key={field}>
                {fields[field]}{' '}
                {previous?.status === 'SUCCEEDED' &&
                  row.status === 'SUCCEEDED' &&
                  row[field] !== previous[field] && <>{previous[field] || '—'} → </>}
                {row[field] || '—'}
              </div>
            ))}
            {row.taskId && <TaskLogLink taskId={row.taskId} projectId={projectId} />}
          </>
        )}
      </RunHistory>
    </HistoryButton>
  )
}
