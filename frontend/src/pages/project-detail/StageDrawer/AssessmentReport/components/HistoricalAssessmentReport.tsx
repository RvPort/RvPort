import { useId, useState } from 'react'
import { DownOutlined, UpOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Button, Tag } from 'antd'

import {
  getProjectEvaluationReport,
  getProjectEvaluationReportDownloadUrl
} from '@/api/project/assessment-report'
import ContentState from '@/components/ContentState'
import type { ProjectEvaluationReport } from '@/types/project'
import { formatDateTime } from '@/utils/display'

import { useProjectTaskEventsConnected } from '../../../projectTaskEventConnection'
import { projectQueryKeys } from '../../../queryKeys'
import TaskExecutionRecord from '../../components/TaskExecutionRecord'
import { isStageActive } from '../../stagePresentation'
import AssessmentReviewBrowser from './AssessmentReviewBrowser'
import ReportConfirmationHistory from './ReportConfirmationHistory'
import ReportMigrationSummary from './ReportMigrationSummary'

import styles from './HistoricalAssessmentReport.module.scss'

export default function HistoricalAssessmentReport({
  reportId,
  projectId,
  initialReport,
  active
}: {
  reportId: string
  projectId?: string
  initialReport?: ProjectEvaluationReport
  active: boolean
}) {
  const eventsConnected = useProjectTaskEventsConnected(projectId ?? '')
  const confirmationsId = useId()
  const [showConfirmations, setShowConfirmations] = useState(false)
  const report = useQuery({
    queryKey: projectQueryKeys.evaluationReport(reportId),
    queryFn: () => getProjectEvaluationReport(reportId),
    enabled: active,
    refetchInterval: (query) =>
      !eventsConnected && isStageActive(query.state.data?.status) ? 15000 : false,
    initialData: initialReport
  })
  if (report.isPending) return <ContentState kind="loading" description="正在读取报告记录" />
  if (report.isError || !report.data)
    return (
      <ContentState kind="error" description="报告记录加载失败">
        <Button onClick={() => void report.refetch()}>重新加载</Button>
      </ContentState>
    )
  const data = report.data
  if (projectId && data.projectId && data.projectId !== projectId)
    return <ContentState kind="error" description="此报告不属于当前项目。" />
  const execution =
    active && data.taskId ? (
      <TaskExecutionRecord
        key={data.taskId}
        projectId={projectId ?? data.projectId}
        taskId={data.taskId}
        status={data.status}
        finishedAt={data.generatedAt}
        traceEnabled={
          data.review?.mode
            ? data.review.mode === 'AI_ENHANCED' &&
              data.review.aiSummary?.execution !== 'NOT_REQUIRED'
            : data.useAiEnhancement === true
        }
        logLabel="生成日志"
        onRefresh={() => void report.refetch()}
      />
    ) : null
  if (data.status !== 'SUCCEEDED')
    return execution ?? <ContentState kind="empty" description="暂无执行记录" />
  return (
    <section aria-label="历史报告只读详情">
      <header className={styles.header}>
        <div className={styles.identity}>
          <div className={styles.title}>
            <h3>评估报告</h3>
            <Tag>只读</Tag>
          </div>
          <div className={styles.metadata}>
            <span>
              报告 <code title={data.id}>#{data.id.slice(0, 8)}</code>
            </span>
            {data.sourceGitCommit ? (
              <span>
                分析基线{' '}
                <code title={data.sourceGitCommit}>{data.sourceGitCommit.slice(0, 8)}</code>
              </span>
            ) : null}
            {data.generatedAt ? (
              <time dateTime={data.generatedAt}>{formatDateTime(data.generatedAt)}</time>
            ) : null}
          </div>
        </div>
        <div className={styles.actions}>
          <Button type="text" href={getProjectEvaluationReportDownloadUrl(data.id, 'HTML')}>
            下载 HTML
          </Button>
          <Button type="text" href={getProjectEvaluationReportDownloadUrl(data.id, 'JSON')}>
            下载 JSON
          </Button>
          <Button
            type="text"
            aria-controls={confirmationsId}
            aria-expanded={showConfirmations}
            icon={showConfirmations ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
            iconPlacement="end"
            onClick={() => setShowConfirmations(!showConfirmations)}
          >
            确认记录
          </Button>
        </div>
      </header>
      <div className={styles.confirmations} id={confirmationsId} hidden={!showConfirmations}>
        {showConfirmations ? (
          <ReportConfirmationHistory key={reportId} reportId={reportId} active={active} />
        ) : null}
      </div>
      {execution}
      {data.artifacts?.some((artifact) => artifact.artifactType === 'MIGRATION_REPORT_JSON') &&
      projectId ? (
        <ReportMigrationSummary
          key={`migration-summary:${data.id}`}
          projectId={projectId}
          reportId={data.id}
        />
      ) : null}
      <AssessmentReviewBrowser
        key={reportId}
        reportId={reportId}
        projectId={projectId}
        showSuggestions={data.review?.mode !== 'STANDARD'}
        sourceRevisionId={data.sourceRevisionId}
        active={active}
        readOnly
      />
    </section>
  )
}
