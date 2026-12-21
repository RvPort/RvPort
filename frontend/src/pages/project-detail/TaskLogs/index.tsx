import { useState } from 'react'
import { useParams, useSearchParams } from 'react-router'

import type { BackendTask } from '@/api/project/shared'
import { codeStyle } from '@/styles/codeTheme'

import { TASK_LOG_CONTENT_TYPES } from '../StageDrawer/utils/taskLogStream'
import LogReader from './LogReader'
import { useLogOutput, useLogTask } from './useTaskLogs'

import styles from './index.module.scss'

const labels = { merged: '合并输出', stdout: '标准输出', stderr: '标准错误' }

export default function TaskLogs() {
  const { projectId = '', taskId = '' } = useParams()
  if (![projectId, taskId].every((id) => /^[a-zA-Z0-9_-]+$/.test(id)))
    return <p role="alert">任务日志链接无效。</p>
  return <Session key={projectId + ':' + taskId} projectId={projectId} taskId={taskId} />
}

function Session({ projectId, taskId }: { projectId: string; taskId: string }) {
  const { task, projectName } = useLogTask(projectId, taskId)
  if (task.isPending) return <p role="status">正在读取任务信息…</p>
  if (!task.data)
    return (
      <p role="alert">
        无法读取此项目的任务，请检查链接和访问权限。{' '}
        <button onClick={() => void task.refetch()}>重试</button>
      </p>
    )
  return (
    <Output
      task={task.data}
      projectName={projectName}
      refresh={() => void task.refetch()}
      failed={task.isError}
    />
  )
}

function Output({
  task,
  projectName,
  refresh,
  failed
}: {
  task: BackendTask
  projectName?: string
  refresh: () => void
  failed: boolean
}) {
  const { stream, historical } = useLogOutput(task, refresh)
  const [params, setParams] = useSearchParams()
  const type = TASK_LOG_CONTENT_TYPES.find((item) => item === params.get('stream')) ?? 'merged'
  const [wrap, setWrap] = useState(true)
  const [formatted, setFormatted] = useState(true)
  const aiLog = ['AI_MIGRATION', 'AI_MIGRATION_VERIFY', 'AI_MIGRATION_OPTIMIZE'].includes(task.type)
  const [revision, setRevision] = useState(0)
  const refreshAll = () => {
    refresh()
    if (historical) setRevision((r) => r + 1)
    else stream.retry()
  }
  return (
    <section aria-label="任务日志" className={styles.page} style={codeStyle}>
      <LogReader
        key={[type, revision, historical].join(':')}
        task={task}
        projectName={projectName}
        taskError={failed}
        onRefresh={refreshAll}
        type={type}
        historical={historical}
        stream={stream}
        formatted={aiLog ? formatted : undefined}
        onFormat={() => setFormatted(!formatted)}
        wrap={wrap}
        onWrap={() => setWrap(!wrap)}
        initialLine={Number(params.get('line'))}
      >
        {(preview) => (
          <div role="group" aria-label="日志通道" className={styles.channels}>
            {TASK_LOG_CONTENT_TYPES.map((key) => (
              <button
                key={key}
                aria-pressed={key === type}
                onClick={() => setParams({ stream: key }, { replace: true })}
              >
                {key === 'merged' && preview ? '合并预览' : labels[key]}
              </button>
            ))}
          </div>
        )}
      </LogReader>
    </section>
  )
}
