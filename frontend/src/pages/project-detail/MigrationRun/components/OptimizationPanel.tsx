import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, Button } from 'antd'

import {
  createMigrationOptimization,
  getMigrationOptimizationArtifactDownloadUrl,
  getMigrationOptimizations} from '@/api/project/ai-migration'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type {
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationSourcePublication
} from '@/types/project/ai-migration'
import { formatDateTime } from '@/utils/display'

import { projectQueryKeys as keys } from '../../queryKeys'
import { TaskLogPanel } from '../../StageDrawer/components/TaskLogPanel'
import { findActiveOptimization } from '../runs'
import FileReview from './FileReview'
import FileTree from './FileTree'
import OptimizeReview from './OptimizeReview'
// 静态引用 FileReview/FileTree：其 CSS Module（index.module.scss 的产物）被归到 FileReview chunk，
// 面板自身在未进入审查模式时不加载该 chunk 会裸样式。静态 import 让 CSS 随面板 chunk 一起加载。
void FileReview
void FileTree


import styles from '../index.module.scss'

const optimizeStatusLabels = {
  PENDING: '排队中',
  RUNNING: '优化进行中',
  SUCCEEDED: '优化完成',
  FAILED: '优化失败',
  CANCELLED: '已取消',
  TIMEOUT: '执行超时'
} as const

/**
 * 发布状态提示（修订 2：优化/验证收尾自动发布进项目源码管理）。
 * PUBLISHED → 已发布待基线确认；分叉/失败 → 自然语言原因；其余状态不渲染。
 */
export function PublicationNotice({ publication }: { publication: AiMigrationSourcePublication }) {
  if (publication.status === 'PUBLISHED') {
    return (
      <p className={styles.verifyStats} data-status="success">
        优化代码已发布到项目源码（{publication.projectCommit?.slice(0, 8) ?? ''}），请在源码管理确认基线后生效。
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
        优化落盘成功，但发布到项目源码失败{publication.reason ? `：${publication.reason}` : ''}；可在源码管理手动处理。
      </p>
    )
  }
  return null
}

/** 优化结论卡：状态徽标 + 热点计数 + 失败原因（对齐 VerifySummary 的自然语言风格）。 */
function OptimizeSummary({ optimization }: { optimization: AiMigrationOptimization }) {
  const { summary } = optimization
  const ended = optimization.status !== 'RUNNING' && optimization.status !== 'PENDING'
  const failed = optimization.status === 'FAILED' || optimization.status === 'TIMEOUT'
  return (
    <div className={styles.verifySummary}>
      <p
        className={styles.verifyConclusion}
        data-status={failed ? 'error' : optimization.status === 'SUCCEEDED' ? 'success' : undefined}
      >
        {optimizeStatusLabels[optimization.status]}
      </p>
      {optimization.status === 'SUCCEEDED' && summary ? (
        <p className={styles.verifyStats}>
          共分析 {summary.hotspotCount ?? 0} 个热点
          {summary.firstHotspot ? `（首个：${summary.firstHotspot}）` : ''}，结果与逐热点回归结论见优化报告。
        </p>
      ) : null}
      {optimization.status === 'SUCCEEDED' && summary?.sourcePublication ? (
        <PublicationNotice publication={summary.sourcePublication} />
      ) : null}
      {ended && failed && summary?.failureReason ? (
        <p className={styles.verifyFailure} role="alert">
          失败原因：<code>{summary.failureReason}</code>
        </p>
      ) : null}
      {optimization.artifacts.length > 0 ? (
        <ul className={styles.verifyArtifacts} aria-label="优化产物">
          {optimization.artifacts.map((artifact) => (
            <li key={artifact.id}>
              <span>
                <a
                  href={getMigrationOptimizationArtifactDownloadUrl(optimization.id)}
                  target="_blank"
                  rel="noreferrer"
                >
                  性能优化结果（optimize_result.json）
                </a>
              </span>
              <span className={styles.verifyArtifactMeta}>{formatDateTime(artifact.createdAt)}</span>
            </li>
          ))}
        </ul>
      ) : null}
    </div>
  )
}

export default function OptimizationPanel({
  projectId,
  migrationRun: run
}: {
  projectId: string
  migrationRun: AiMigrationRun
}) {
  const client = useQueryClient()
  const optimizationsQuery = useQuery({
    queryKey: keys.aiMigrationOptimizations(projectId, run.id),
    queryFn: ({ signal }) => getMigrationOptimizations(projectId, run.id, signal),
    retry: false,
    refetchInterval: (query) => (findActiveOptimization(query.state.data) ? 10000 : false)
  })
  const optimizations = optimizationsQuery.data
  const activeOptimize = findActiveOptimization(optimizations)
  const latest = optimizations?.[0]
  const [launchFailed, setLaunchFailed] = useState(false)
  const [view, setView] = useState<'summary' | 'review'>('summary')
  const launch = useSessionMutation({
    sessionKey: `migration-optimize:${projectId}:${run.id}`,
    active: run.status === 'SUCCEEDED',
    mutationFn: () => createMigrationOptimization(projectId, run.id),
    onSuccess: async () => {
      setLaunchFailed(false)
      await client.invalidateQueries({
        queryKey: keys.aiMigrationOptimizations(projectId, run.id)
      })
    },
    onError: () => {
      setLaunchFailed(true)
    }
  })
  const launchError = launchFailed ? '性能优化发起失败，请稍后重试。' : undefined
  const reviewing = !activeOptimize && view === 'review' && Boolean(latest?.summary?.appliedCommit)
  return (
    // panelScope：与 VerificationPanel 同理——宿主无 .root 祖先，共享样式依赖该分支命中。
    <div className={styles.panelScope}>
      <section className={styles.verification} aria-label="AI 性能优化">
      <div className={styles.verifyHeader}>
        <h3>AI 性能优化</h3>
        {activeOptimize ? (
          <p className={styles.verifyEmpty}>优化进行中</p>
        ) : reviewing ? (
          <Button
            size="small"
            type="text"
            onClick={() => setView('summary')}
          >
            退出审查
          </Button>
        ) : !optimizationsQuery.isPending ? (
          run.status === 'SUCCEEDED' ? (
            <>
              {latest?.summary?.appliedCommit ? (
                <Button size="small" type="text" onClick={() => setView('review')}>
                  查看审查
                </Button>
              ) : null}
              <Button
                size="small"
                loading={launch.isPending}
                onClick={() => launch.mutate(undefined)}
              >
                发起性能优化
              </Button>
            </>
          ) : null
        ) : null}
      </div>
      {launchError ? <Alert type="error" title={launchError} showIcon /> : null}
      {reviewing && latest ? (
        <OptimizeReview projectId={projectId} optimization={latest} />
      ) : optimizationsQuery.isPending ? (
        <p className={styles.verifyEmpty} role="status">
          正在读取性能优化记录
        </p>
      ) : optimizationsQuery.isError ? (
        <p className={styles.verifyEmpty} role="status">
          性能优化记录读取失败，刷新运行后重试。
        </p>
      ) : activeOptimize?.taskId ? (
        <div className={styles.verifyLog}>
          <TaskLogPanel
            ariaLabel="AI 性能优化日志"
            className={styles.logs}
            editorClassName={styles.logEditor}
            status={activeOptimize.status}
            taskId={activeOptimize.taskId}
            title="AI 性能优化日志"
            collapsible
            onTaskCompleted={() => void optimizationsQuery.refetch()}
          />
        </div>
      ) : latest ? (
        <OptimizeSummary optimization={latest} />
      ) : (
        <p className={styles.verifyEmpty}>尚未发起性能优化</p>
      )}
      </section>
    </div>
  )
}
