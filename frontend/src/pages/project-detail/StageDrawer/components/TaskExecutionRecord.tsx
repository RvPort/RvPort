import { useId, useState } from 'react'
import { RightOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Button } from 'antd'

import { getProjectTask } from '@/api/project/build-validation'
import type { ProjectTask, ProjectTaskStatus } from '@/types/project/task'

import { assessmentReviewQueryKeys } from '../../assessmentReviewQueryKeys'
import TaskLogLink from '../../components/TaskLogLink'
import { isStageActive } from '../stagePresentation'
import StageExecution from './StageExecution'

import styles from './StageExecution.module.scss'

interface RecordProps {
  projectId: string
  taskId: string
  status: ProjectTaskStatus
  task?: ProjectTask
  startedAt?: string | null
  finishedAt?: string | null
  traceEnabled?: boolean
  logLabel?: string
  onRefresh?: () => void
}

function RecordBody({ task, startedAt, finishedAt, ...props }: RecordProps) {
  const running = isStageActive(props.status)
  const failed = !running && props.status !== 'SUCCEEDED'
  return (
    <StageExecution
      taskId={props.taskId}
      projectId={props.projectId}
      status={props.status}
      traceEnabled={props.traceEnabled}
      onRefresh={props.onRefresh}
      task={{
        ...task,
        startedAt: task?.startedAt ?? startedAt,
        finishedAt: task?.finishedAt ?? finishedAt
      }}
      showLogAction={false}
      title={running ? '任务执行中' : undefined}
      waitingMessage="正在等待任务进度。"
      failure={
        failed
          ? {
              title:
                props.status === 'TIMEOUT'
                  ? '任务超时'
                  : props.status === 'CANCELLED'
                    ? '任务已取消'
                    : '任务失败',
              reason: task?.errorMessage || task?.message
            }
          : undefined
      }
    />
  )
}

function RecordedTask(props: RecordProps) {
  const task = useQuery({
    queryKey: assessmentReviewQueryKeys.task(props.taskId),
    queryFn: () => getProjectTask(props.taskId),
    meta: { projectId: props.projectId },
    staleTime: (query) =>
      query.state.data?.status === props.status && !isStageActive(props.status) ? Infinity : 0,
    retry: false
  })
  return (
    <>
      {task.isError ? (
        <div className={styles.note} role="alert">
          任务详情读取失败
          <Button size="small" type="link" onClick={() => void task.refetch()}>
            重试
          </Button>
        </div>
      ) : null}
      <RecordBody {...props} task={task.data} />
    </>
  )
}

export default function TaskExecutionRecord(props: RecordProps) {
  const id = useId()
  const [open, setOpen] = useState(props.status !== 'SUCCEEDED')
  if (!props.taskId || !props.projectId) return null
  return (
    <section className={styles.record} aria-label="任务执行记录">
      <div className={styles.recordHeader}>
        <button
          className={styles.historyToggle}
          type="button"
          aria-expanded={open}
          aria-controls={id}
          onClick={() => setOpen(!open)}
        >
          <RightOutlined className={styles.chevron} aria-hidden />
          执行记录
        </button>
        <TaskLogLink projectId={props.projectId} taskId={props.taskId} label={props.logLabel} />
      </div>
      <div id={id} hidden={!open} className={styles.recordBody}>
        {open && (props.task ? <RecordBody {...props} /> : <RecordedTask {...props} />)}
      </div>
    </section>
  )
}
