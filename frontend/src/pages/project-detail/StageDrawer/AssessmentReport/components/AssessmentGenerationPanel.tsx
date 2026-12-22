import {
  type ReactNode,
  type Ref,
  useEffect,
  useImperativeHandle,
  useLayoutEffect,
  useState
} from 'react'
import { AppstoreOutlined, BookOutlined, ExperimentOutlined, SwapOutlined } from '@ant-design/icons'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, Button, Modal, Radio } from 'antd'

import {
  getProjectEvaluationReportDownloadUrl,
  getProjectEvaluationReports
} from '@/api/project/assessment-report'
import ContentState from '@/components/ContentState'
import PrerequisiteIcon from '@/components/StateNotice/PrerequisiteIcon'
import type { AssessmentMode, AssessmentSourceType } from '@/types/project/assessment-review'

import { assessmentReviewQueryKeys } from '../../../assessmentReviewQueryKeys'
import TaskLogLink from '../../../components/TaskLogLink'
import { projectQueryKeys } from '../../../queryKeys'
import PreviousAnalysis from '../../components/PreviousAnalysis'
import StageExecution from '../../components/StageExecution'
import StageStateNotice from '../../components/StageStateNotice'
import TaskExecutionRecord from '../../components/TaskExecutionRecord'
import {
  isReportAiResourceFailure,
  reportGenerationFailureText,
  reportResourceLimitDetails
} from '../generationPresentation'
import { useAssessmentGeneration } from '../useAssessmentGeneration'
import AssessmentReviewBrowser from './AssessmentReviewBrowser'
import HistoricalAssessmentReport from './HistoricalAssessmentReport'
import ReportMigrationSummary from './ReportMigrationSummary'

import setupStyles from './AssessmentGenerationPanel.module.scss'
import styles from './AssessmentWorkspace.module.scss'

type AnalysisSourceType = Exclude<AssessmentSourceType, 'AI_MIGRATION_RESULT'>

const sourceNames: Record<AnalysisSourceType, string> = {
  KB_FINDING: '知识库扫描',
  DEPENDENCY_RESULT: '依赖分析',
  FLOATING_POINT_FINDING: '浮点分析',
  MEMORY_ORDER_FINDING: '强弱内存序分析'
}

const sourceIcons = {
  KB_FINDING: BookOutlined,
  DEPENDENCY_RESULT: AppstoreOutlined,
  FLOATING_POINT_FINDING: ExperimentOutlined,
  MEMORY_ORDER_FINDING: SwapOutlined
}

export default function AssessmentGenerationPanel({
  projectId,
  active,
  regenerateOnOpen,
  onConfirmedChange,
  onReportVisibleChange,
  onFooterChange,
  onManualRepair,
  onOpenSource,
  onOpenKnowledgeBase,
  refreshRef
}: {
  projectId: string
  active: boolean
  regenerateOnOpen?: boolean
  onConfirmedChange: (confirmed: boolean) => void
  onReportVisibleChange?: (available: boolean) => void
  onFooterChange?: (footer: ReactNode) => void
  onManualRepair?: () => void
  onOpenSource?: () => void
  onOpenKnowledgeBase?: () => void
  refreshRef?: Ref<() => void>
}) {
  const generation = useAssessmentGeneration(projectId, active)
  const queryClient = useQueryClient()
  const [expandedReportId, setExpandedReportId] = useState<string>()
  const [chosenMode, setChosenMode] = useState<AssessmentMode>()
  const [regenerating, setRegenerating] = useState(Boolean(regenerateOnOpen))
  const ready = generation.readiness.data
  const assignment = generation.modelAssignments.data?.find(
    (item) => item.stage === 'REPORT_AI_REVIEW'
  )
  const configured = Boolean(assignment?.modelProfileId && assignment?.agentRuntimeId)
  const report = generation.report.data
  const mode = chosenMode ?? ready?.recommendedMode ?? 'STANDARD'
  const { status, submittedRun, baselinePending, baselineUnavailable } = generation
  const latestReport = generation.latest.data?.currentReport
  const currentRun =
    baselineUnavailable ||
    (ready?.sourceRevisionId && latestReport?.sourceRevisionId !== ready.sourceRevisionId)
      ? undefined
      : latestReport
  const hasCurrentReport = Boolean(currentRun)
  const changingReport = generation.busy || generation.publishing
  const workspace = ready?.sourceWorkspace
  const newBaselineConfirmed =
    workspace?.state === 'READY' &&
    Boolean(
      workspace.initialCommit &&
      workspace.baselineCommit &&
      workspace.baselineCommit !== workspace.initialCommit
    )
  const showPreviousReport = !hasCurrentReport && !newBaselineConfirmed && !changingReport
  const previousReportQuery = useQuery({
    queryKey: projectQueryKeys.recentSuccessfulAssessment(projectId),
    queryFn: () =>
      getProjectEvaluationReports(projectId, {
        status: 'SUCCEEDED',
        sortBy: 'generatedAt',
        sortDirection: 'desc',
        page: 1,
        pageSize: 1
      }),
    enabled: active && Boolean(projectId && generation.latest.data) && showPreviousReport
  })
  const previousReport = previousReportQuery.data?.items.find((item) => item.status === 'SUCCEEDED')
  const failed =
    !changingReport &&
    (!submittedRun?.sourceRevisionId ||
      submittedRun.sourceRevisionId === ready?.sourceRevisionId) &&
    ['FAILED', 'CANCELLED', 'TIMEOUT'].includes(status ?? '')
  const task = generation.task.data
  const failedTask = failed && task?.status === status ? task : undefined
  const failureMessage = reportGenerationFailureText(
    failedTask?.errorMessage?.trim() || failedTask?.message,
    failedTask?.errorCode
  )
  const resourceFailure = isReportAiResourceFailure(failedTask)
  const failureDetails = resourceFailure
    ? reportResourceLimitDetails(failedTask?.diagnostics)
    : null
  const switchToStandard =
    resourceFailure && generation.canGenerate('STANDARD') && chosenMode !== 'STANDARD'
  const chooseStandard = () => {
    setChosenMode('STANDARD')
    if (currentRun) setRegenerating(true)
  }
  const waitingForNewBaselineAnalysis = newBaselineConfirmed && !ready?.canGenerateStandard
  const previousResult =
    showPreviousReport && previousReport ? (
      <PreviousAnalysis
        title="最近一次成功评估"
        expanded={expandedReportId === previousReport.id}
        onToggle={() =>
          setExpandedReportId(
            expandedReportId === previousReport.id ? undefined : previousReport.id
          )
        }
      >
        <HistoricalAssessmentReport
          key={previousReport.id}
          reportId={previousReport.id}
          projectId={projectId}
          initialReport={previousReport}
          active={active}
        />
      </PreviousAnalysis>
    ) : null
  useImperativeHandle(refreshRef, () => () => {
    void generation.refresh()
    void queryClient.invalidateQueries({
      queryKey: projectQueryKeys.recentSuccessfulAssessment(projectId)
    })
    if (previousResult && previousReport) {
      void queryClient.invalidateQueries({
        queryKey: projectQueryKeys.evaluationReport(previousReport.id)
      })
      void queryClient.invalidateQueries({
        queryKey: assessmentReviewQueryKeys.report(previousReport.id)
      })
    }
  })
  const submittedBaseline =
    submittedRun?.sourceRevisionId === workspace?.baselineRevisionId
      ? workspace?.baselineCommit || submittedRun?.sourceRevisionId
      : submittedRun?.sourceRevisionId
  const baselineNotice = baselineUnavailable ? (
    <StageStateNotice
      align="start"
      startup
      variant="prerequisite"
      title={baselinePending ? '有新提交待确认' : '分析基线暂不可用'}
      description={
        baselinePending
          ? '请在源码管理中将最新提交确认为分析基线。新基线的分析结果就绪后，即可生成报告。'
          : (ready?.sourceBaseline?.details?.message ??
            workspace?.reason ??
            '请在源码管理中检查当前分析基线。')
      }
      primaryActionInHeader
      primaryAction={onOpenSource ? { label: '前往源码管理', onClick: onOpenSource } : undefined}
    />
  ) : null
  useEffect(() => {
    onConfirmedChange(false)
  }, [onConfirmedChange])
  const reportVisible = !changingReport && (hasCurrentReport || Boolean(previousResult))
  useLayoutEffect(() => {
    onReportVisibleChange?.(reportVisible)
  }, [reportVisible, onReportVisibleChange])
  const choices = (
    <div className={setupStyles.modeChoices}>
      <h3>报告生成方式</h3>
      <Radio.Group
        aria-label="报告生成方式"
        value={mode}
        onChange={(event) => setChosenMode(event.target.value as AssessmentMode)}
      >
        <Radio value="STANDARD" aria-label="普通报告">
          <span className={setupStyles.modeTitle}>普通报告</span>
          <span className={setupStyles.modeDescription}>汇总原始扫描发现，保留人工复核。</span>
        </Radio>
        <Radio value="AI_ENHANCED" aria-label="AI 增强报告">
          <span className={setupStyles.modeTitle}>
            AI 增强报告
            {ready?.aiBlockers?.length ? <small>暂不可用</small> : null}
          </span>
          <span className={setupStyles.modeDescription}>
            AI 结合源码复核扫描结果，生成建议，由你决定是否采纳。
          </span>
        </Radio>
      </Radio.Group>
      {mode === 'AI_ENHANCED' ? (
        <div className={setupStyles.modelNote}>
          <p>
            {ready?.aiBlockers?.length
              ? ready.aiBlockers.map((blocker) => blocker.message).join('；')
              : '将使用以下模型与 Agent 执行本次复核。'}
          </p>
          {configured ? (
            <p>
              <span>
                模型：{assignment?.modelProfile?.name ?? '已绑定 Profile'}
                {assignment?.modelProfile?.model ? `（${assignment.modelProfile.model}）` : ''}
              </span>
              <br />
              <span>Agent：{assignment?.agentRuntime?.name ?? '已绑定 Agent'}</span>
            </p>
          ) : null}
          {generation.modelAssignments.isPending ? (
            <p>正在读取模型与 Agent 配置…</p>
          ) : generation.modelAssignments.isError ? (
            <p>配置详情暂时读取失败，请前往模型配置查看。</p>
          ) : null}
          <Button type="link" size="small" href="/settings/models#REPORT_AI_REVIEW-title">
            {generation.modelAssignments.isError
              ? '查看配置'
              : configured
                ? '修改配置'
                : generation.modelAssignments.isPending
                  ? '查看配置'
                  : '立即配置'}
          </Button>
        </div>
      ) : null}
    </div>
  )
  const submit = async () => {
    const created = await generation.generate(mode)
    if (created) setRegenerating(false)
  }
  const generationTaskId =
    submittedRun && 'taskId' in submittedRun ? submittedRun.taskId : undefined
  const executionInputs =
    submittedRun?.mode || submittedBaseline ? (
      <dl className={setupStyles.taskSummary}>
        {submittedRun?.mode ? (
          <div>
            <dt>本次生成方式</dt>
            <dd>{submittedRun.mode === 'AI_ENHANCED' ? 'AI 增强报告' : '普通报告'}</dd>
          </div>
        ) : null}
        {submittedBaseline ? (
          <div>
            <dt>分析基线</dt>
            <dd>
              <code title={submittedBaseline}>{submittedBaseline.slice(0, 8)}</code>
            </dd>
          </div>
        ) : null}
        {generationTaskId ? (
          <div>
            <dt>任务日志</dt>
            <dd>
              <TaskLogLink projectId={projectId} taskId={generationTaskId} label="查看日志" />
            </dd>
          </div>
        ) : null}
      </dl>
    ) : undefined
  const generationFeedback = (
    <>
      {generation.publishing ? (
        <StageStateNotice
          align="start"
          compact
          workflowPhase
          title="正在载入新报告"
          variant="processing"
        />
      ) : changingReport ? (
        <StageExecution
          projectId={projectId}
          taskId={generationTaskId}
          traceEnabled={active && submittedRun?.mode === 'AI_ENHANCED'}
          showLogAction={false}
          task={task}
          status={status}
          title={currentRun ? '正在重新生成评估报告' : '正在生成评估报告'}
          metadata={executionInputs}
          waitingMessage={
            submittedRun?.mode === 'AI_ENHANCED'
              ? '将结合源码复核扫描结果，生成 AI 建议。'
              : '正在汇总分析结果并整理问题依据，请稍候。'
          }
          onRefresh={() => void generation.refresh()}
        />
      ) : null}
      {generation.task.isError ? (
        <ContentState kind="error" description="任务状态暂时不可用，请重试读取。">
          <Button onClick={() => void generation.task.refetch()}>重试任务状态</Button>
        </ContentState>
      ) : null}
    </>
  )
  const generateButton = (
    <Button type="primary" disabled={!generation.canGenerate(mode)} onClick={() => void submit()}>
      生成评估报告
    </Button>
  )
  const failureNotice =
    failed && !baselineUnavailable ? (
      <StageExecution
        projectId={projectId}
        taskId={generationTaskId}
        traceEnabled={active && submittedRun?.mode === 'AI_ENHANCED'}
        showLogAction={false}
        task={failedTask}
        status={status}
        metadata={executionInputs}
        failure={{
          title: '最近一次报告生成未成功',
          reason: (
            <>
              <div>{failureMessage}</div>
              {failureDetails ? <div>{failureDetails}</div> : null}
              {currentRun ? <div>上一份成功报告仍可查看和下载。</div> : null}
            </>
          ),
          action: switchToStandard ? (
            <Button type="primary" onClick={chooseStandard}>
              切换普通报告
            </Button>
          ) : generation.canGenerate(mode) && !currentRun ? (
            generateButton
          ) : undefined
        }}
      />
    ) : null
  if (generation.loading)
    return <ContentState kind="loading" description="正在读取报告与生成资格" />
  if (generation.invalidReadiness || generation.readiness.isError || generation.latest.isError) {
    return (
      <ContentState kind="error" description="报告生成条件读取失败，请重新加载。">
        <Button onClick={() => void generation.refresh()}>重新加载</Button>
      </ContentState>
    )
  }
  if (!currentRun || changingReport) {
    if (changingReport || baselineNotice) {
      return (
        <section
          aria-label="结果评估入口"
          className={setupStyles.setup}
          data-report-visible={reportVisible || undefined}
          data-generating={changingReport || undefined}
          data-baseline-blocked={Boolean(baselineNotice) || undefined}
        >
          {baselineNotice}
          {changingReport ? generationFeedback : null}
          {previousResult}
        </section>
      )
    }
    const analysisSources =
      ready?.sources.filter(
        (source): source is typeof source & { type: AnalysisSourceType } =>
          source.type !== 'AI_MIGRATION_RESULT'
      ) ?? []
    return (
      <section
        aria-label="结果评估入口"
        className={setupStyles.setup}
        data-report-visible={reportVisible || undefined}
      >
        <StageStateNotice
          startup
          title={
            waitingForNewBaselineAnalysis
              ? '等待新基线的分析结果'
              : !ready?.canGenerateStandard
                ? '当前基线暂无可用分析结果'
                : mode === 'AI_ENHANCED' && !ready.canGenerateAi
                  ? 'AI 增强报告暂不可用'
                  : newBaselineConfirmed
                    ? '为新基线生成评估报告'
                    : '可以生成评估报告'
          }
          description={
            !ready?.canGenerateStandard
              ? '完成任一项分析后即可生成报告。'
              : mode === 'AI_ENHANCED' && !ready.canGenerateAi
                ? '可切换为普通报告，或在报告生成方式中查看所需配置。'
                : generation.preview.data
                  ? `本次候选共 ${generation.preview.data.total} 项，可生成当前版本报告。`
                  : '当前基线已有可用的分析结果。'
          }
          variant={
            (mode === 'AI_ENHANCED' ? ready?.canGenerateAi : ready?.canGenerateStandard)
              ? 'ready'
              : 'prerequisite'
          }
          headerAction={
            failureNotice ? undefined : !ready?.canGenerateStandard && onOpenKnowledgeBase ? (
              <Button type="primary" onClick={onOpenKnowledgeBase}>
                前往知识库扫描
              </Button>
            ) : mode === 'AI_ENHANCED' && ready?.canGenerateStandard && !ready.canGenerateAi ? (
              <Button type="primary" onClick={chooseStandard}>
                切换普通报告
              </Button>
            ) : (
              generateButton
            )
          }
        />
        <div className={setupStyles.setupLayout}>
          <section className={setupStyles.sources} aria-label="本次可用的分析结果">
            <div className={setupStyles.sectionHeading}>
              <h3>本次可用的分析结果</h3>
              <span>已有 {analysisSources.filter((source) => source.available).length} 项可用</span>
            </div>
            <ul className={setupStyles.sourceList}>
              {analysisSources.map((source) => {
                const Icon = sourceIcons[source.type]
                return (
                  <li
                    key={source.type}
                    className={source.available ? setupStyles.sourceReady : undefined}
                  >
                    <span className={setupStyles.sourceIcon}>
                      <Icon aria-hidden />
                    </span>
                    <span className={setupStyles.sourceName}>{sourceNames[source.type]}</span>
                    <span className={setupStyles.sourceStatus}>
                      <PrerequisiteIcon ready={source.available} optional />{' '}
                      {source.available ? '已完成' : '未就绪'}
                      {source.available && typeof source.candidateCount === 'number'
                        ? ` · ${source.candidateCount} 项候选`
                        : null}
                    </span>
                  </li>
                )
              })}
            </ul>
            <p className={setupStyles.sourceHint}>分析已完成且零发现时，也可生成报告。</p>
          </section>
          {choices}
        </div>
        {ready?.canGenerateStandard && generation.preview.isError ? (
          <Alert
            showIcon
            type="warning"
            title="候选预览暂时读取失败"
            action={
              <Button size="small" onClick={() => void generation.preview.refetch()}>
                重试预览
              </Button>
            }
          />
        ) : null}
        {generationFeedback}
        {failureNotice}
        {previousResult}
      </section>
    )
  }

  return (
    <div className={styles.workspace}>
      <header className={setupStyles.reportHeader} aria-label="报告操作">
        <h2>报告与问题清单</h2>
        <span className={setupStyles.reportId} title={currentRun.reportId}>
          #{currentRun.reportId.slice(0, 8)}
        </span>
        <div className={setupStyles.reportActions}>
          <span>{currentRun.mode === 'AI_ENHANCED' ? 'AI 增强报告已生成' : '普通报告已生成'}</span>
          {currentRun.mode === 'AI_ENHANCED' && currentRun.enhancementSummary ? (
            <span title="按生成时的建议统计，包含已处理的建议">
              AI 建议 · 保留 {currentRun.enhancementSummary.counts.KEEP} · 排除{' '}
              {currentRun.enhancementSummary.counts.REMOVE} · 调整{' '}
              {currentRun.enhancementSummary.counts.ADJUST}
            </span>
          ) : null}
          {report ? (
            <>
              <Button
                type="link"
                size="small"
                href={getProjectEvaluationReportDownloadUrl(report.id, 'HTML')}
                target="_blank"
                rel="noopener noreferrer"
              >
                下载 HTML
              </Button>
              <Button
                type="link"
                size="small"
                href={getProjectEvaluationReportDownloadUrl(report.id, 'JSON')}
                target="_blank"
                rel="noopener noreferrer"
              >
                下载 JSON
              </Button>
            </>
          ) : null}
          {!baselineUnavailable && !switchToStandard ? (
            <Button type="link" onClick={() => setRegenerating(true)}>
              重新生成报告
            </Button>
          ) : null}
        </div>
      </header>
      {generationFeedback}
      {failureNotice}
      {active && !changingReport && currentRun.taskId ? (
        <TaskExecutionRecord
          key={currentRun.taskId}
          projectId={projectId}
          taskId={currentRun.taskId}
          task={task?.id === currentRun.taskId && task.status === 'SUCCEEDED' ? task : undefined}
          status="SUCCEEDED"
          finishedAt={report?.generatedAt}
          traceEnabled={
            currentRun.mode === 'AI_ENHANCED' && currentRun.aiSummary?.execution !== 'NOT_REQUIRED'
          }
          logLabel="生成日志"
        />
      ) : null}
      {generation.report.isPending ? (
        <ContentState kind="loading" description="正在读取固定报告" />
      ) : generation.report.isError ? (
        <ContentState kind="error" description="报告详情读取失败。">
          <Button onClick={() => void generation.report.refetch()}>重新读取报告</Button>
        </ContentState>
      ) : report ? (
        <>
          {report.artifacts?.some(
            (artifact) => artifact.artifactType === 'MIGRATION_REPORT_JSON'
          ) && projectId ? (
            <ReportMigrationSummary
              key={`migration-summary:${report.id}`}
              projectId={projectId}
              reportId={report.id}
            />
          ) : null}
          <AssessmentReviewBrowser
            key={report.id}
            projectId={projectId}
            active={active}
            showSuggestions={currentRun.mode === 'AI_ENHANCED'}
            readOnly={false}
            reportId={report.id}
            sourceRevisionId={report.sourceRevisionId}
            onFooterChange={onFooterChange}
            onConfirmedChange={onConfirmedChange}
            onManualRepair={onManualRepair}
            currentFixList={generation.latest.data?.currentFixList}
            qualificationFresh={
              active &&
              !generation.latest.isFetching &&
              !generation.latest.isError &&
              generation.latest.data?.freshness === 'CURRENT'
            }
            onDraftChange={() => generation.refresh()}
          />
        </>
      ) : null}
      <Modal
        open={regenerating && !baselineUnavailable}
        title="重新生成评估报告"
        okText="生成评估报告"
        confirmLoading={generation.busy}
        okButtonProps={{ disabled: !generation.canGenerate(mode) }}
        onCancel={() => setRegenerating(false)}
        onOk={() => void submit()}
      >
        {choices}
      </Modal>
    </div>
  )
}
