import { useQuery } from '@tanstack/react-query'
import { Alert, Button } from 'antd'

import { getMigrationOptimizationArtifactDownloadUrl } from '@/api/project/ai-migration'
import { getOptimizationDiff } from '@/api/project/ai-migration'
import type {
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationSourcePublication
} from '@/types/project/ai-migration'

import ArtifactDownload from '../../components/ArtifactDownload'
import { stageLaunchError } from '../../components/VerificationPanel/presentation'
import { verificationLabel } from '../../components/VerificationPanel/presentation'
import { projectQueryKeys as keys } from '../../queryKeys'
import { findActiveOptimization } from '../runs'
import type { MigrationStages } from '../useMigrationStages'
import { useOptimizationResult } from '../useStageResults'
import OptimizationConclusion from './OptimizationConclusion'
import OptimizeReview from './OptimizeReview'
import StageResults, { StageHistoryEntry } from './StageResults'
import {
  optimizationPresentation,
  verificationPrerequisite,
  type VerificationVersion
} from './workflowPresentation'

import styles from '../index.module.scss'
import details from './StageConclusions.module.scss'

/**
 * 发布状态提示（修订 2：优化/验证收尾自动发布进项目源码管理）。
 * PUBLISHED → 已发布待基线确认；分叉/失败 → 自然语言原因；其余状态不渲染。
 */
function PublicationNotice({ publication }: { publication: AiMigrationSourcePublication }) {
  if (publication.status === 'PUBLISHED') {
    return (
      <p className={styles.verifyStats} data-status="success">
        优化代码已发布到项目源码（{publication.projectCommit?.slice(0, 8) ?? ''}
        ），请在源码管理确认基线后生效。
      </p>
    )
  }
  if (publication.status === 'FAST_FORWARD_BLOCKED') {
    return (
      <p className={styles.verifyStats} role="status">
        项目源码已前进，优化未自动发布（基于旧源码）；可下载优化报告与代码副本手工采纳。
      </p>
    )
  }
  if (publication.status === 'PUBLISH_FAILED') {
    return (
      <p className={styles.verifyStats} role="status">
        优化落盘成功，但发布到项目源码失败{publication.reason ? `：${publication.reason}` : ''}
        ；可在源码管理手动处理。
      </p>
    )
  }
  return null
}
function useOptimizationDiff(projectId: string, latest?: AiMigrationOptimization) {
  const optimizeSucceeded = latest?.status === 'SUCCEEDED'
  return useQuery({
    queryKey: keys.aiMigrationOptimizeDiff(projectId, latest?.id ?? ''),
    queryFn: ({ signal }) => getOptimizationDiff(latest!.id, signal),
    enabled: optimizeSucceeded && Boolean(latest?.summary?.appliedCommit),
    staleTime: Infinity,
    retry: false
  })
}

function OptimizationInput({ record }: { record: AiMigrationOptimization }) {
  if (!record.verifyRunId && !record.summary?.verifiedHead) return null
  return (
    <p className={details.muted}>
      {record.verifyRunId && (
        <>
          关联验证 <code title={record.verifyRunId}>{record.verifyRunId.slice(0, 8)}</code>
        </>
      )}
      {record.summary?.verifiedHead && (
        <>
          {' '}
          {record.verifyRunId && '· '}优化输入{' '}
          <code title={record.summary.verifiedHead}>{record.summary.verifiedHead.slice(0, 8)}</code>
        </>
      )}
    </p>
  )
}

function OptimizeSummary({ optimization }: { optimization: AiMigrationOptimization }) {
  const state = useOptimizationResult(optimization)
  const diff = useOptimizationDiff(optimization.projectId, optimization)
  const view = optimizationPresentation(
    optimization,
    state.query.data,
    state.available && state.query.isPending
  )
  return (
    <section>
      <h4>{view.label}</h4>
      <OptimizationInput record={optimization} />
      {diff.isError && (
        <Alert
          type="warning"
          title="优化差异读取失败"
          action={<Button onClick={() => void diff.refetch()}>重试</Button>}
        />
      )}
      {diff.data?.hasDiff && diff.data.patch?.trim() && (
        <details className={details.extra}>
          <summary>查看优化补丁 · {optimization.summary?.appliedCommit?.slice(0, 8)}</summary>
          <pre className={details.raw}>{diff.data.patch}</pre>
        </details>
      )}
      {optimization.summary?.failureReason && (
        <p role="alert">{optimization.summary.failureReason}</p>
      )}
      <OptimizationConclusion record={optimization} state={state} />
      {optimization.summary?.sourcePublication && (
        <PublicationNotice publication={optimization.summary.sourcePublication} />
      )}
      {state.available && (
        <ArtifactDownload href={getMigrationOptimizationArtifactDownloadUrl(optimization.id)}>
          下载优化结果
        </ArtifactDownload>
      )}
    </section>
  )
}

export default function OptimizationPanel({
  projectId,
  migrationRun: run,
  stages,
  currentHead,
  prerequisiteVersion = 'unknown',
  onOpenEditor
}: {
  projectId: string
  migrationRun: AiMigrationRun
  currentHead?: string
  prerequisiteVersion?: VerificationVersion
  stages: MigrationStages
  /** 打开人工编辑器（导航到 run 详情页 ?view=editor）；未传则不显示编辑入口 */
  onOpenEditor?: () => void
}) {
  const optimizationsQuery = stages.optimization
  const optimizations = optimizationsQuery.data
  const activeOptimize = findActiveOptimization(optimizations)
  const latest = activeOptimize ?? optimizations?.[0]
  const state = stages.optimizationResult
  const result = state.query.data
  const view =
    latest && optimizationPresentation(latest, result, state.available && state.query.isPending)
  const launchFailed = stages.failure === 'optimize'
  const launch = stages.launchOptimization
  const launchError = launchFailed
    ? stageLaunchError(stages.launchError, '性能优化发起失败，请稍后重试。')
    : undefined
  const optimizeSucceeded = latest?.status === 'SUCCEEDED' && !activeOptimize
  // summary 态的变更文件卡：与审查模式同源（optimize-diff 补丁），仅在有落盘时查询
  const diffQuery = useOptimizationDiff(projectId, latest)
  const prerequisite = stages.prerequisite
  const input = prerequisite?.summary?.verifyEndHead ?? prerequisite?.summary?.verifiedHead
  const warning =
    prerequisite &&
    verificationPrerequisite(prerequisite, stages.verification.data?.[0]?.id, prerequisiteVersion)
  const next = prerequisite &&
    stages.canLaunch &&
    (!latest || warning || latest.verifyRunId !== prerequisite.id) && (
      <div className={details.note}>
        <p>
          {latest ? '重新优化' : '本次优化'}将关联验证{' '}
          <code title={prerequisite.id}>{prerequisite.id.slice(0, 8)}</code>（
          {verificationLabel(prerequisite)}）
          {input && (
            <>
              {' '}
              · 验证版本 <code title={input}>{input.slice(0, 8)}</code>
            </>
          )}
          {currentHead && currentHead !== input && (
            <>
              {' '}
              · 当前版本 <code title={currentHead}>{currentHead.slice(0, 8)}</code>
              {prerequisiteVersion === 'current' && '（仅更新验证报告）'}
            </>
          )}
        </p>
        {warning && (
          <p className={details.warning} role="status">
            {warning}
          </p>
        )}
      </div>
    )
  const optimizePatch =
    optimizeSucceeded && diffQuery.data?.hasDiff ? (diffQuery.data.patch ?? undefined) : undefined
  return (
    // panelScope：与 VerificationPanel 同理——宿主无 .root 祖先，共享样式依赖该分支命中。
    // 审查态下面板收起底部边线（工作区即唯一主体，与第①步审查态一致）。
    <div className={styles.panelScope}>
      <section className={styles.verification} aria-label="AI 性能优化">
        {!latest && (
          <div className={styles.verifyHeader}>
            <h3>AI 性能优化</h3>
            {!optimizationsQuery.isPending &&
              run.status === 'SUCCEEDED' &&
              stages.prerequisite &&
              (stages.canLaunch || launch.isPending) && (
                <Button
                  type="primary"
                  loading={launch.isPending}
                  onClick={() => launch.mutate(undefined)}
                >
                  发起性能优化
                </Button>
              )}
          </div>
        )}
        {launchError ? <Alert type="error" title={launchError} showIcon /> : null}
        {optimizationsQuery.isPending ? (
          <p className={styles.verifyEmpty} role="status">
            正在读取性能优化记录
          </p>
        ) : optimizationsQuery.isError ? (
          <p className={styles.verifyEmpty} role="status">
            性能优化记录读取失败。
            <Button onClick={() => void optimizationsQuery.refetch()}>重新读取优化记录</Button>
          </p>
        ) : latest && view ? (
          <>
            <StageResults
              key={latest.id}
              name="AI 性能优化"
              record={latest}
              onRefresh={() => void optimizationsQuery.refetch()}
              label={view.label}
              passed={view.status === 'finish'}
              failed={view.status === 'error'}
              stats={
                result?.hotspots.length ? '共分析 ' + result.hotspots.length + ' 个热点' : undefined
              }
              downloads={
                state.available
                  ? [
                      {
                        label: '性能优化结果（optimize_result.json）',
                        href: getMigrationOptimizationArtifactDownloadUrl(latest.id)
                      }
                    ]
                  : []
              }
              onEdit={onOpenEditor}
              launchNotice={next}
              actions={
                stages.prerequisite &&
                (stages.canLaunch || launch.isPending) && (
                  <Button loading={launch.isPending} onClick={() => launch.mutate(undefined)}>
                    重新优化
                  </Button>
                )
              }
              patch={optimizePatch}
              review={
                optimizePatch
                  ? (path) => (
                      <OptimizeReview
                        initialPath={path}
                        optimization={latest}
                        hotspots={result?.hotspots}
                        patchText={optimizePatch}
                      />
                    )
                  : undefined
              }
              history={
                optimizations &&
                optimizations.length > 1 && (
                  <section aria-label="优化历史">
                    <h4>优化历史</h4>
                    {optimizations.slice(1).map((row) => (
                      <StageHistoryEntry
                        key={row.id}
                        record={row}
                        name="AI 性能优化"
                        label={
                          row.status === 'SUCCEEDED'
                            ? '优化记录'
                            : optimizationPresentation(row).label
                        }
                      >
                        <OptimizeSummary optimization={row} />
                      </StageHistoryEntry>
                    ))}
                  </section>
                )
              }
            >
              <OptimizationInput record={latest} />
              <OptimizationConclusion record={latest} state={state} />
              {diffQuery.isError && (
                <Alert
                  type="error"
                  title="优化差异读取失败"
                  action={<Button onClick={() => void diffQuery.refetch()}>重试</Button>}
                />
              )}
            </StageResults>
          </>
        ) : (
          next || <p className={styles.verifyEmpty}>尚未发起性能优化</p>
        )}
      </section>
    </div>
  )
}
