import { Fragment } from 'react'
import {
  ArrowRightOutlined,
  CloudServerOutlined,
  CodeOutlined,
  ProjectOutlined,
  ThunderboltOutlined
} from '@ant-design/icons'
import { Tooltip } from 'antd'

import {
  getProjectTaskMessage,
  getProjectTaskProgress,
  getProjectTaskTone,
  getProjectTaskTypeText,
  projectTaskStatusText
} from '@/config/project-status'
import type { ProjectOverview, ProjectOverviewTask } from '@/types/project'

import ProjectHistory from './ProjectHistory'

import styles from '../index.module.scss'
const activeTaskStatuses: ProjectOverviewTask['status'][] = ['RUNNING', 'QUEUED', 'PENDING']

function getSourceLabel(source: ProjectOverview['currentContext']['activeSourceRevision']) {
  if (!source) return null
  if (source.type === 'ARCHIVE') return source.fileName ?? source.version

  const repositoryUrl = source.repositoryUrl?.replace(/[\\/]+$/, '')
  const repositoryName = repositoryUrl?.split(/[/:]/).filter(Boolean).at(-1)
  return repositoryName?.replace(/\.git$/i, '') || source.version
}

function getCurrentTask(tasks: ProjectOverviewTask[]) {
  for (const status of activeTaskStatuses) {
    const task = tasks.find((item) => item.status === status)
    if (task) return task
  }
  return tasks[0]
}

function getTaskStatusClass(status: ProjectOverviewTask['status']) {
  if (status === 'FAILED' || status === 'TIMEOUT') return styles.taskStatusError
  if (status === 'RUNNING' || status === 'QUEUED') return styles.taskStatusRunning
  if (status === 'SUCCEEDED') return styles.taskStatusSuccess
  return styles.taskStatusPending
}

export default function SummaryCards({
  compact = false,
  overview
}: {
  compact?: boolean
  overview: ProjectOverview
}) {
  const activeSource = overview.currentContext.activeSourceRevision
  const sourceLabel = getSourceLabel(activeSource)
  const sourceRepositoryUrl = activeSource?.type === 'GIT' ? activeSource.repositoryUrl : undefined
  const runtimeEnvironments = overview.currentContext.runtimeEnvironments
  const { sourceEnvironment, targetEnvironment } = runtimeEnvironments
  const currentTask = getCurrentTask(overview.recentTasks)
  const hasActiveTask = currentTask ? activeTaskStatuses.includes(currentTask.status) : false

  const history = (
    <ProjectHistory
      projectId={overview.project.id}
      currentTaskId={hasActiveTask ? currentTask?.id : undefined}
    />
  )
  const message = getProjectTaskMessage(currentTask?.message)
  if (compact) {
    return (
      <section aria-label="项目紧凑摘要" className={styles.compactSummary}>
        <article
          aria-label="当前迁移上下文"
          className={`${styles.compactSummaryItem} ${styles.compactSummaryOverview} ${styles.compactSummaryContext}`}
        >
          <div className={styles.compactProjectIdentity}>
            <div className={styles.compactSummaryValue}>
              <Tooltip title={overview.project.name}>
                <strong>{overview.project.name}</strong>
              </Tooltip>
            </div>
          </div>
          {sourceRepositoryUrl ? (
            <a
              className={styles.compactSourceIdentity}
              href={sourceRepositoryUrl}
              rel="noreferrer"
              target="_blank"
              title={`打开 Git 仓库：${sourceRepositoryUrl}`}
            >
              <CodeOutlined
                aria-hidden="true"
                className={`${styles.compactSummaryIcon} ${styles.compactSourceIcon}`}
              />
              <Tooltip title={sourceLabel ?? '源码待配置'}>
                <strong>{sourceLabel ?? '源码待配置'}</strong>
              </Tooltip>
            </a>
          ) : (
            <div className={styles.compactSourceIdentity}>
              <CodeOutlined
                aria-hidden="true"
                className={`${styles.compactSummaryIcon} ${styles.compactSourceIcon}`}
              />
              <Tooltip title={sourceLabel ?? '源码待配置'}>
                <strong>{sourceLabel ?? '源码待配置'}</strong>
              </Tooltip>
            </div>
          )}
          <div className={styles.compactEnvironmentContext} aria-label="当前迁移环境">
            <span
              aria-label="环境配置"
              className={`${styles.compactSummaryIcon} ${styles.compactEnvironmentHeading}`}
            >
              <CloudServerOutlined aria-hidden="true" />
            </span>
            <div className={styles.compactMigrationRoute}>
              <span>
                <small>源端</small>
                <strong>{overview.project.sourceArch}</strong>
                <Tooltip title={sourceEnvironment?.name ?? '环境待配置'}>
                  <small>{sourceEnvironment?.name ?? '环境待配置'}</small>
                </Tooltip>
              </span>
              <ArrowRightOutlined aria-hidden="true" />
              <span>
                <small>目标端</small>
                <strong>{overview.project.targetArch}</strong>
                <Tooltip title={targetEnvironment?.name ?? '环境待配置'}>
                  <small>{targetEnvironment?.name ?? '环境待配置'}</small>
                </Tooltip>
              </span>
              <small className={styles.compactConfigVersion}>v{runtimeEnvironments.version}</small>
            </div>
          </div>
        </article>
        <article
          aria-label="执行上下文"
          className={`${styles.compactSummaryItem} ${styles.compactSummaryTask}`}
          data-task-tone={getProjectTaskTone(currentTask?.status)}
        >
          <ThunderboltOutlined aria-hidden="true" className={styles.compactSummaryIcon} />
          <div>
            <div className={styles.compactSummaryValue}>
              <Tooltip title={currentTask ? getProjectTaskTypeText(currentTask.type) : '暂无任务'}>
                <strong>
                  {currentTask ? getProjectTaskTypeText(currentTask.type) : '暂无任务'}
                </strong>
              </Tooltip>
              {currentTask ? (
                <small className={getTaskStatusClass(currentTask.status)}>
                  {projectTaskStatusText[currentTask.status]}
                </small>
              ) : null}
              {history}
            </div>
          </div>
        </article>
      </section>
    )
  }

  return (
    <section className={styles.summaryRow} aria-label="项目流水线摘要">
      <div className={styles.contextPanel}>
        <div
          className={`${styles.summaryCard} ${styles.migrationContext}`}
          aria-label="项目与当前迁移上下文"
        >
          <div className={styles.cardHeading}>
            <span>当前迁移上下文</span>
            <small>配置版本 v{runtimeEnvironments.version}</small>
          </div>
          <div className={styles.migrationSummaryBody}>
            <div className={styles.projectContextBlock}>
              <ProjectOutlined aria-hidden="true" className={styles.projectContextIcon} />
              <div>
                <small>项目</small>
                <strong title={overview.project.name}>{overview.project.name}</strong>
              </div>
            </div>
            <div className={styles.sourceContextBlock}>
              <CodeOutlined aria-hidden="true" className={styles.sourceContextIcon} />
              <div>
                <small>当前源码</small>
                {sourceRepositoryUrl ? (
                  <a
                    className={styles.sourceRepositoryLink}
                    href={sourceRepositoryUrl}
                    rel="noreferrer"
                    target="_blank"
                    title={`打开 Git 仓库：${sourceRepositoryUrl}`}
                  >
                    {sourceLabel ?? '源码待配置'}
                  </a>
                ) : (
                  <strong title={sourceLabel ?? undefined}>{sourceLabel ?? '源码待配置'}</strong>
                )}
              </div>
            </div>
            <div className={styles.environmentContextBlock}>
              <CloudServerOutlined aria-hidden="true" className={styles.environmentContextIcon} />
              <div className={styles.environmentContextContent}>
                <small>环境配置</small>
                <div className={styles.migrationRoute}>
                  <article className={styles.migrationEndpoint} data-role="source">
                    <small>源端</small>
                    <div>
                      <strong>{overview.project.sourceArch}</strong>
                      <span title={sourceEnvironment?.name}>
                        {sourceEnvironment?.name ?? '源环境待配置'}
                      </span>
                    </div>
                  </article>
                  <span className={styles.migrationConnector} aria-hidden="true">
                    <ArrowRightOutlined />
                  </span>
                  <article className={styles.migrationEndpoint} data-role="target">
                    <small>目标端</small>
                    <div>
                      <strong>{overview.project.targetArch}</strong>
                      <span title={targetEnvironment?.name}>
                        {targetEnvironment?.name ?? '目标环境待配置'}
                      </span>
                    </div>
                  </article>
                </div>
              </div>
            </div>
          </div>
        </div>

        <article
          className={`${styles.summaryCard} ${styles.taskSummaryCard}`}
          data-task-tone={getProjectTaskTone(currentTask?.status)}
        >
          <div className={styles.cardHeading}>
            <span>执行上下文</span>
            {history}
          </div>
          <div className={styles.endpointBody}>
            <span className={`${styles.endpointIcon} ${styles.taskIcon}`}>
              <ThunderboltOutlined aria-hidden="true" />
            </span>
            <div className={styles.endpointContent}>
              <span>{currentTask && !hasActiveTask ? '上次任务' : '当前任务'}</span>
              {currentTask ? (
                <Fragment>
                  <div
                    aria-label={hasActiveTask ? '当前执行任务' : '最近任务'}
                    className={styles.taskPrimaryLine}
                  >
                    <strong>{getProjectTaskTypeText(currentTask.type)}</strong>
                    <div className={styles.taskHeadingMeta}>
                      <span className={getTaskStatusClass(currentTask.status)}>
                        {projectTaskStatusText[currentTask.status]}
                      </span>
                      {hasActiveTask && currentTask.progress != null ? (
                        <span>{getProjectTaskProgress(currentTask.progress)}%</span>
                      ) : null}
                    </div>
                  </div>
                  <small className={styles.taskMessage} title={message || undefined}>
                    {message || (hasActiveTask ? '任务正在执行' : '最近任务已结束')}
                  </small>
                </Fragment>
              ) : (
                <Fragment>
                  <strong>暂无任务记录</strong>
                  <small className={styles.taskMessage}>该项目尚未创建异步任务</small>
                </Fragment>
              )}
            </div>
          </div>
        </article>
      </div>
    </section>
  )
}
