import { useState } from 'react'
import { DownOutlined } from '@ant-design/icons'
import { ConfigProvider, Popover, Select } from 'antd'

import { histories } from '@/api/project/run-history'
import {
  getProjectTaskMessage,
  getProjectTaskProgress,
  getProjectTaskTone,
  getProjectTaskTypeText,
  projectTaskStatusText,
  projectTaskTypeText
} from '@/config/project-status'
import { taskHistoryTheme } from '@/theme'
import type { ProjectTask } from '@/types/project/task'
import { formatDateTime } from '@/utils/display'
import { normalizeFilterValue, withAllFilterOption } from '@/utils/filterOptions'

import { inProgress } from '../utils/runStatus'
import { ComparisonResult } from './ComparisonResults'
import { HistoryButton, HistoryList } from './RunHistory'
import TaskLogLink from './TaskLogLink'

import styles from '../index.module.scss'

interface Props {
  projectId: string
  currentTaskId?: string
}

export default function ProjectHistory(props: Props) {
  const [open, setOpen] = useState(false)
  return (
    <Popover
      arrow={false}
      placement="bottomRight"
      trigger="click"
      open={open}
      onOpenChange={setOpen}
      destroyOnHidden
      content={
        <ConfigProvider theme={taskHistoryTheme}>
          <TaskList key={props.projectId} {...props} />
        </ConfigProvider>
      }
    >
      <button className={styles.recentTasksTrigger} type="button" aria-expanded={open}>
        任务历史 <DownOutlined aria-hidden="true" />
      </button>
    </Popover>
  )
}

function TaskList({ projectId, currentTaskId }: Props) {
  const [filtering, setFiltering] = useState(false)
  const [type, setType] = useState<string>()
  const [status, setStatus] = useState<string>()
  return (
    <section className={styles.recentTasksPopover} aria-label="项目任务历史">
      <div className={styles.recentTasksPopoverHeading}>
        <strong>任务历史</strong>
        <button type="button" aria-expanded={filtering} onClick={() => setFiltering(!filtering)}>
          {filtering ? '收起筛选' : status || type ? '已筛选' : '筛选'}
        </button>
      </div>
      {filtering && (
        <div className={styles.recentTaskFilters}>
          <Select
            size="small"
            allowClear
            aria-label="任务类型"
            placeholder="全部任务类型"
            value={type}
            virtual={false}
            onChange={(value) => setType(normalizeFilterValue(value))}
            options={withAllFilterOption(
              Object.entries(projectTaskTypeText).map(([value, label]) => ({ value, label }))
            )}
          />
          <Select
            size="small"
            allowClear
            aria-label="任务状态"
            placeholder="全部状态"
            value={status}
            virtual={false}
            onChange={(value) => setStatus(normalizeFilterValue(value))}
            options={withAllFilterOption(
              Object.entries(projectTaskStatusText).map(([value, label]) => ({ value, label }))
            )}
          />
        </div>
      )}
      <HistoryList
        source={histories.tasks(projectId, status, type, 5)}
        empty={status || type ? '没有符合条件的任务' : '暂无任务记录'}
      >
        {(tasks) => (
          <ol aria-label="任务历史列表" className={styles.recentTasksList}>
            {tasks.map((task) => (
              <TaskRow
                key={task.id}
                task={task}
                projectId={projectId}
                currentTaskId={currentTaskId}
              />
            ))}
          </ol>
        )}
      </HistoryList>
    </section>
  )
}

function TaskRow({ task, projectId, currentTaskId }: Props & { task: ProjectTask }) {
  const active = inProgress(task.status)
  const time = active
    ? (task.startedAt ?? task.queuedAt ?? task.createdAt)
    : (task.finishedAt ?? task.startedAt ?? task.createdAt)
  const progress = active && task.progress != null ? getProjectTaskProgress(task.progress) : null
  const message =
    getProjectTaskMessage(task.errorMessage || task.message) ||
    (active ? '任务正在执行' : '任务已结束')
  const name = getProjectTaskTypeText(task.type)
  return (
    <li className={styles.recentTaskItem} data-task-tone={getProjectTaskTone(task.status)}>
      <div className={styles.recentTaskTitleLine}>
        <span aria-hidden="true" className={styles.recentTaskDot} />
        <strong title={name}>{name}</strong>
        {active && task.id === currentTaskId && (
          <span className={styles.recentTaskCurrent}>当前</span>
        )}
        {task.type === 'REPORT_COMPARE' &&
          typeof task.resource?.id === 'string' &&
          task.resource.id !== task.id && (
            <HistoryButton title="报告差异">
              <ComparisonResult projectId={projectId} id={task.resource.id} />
            </HistoryButton>
          )}
        <TaskLogLink
          projectId={projectId}
          taskId={task.id}
          label="日志"
          accessibleLabel="查看完整日志"
        />
        <span className={styles.recentTaskStatus}>
          {projectTaskStatusText[task.status] ?? task.status}
        </span>
      </div>
      <div className={styles.recentTaskDetailLine}>
        <time dateTime={time}>{formatDateTime(time)}</time>
        <span aria-hidden="true" className={styles.recentTaskSeparator}>
          ·
        </span>
        <span className={styles.recentTaskMessage} title={message}>
          {message}
        </span>
        {progress !== null && <span className={styles.recentTaskProgressValue}>{progress}%</span>}
      </div>
      {progress !== null && <progress aria-label={name + '进度'} max={100} value={progress} />}
    </li>
  )
}
