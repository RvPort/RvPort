import { lazy, type ReactNode, type Ref, Suspense, useImperativeHandle } from 'react'
import { Link, Navigate } from 'react-router'
import { ArrowRightOutlined } from '@ant-design/icons'
import { Alert, Button, Pagination, Spin } from 'antd'

import type { ProjectWorkflowStageStatus } from '@/types/project'
import { formatDateTime, getTaskStatusPresentation } from '@/utils/display'

import MigrationFlowSteps from '../../components/MigrationFlowSteps'
import MigrationInputs from '../../components/MigrationInputs'
import { isActiveMigration, migrationEntry } from '../../MigrationRun/runs'
import { migrationCounts, runPublication } from '../../MigrationRun/runSummary'
import { migrationReviewHistoryState, projectMigrationPath } from '../../projectView'
import StageStateNotice from '../components/StageStateNotice'
import StageViewLoading from '../components/StageViewLoading'
import { useAiMigration } from './useAiMigration'

import styles from './index.module.scss'

const MigrationRun = lazy(() => import('../../MigrationRun'))

const stageActionLabels: Record<string, string> = {
  assets: '前往源码管理',
  report: '前往评估报告'
}

export default function AiMigration({
  projectId,
  visible,
  history: showHistory = false,
  onStageChange,
  onOpenRun,
  refreshRef,
  onViewTitleChange,
  workflowStages
}: {
  projectId: string
  visible: boolean
  history?: boolean
  onStageChange?: (stageId: string) => void
  onOpenRun: (id: string, review?: boolean) => void
  refreshRef?: Ref<() => void>
  onViewTitleChange?: (title: ReactNode) => void
  workflowStages?: ProjectWorkflowStageStatus[]
}) {
  const model = useAiMigration(projectId, visible, onOpenRun, showHistory)
  useImperativeHandle(refreshRef, () => model.refresh)
  const run = model.activeRun ?? model.locatedRun
  const currentSuccess = model.currentRun?.status === 'SUCCEEDED' ? model.currentRun : undefined
  const migrationInProgress =
    model.isCreating || isActiveMigration(run?.status) || Boolean(model.createdTaskId && !run)
  const previousRun = model.previousRun
  const latestResult =
    model.newBaselineConfirmed && previousRun?.sourceRevisionId !== model.baselineSourceId
      ? currentSuccess
      : previousRun
  const inlineRun = visible && !showHistory && !migrationInProgress ? latestResult : undefined
  if (model.progressRunId) {
    return <Navigate replace to={projectMigrationPath(projectId, model.progressRunId)} />
  }

  const counts = model.isChecking ? undefined : model.counts
  const recent = !run && !model.isChecking && model.page === 0 ? model.currentRun : undefined
  const issue =
    model.submissionError ??
    (model.isChecking
      ? undefined
      : (model.reason ??
        (model.runLookupFailed && !run
          ? { text: '无法确认是否已有迁移在运行，请刷新后重试。', requestError: true }
          : undefined)))
  const issueTarget = issue && 'target' in issue ? issue.target : undefined
  const history = model.runs.data
  const historyItems = history?.items.filter((item) => item.projectId === projectId) ?? []
  const visibleRuns =
    recent && !historyItems.some((item) => item.id === recent.id)
      ? [recent, ...historyItems]
      : historyItems

  if (!showHistory) {
    const previousReadOnly =
      model.migrationWorkspaceLocked || previousRun?.sourceRevisionId !== model.baselineSourceId
    const missingReport =
      !run &&
      !model.newBaselineConfirmed &&
      !model.reportStale &&
      !model.baselineUnavailable &&
      issueTarget === 'report' &&
      !model.currentReport
    const headline =
      run && !model.isCreating
        ? migrationEntry(run).hint
        : model.isChecking
          ? '正在核对迁移条件'
          : model.baselinePending
            ? '有新提交待确认'
            : model.baselineUnavailable
              ? '分析基线暂不可用'
              : model.newBaselineConfirmed && issueTarget === 'report' && !model.currentReport
                ? '新基线待评估'
                : counts === undefined || counts.projectableCount === 0
                  ? model.canCreate
                    ? '可以开始 AI 迁移'
                    : '准备 AI 迁移'
                  : `${counts.projectableCount} 条可迁移`
    const entryAction =
      run && !model.isCreating ? (
        <Button
          type="primary"
          onClick={() => (run.status === 'SUCCEEDED' ? onOpenRun(run.id, true) : onOpenRun(run.id))}
        >
          {migrationEntry(run).actionLabel}
        </Button>
      ) : issueTarget === 'models' ? (
        <Button type="primary" href="/settings/models">
          前往模型配置
        </Button>
      ) : issueTarget && onStageChange ? (
        <Button type="primary" onClick={() => onStageChange(issueTarget)}>
          {stageActionLabels[issueTarget]}
        </Button>
      ) : (
        <Button
          disabled={!model.canCreate}
          loading={model.isCreating}
          type="primary"
          onClick={model.create}
        >
          {model.newBaselineConfirmed && previousReadOnly ? '重新发起迁移' : '发起迁移'}
        </Button>
      )

    const confirmAfterReview =
      inlineRun && model.baselinePending && issueTarget === 'assets' && !issue?.requestError

    const preparation = (
      <>
        {confirmAfterReview ? null : (
          <StageStateNotice
            align="start"
            compact
            workflowPhase
            startup={!model.isChecking && !run && !issue?.requestError}
            title={missingReport ? '当前源码尚未生成评估报告' : headline}
            description={
              missingReport
                ? undefined
                : issue?.text ||
                  (!model.isChecking && !run ? '使用当前评估报告执行 AI 迁移。' : undefined)
            }
            variant={
              issue?.requestError
                ? 'request-error'
                : issue
                  ? 'prerequisite'
                  : model.isChecking
                    ? 'processing'
                    : 'ready'
            }
            headerAction={entryAction}
          />
        )}
        {recent &&
        ['FAILED', 'TIMEOUT', 'CANCELLED'].includes(recent.status) &&
        !model.baselineUnavailable ? (
          <Alert
            type="warning"
            showIcon
            title={migrationEntry(recent).hint}
            action={
              <Button size="small" onClick={() => onOpenRun(recent.id)}>
                查看执行详情
              </Button>
            }
          />
        ) : null}
        {counts && counts.blockedCount > 0 ? (
          <p className={styles.scope}>{counts.blockedCount} 条已在报告中排除。</p>
        ) : null}
      </>
    )
    return (
      <section aria-label="AI 迁移" className={styles.workspace}>
        {inlineRun ? (
          <section className={styles.latestResult} aria-label="最近一次成功修复">
            <Suspense fallback={<StageViewLoading description="正在读取修复结果" />}>
              <MigrationRun
                key={inlineRun.id}
                projectId={projectId}
                runId={inlineRun.id}
                activeSourceId={model.baselineSourceId}
                readOnly={model.migrationWorkspaceLocked}
                inlineReview
                preparation={preparation}
                baselineNotice={
                  confirmAfterReview ? (
                    <span className={styles.baselineNotice}>
                      已生成新的源码提交，需确认新的分析基线。
                      {onStageChange && (
                        <Button type="link" size="small" onClick={() => onStageChange('assets')}>
                          前往源码管理
                        </Button>
                      )}
                    </span>
                  ) : undefined
                }
                onViewTitleChange={onViewTitleChange}
                workflowStages={workflowStages}
              />
            </Suspense>
          </section>
        ) : (
          <MigrationFlowSteps
            information={
              <MigrationInputs
                projectId={projectId}
                source={model.source}
                baseline={model.baselineCommit}
                reportId={model.currentReport?.reportId}
                bindings={model.bindings}
              />
            }
          >
            {preparation}
          </MigrationFlowSteps>
        )}
      </section>
    )
  }

  return (
    <section aria-label="迁移运行历史" className={styles.section}>
      {model.historyError && (
        <Alert
          title="迁移运行记录读取失败。"
          showIcon
          type="error"
          action={
            <Button size="small" onClick={() => void model.refreshRuns()}>
              重试
            </Button>
          }
        />
      )}
      {visibleRuns.length > 0 ? (
        <ul className={styles.history}>
          {visibleRuns.map((item) => {
            const status = getTaskStatusPresentation(item.status)
            const entry = migrationEntry(item)
            const publication = runPublication(item)
            const isRecent = item.id === recent?.id
            return (
              <li key={item.id} data-recent={isRecent || undefined}>
                <div className={styles.historyDetails}>
                  <div className={styles.historyIdentity}>
                    <span className={styles.historyStatus} data-status={status.color}>
                      {status.label}
                    </span>
                    <time dateTime={item.createdAt}>{formatDateTime(item.createdAt)}</time>
                  </div>
                  <span className={styles.historyMeta}>
                    运行 <code title={item.id}>{item.id.slice(0, 8)}</code>
                  </span>
                  {item.sourceRevisionId && (
                    <span className={styles.historyMeta}>
                      输入版本{' '}
                      <code title={item.sourceRevisionId}>{item.sourceRevisionId.slice(0, 8)}</code>
                    </span>
                  )}
                  {item.status === 'SUCCEEDED' && (
                    <span className={styles.historyMeta}>
                      {migrationCounts(item)} · {publication.label}
                      {publication.commit && (
                        <code title={publication.commit ?? undefined}>
                          {' '}
                          {publication.commit?.slice(0, 8)}
                        </code>
                      )}
                    </span>
                  )}
                  {isRecent ? (
                    <span className={styles.recentLabel} title={entry.hint}>
                      当前源码最近运行
                    </span>
                  ) : item.sourceRevisionId !== model.source?.id ? (
                    <span className={styles.historyMeta}>历史源码</span>
                  ) : null}
                </div>
                <Link
                  className={styles.textLink}
                  to={projectMigrationPath(projectId, item.id)}
                  state={migrationReviewHistoryState}
                >
                  {entry.actionLabel} <ArrowRightOutlined aria-hidden />
                </Link>
              </li>
            )
          })}
        </ul>
      ) : (
        !model.historyError && (
          <div className={styles.inlineState} role="status">
            {model.runs.isPending && <Spin size="small" />}
            {model.runs.isPending ? '正在加载迁移运行' : '还没有发起过 AI 迁移'}
          </div>
        )
      )}
      {history && history.total > history.pageSize ? (
        <Pagination
          className={styles.pagination}
          current={model.page + 1}
          pageSize={history.pageSize}
          showSizeChanger={false}
          total={history.total}
          onChange={(page) => model.setPage(page - 1)}
        />
      ) : null}
    </section>
  )
}
