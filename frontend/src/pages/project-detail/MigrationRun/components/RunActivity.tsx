import { type ReactNode, type RefObject, useId, useRef, useState } from 'react'
import { RightOutlined } from '@ant-design/icons'
import { Alert, Button, Tag } from 'antd'

import type {
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationVerification
} from '@/types/project/ai-migration'
import type { ProjectTask, ProjectTaskStatus } from '@/types/project/task'
import { getTaskStatusPresentation } from '@/utils/display'

import ActivityJumpButton from '../../components/ActivityJumpButton'
import TaskLogLink from '../../components/TaskLogLink'
import { ExecutionTime } from '../../StageDrawer/components/ExecutionHistory'
import StageExecution from '../../StageDrawer/components/StageExecution'
import { useTaskLogStream } from '../../StageDrawer/hooks/useTaskLogStream'
import { isTerminalTaskLogStatus } from '../../StageDrawer/utils/taskLogStream'
import { useActivityFollow } from '../../useActivityFollow'
import { createMigrationActivityReader } from '../migrationActivity'
import { readMigrationTaskSnapshot } from '../migrationSnapshot'
import { isActiveMigration } from '../runs'
import MigrationTurns from './MigrationTurns'
import RunOutcome from './RunOutcome'

import styles from '../index.module.scss'

function ActivityDetails({
  title,
  status,
  finishedAt,
  children
}: {
  title: string
  status: { label: string; color?: string }
  finishedAt?: string | null
  children: ReactNode
}) {
  const bodyId = useId()
  const [expanded, setExpanded] = useState(true)
  return (
    <div className={styles.flowStep}>
      <button
        type="button"
        className={styles.flowStepToggle}
        aria-expanded={expanded}
        aria-controls={bodyId}
        onClick={() => setExpanded(!expanded)}
      >
        <RightOutlined className={styles.flowChevron} aria-hidden />
        <strong>{title}</strong>
        <span className={styles.stepStatus}>
          <ExecutionTime date={finishedAt} />
          <Tag className={styles.flowStatus} color={status.color}>
            {status.label}
          </Tag>
        </span>
      </button>
      <div id={bodyId} hidden={!expanded}>
        {children}
      </div>
    </div>
  )
}

type ActivityOptions = {
  id?: string
  hidden?: boolean
  activityRef: RefObject<HTMLElement | null>
  artifactRevision?: string
  reviewing?: boolean
  children?: ReactNode
}

export function RunActivity({
  run,
  task,
  status,
  ...options
}: ActivityOptions & {
  run: AiMigrationRun
  task?: ProjectTask | null
  status: ProjectTaskStatus
  connected: boolean
  taskUnavailable: boolean
  onRefresh: () => void
}) {
  const active = isActiveMigration(status)
  const finished = status === 'SUCCEEDED'
  return (
    <ExecutionActivity
      {...options}
      run={run}
      task={task}
      status={status}
      name="迁移"
      enabled={Boolean(task || options.taskUnavailable)}
      failure={
        active || finished
          ? undefined
          : {
              title:
                status === 'TIMEOUT'
                  ? 'AI 迁移超时'
                  : status === 'CANCELLED'
                    ? isActiveMigration(run.status)
                      ? '任务已中断'
                      : 'AI 迁移已取消'
                    : 'AI 迁移失败',
              reason: <RunOutcome run={run} task={task} status={status} />
            }
      }
    />
  )
}

export function StageActivity({
  name,
  record,
  hidden,
  onRefresh
}: {
  name: string
  record: AiMigrationVerification | AiMigrationOptimization
  hidden?: boolean
  onRefresh?: () => void
}) {
  const activityRef = useRef<HTMLElement>(null)
  return (
    <div className={styles.workspace} hidden={hidden}>
      <ExecutionActivity
        key={record.taskId}
        name={name}
        run={record}
        status={record.status}
        task={record}
        enabled
        hidden={hidden}
        activityRef={activityRef}
        onRefresh={onRefresh}
      />
    </div>
  )
}

function ExecutionActivity({
  id,
  hidden,
  run,
  task,
  status,
  name,
  enabled,
  failure,
  connected = true,
  taskUnavailable,
  onRefresh,
  activityRef,
  artifactRevision,
  reviewing = false,
  children
}: ActivityOptions & {
  name: string
  run: Pick<AiMigrationRun, 'id' | 'projectId' | 'taskId' | 'createdAt'>
  task?: Partial<ProjectTask> | null
  status: ProjectTaskStatus
  enabled: boolean
  failure?: { title: string; reason: ReactNode }
  connected?: boolean
  taskUnavailable?: boolean
  onRefresh?: () => void
}) {
  const title = name + '执行记录'
  const active = isActiveMigration(status)
  const logStatus = task?.status ?? status
  const stream = useTaskLogStream({
    enabled: Boolean(run.taskId && enabled),
    terminal: isTerminalTaskLogStatus(logStatus),
    createReader: createMigrationActivityReader,
    readTerminalSnapshot: readMigrationTaskSnapshot,
    taskId: run.taskId ?? undefined,
    onCompleted: onRefresh
  })
  const finishedAt = task?.finishedAt
  const finished = status === 'SUCCEEDED'
  const failed = status === 'FAILED' || status === 'TIMEOUT' || status === 'CANCELLED'
  const message = task?.errorMessage || task?.message
  const details =
    message && message !== 'AI 迁移完成' && message !== 'AI 迁移任务已创建' ? message : undefined
  const revision = JSON.stringify([
    status,
    task?.queuedAt,
    task?.startedAt,
    finishedAt,
    details,
    artifactRevision,
    stream.cursor,
    stream.transcript?.turns.length
  ])
  const { position, jumpToLatest } = useActivityFollow(activityRef, revision, {
    reviewing,
    autoFollow: active || reviewing,
    enabled: !hidden,
    taskKey: run.id
  })
  return (
    <div className={styles.activityFrame} id={id} hidden={hidden}>
      {children}
      <section ref={activityRef} aria-label={title} className={styles.activity} tabIndex={0}>
        <ActivityDetails
          title={title}
          status={getTaskStatusPresentation(status, { labels: { SUCCEEDED: '已完成' } })}
          finishedAt={finished ? finishedAt : undefined}
        >
          <StageExecution
            projectId={run.projectId}
            taskId={run.taskId ?? undefined}
            task={{ ...task, createdAt: task?.createdAt ?? run.createdAt }}
            status={status}
            waitingMessage={`正在等待${name}任务输出。`}
            failure={failure}
            showLogAction={false}
          >
            {stream.transcript?.turns.length ? (
              <MigrationTurns key={run.taskId} turns={stream.transcript.turns} active={active} />
            ) : null}
          </StageExecution>
          {!active && !stream.error && !stream.transcript?.turns.length && run.taskId ? (
            <p role="status" className={styles.connection}>
              {stream.isFetching || !stream.transcript
                ? '正在读取执行记录…'
                : '暂无可展示的执行过程，请查看日志。'}
            </p>
          ) : null}
          {stream.error ? (
            <Alert
              type="warning"
              title="执行日志读取失败"
              action={
                <Button size="small" onClick={stream.retry}>
                  重试
                </Button>
              }
            />
          ) : null}
          {run.taskId ? (
            <TaskLogLink
              projectId={run.projectId}
              taskId={run.taskId}
              label={
                active && !stream.error && !stream.transcript?.incomplete
                  ? '查看实时日志'
                  : undefined
              }
              diagnostic={Boolean(failed || stream.error || stream.transcript?.incomplete)}
            />
          ) : null}
          {finished && details ? <p className={styles.connection}>{details}</p> : null}
          {active && !connected ? (
            <p role="status" className={styles.connection}>
              正在连接任务事件…
            </p>
          ) : null}
          {taskUnavailable ? (
            <Alert
              title="任务详情读取失败"
              type="warning"
              action={
                <Button size="small" onClick={onRefresh}>
                  重试
                </Button>
              }
            />
          ) : null}
        </ActivityDetails>
      </section>
      {position !== 'latest' ? (
        <div className={styles.activityJump}>
          <ActivityJumpButton active={active} onClick={jumpToLatest} />
        </div>
      ) : null}
    </div>
  )
}
