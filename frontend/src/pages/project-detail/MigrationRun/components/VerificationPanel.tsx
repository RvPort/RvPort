import { useState } from 'react'
import { Link } from 'react-router'
import {
  DownloadOutlined,
  DownOutlined,
  FileDoneOutlined,
  FileExclamationOutlined,
  FileSyncOutlined
} from '@ant-design/icons'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, Button, Dropdown } from 'antd'

import {
  createMigrationVerification,
  getMigrationVerificationArtifactDownloadUrl,
  getMigrationVerifications,
  getVerificationFixDiff,
  getVerificationReports
} from '@/api/project/ai-migration'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type {
  AiMigrationFixDiff,
  AiMigrationRun,
  AiMigrationSourcePublication,
  AiMigrationVerification
} from '@/types/project/ai-migration'

import { projectQueryKeys as keys } from '../../queryKeys'
import { TaskLogPanel } from '../../StageDrawer/components/TaskLogPanel'
import ChangeCard from './ChangeCard'
import FileReview from './FileReview'
import FileTree from './FileTree'
import VerifyReview from './VerifyReview'
// 静态引用 FileReview/FileTree：其 CSS Module（index.module.scss 的产物）被归到 FileReview chunk，
// 面板自身在未进入审查模式时不加载该 chunk 会裸样式。静态 import 让 CSS 随面板 chunk 一起加载。
void FileReview
void FileTree

import { parseMigrationPatch, summarizeMigrationPatch } from '../patch'
import { findActiveVerification } from '../runs'

import styles from '../index.module.scss'

/** 后端产物类型（AiMigrationVerifyArtifacts 常量 + _V1 版本后缀）到中文名与下载 kind 的映射。 */
const artifactLabels: Record<string, string> = {
  VERIFY_RESULT: '构建验证结论',
  VERIFY_SCAN_RESULT: '扫描结果副本',
  VERIFY_REPORT: '验证报告集'
}

/** 可下载产物类型 → 下载路由 kind（review fix round 2：结论与报告集可下载，扫描副本不在面板链接）。 */
const downloadableKinds: Record<string, 'verify_result' | 'verify_report'> = {
  VERIFY_RESULT: 'verify_result',
  VERIFY_REPORT: 'verify_report'
}

const verifyStatusLabels = { PASS: '验证通过', PARTIAL: '部分通过', FAIL: '验证失败' } as const
const verifyStatusColors = { PASS: 'success', PARTIAL: 'warning', FAIL: 'error' } as const

/** 结论卡图标随验证状态切换（与第①步入口卡的图标位对齐）。 */
function verifyConclusionIcon(status?: keyof typeof verifyStatusColors, ended?: boolean) {
  if (!status || ended || status === 'FAIL') return <FileExclamationOutlined />
  return status === 'PASS' ? <FileDoneOutlined /> : <FileSyncOutlined />
}

/** 补丁展示上限（Review Focus 前端兜底）：超过即截断展示并提示。 */
export const FIX_PATCH_DISPLAY_LIMIT = 2 * 1024 * 1024

function artifactLabel(artifactType: string) {
  return artifactLabels[artifactType.replace(/_V\d+$/, '')] ?? artifactType
}

/**
 * 自动发布状态提示（修订 2）：验证修复收尾自动发布进项目源码管理。
 * PUBLISHED → 已发布待基线确认；NO_FIX 不渲染；其余降级状态给自然语言原因。
 */
export function PublishNotice({ publication, projectId }: {
  publication: AiMigrationSourcePublication
  projectId?: string
}) {
  if (publication.status === 'PUBLISHED') {
    return (
      <p className={styles.verifyStats} data-status="success">
        已生成新的源码提交（{publication.projectCommit?.slice(0, 8) ?? ''}），
        需确认新的分析基线。{projectId ? (
          <Link to={`/projects/${projectId}/workflow/assets`}>前往源码管理</Link>
        ) : (
          '请在源码管理确认基线后生效。'
        )}
      </p>
    )
  }
  if (publication.status === 'FAST_FORWARD_BLOCKED') {
    return (
      <p className={styles.verifyStats} role="status">
        项目源码已前进，修复未自动发布；请到源码管理核对后手动处理。
      </p>
    )
  }
  if (publication.status === 'PUBLISH_FAILED') {
    return (
      <p className={styles.verifyStats} role="status">
        修复自动发布失败{publication.reason ? `：${publication.reason}` : ''}；请到源码管理核对后手动处理。
      </p>
    )
  }
  return null
}

function VerifySummary({ verification }: { verification: AiMigrationVerification }) {
  const { summary } = verification
  const status = summary?.verifyStatus
  const label = status ? verifyStatusLabels[status] : undefined
  const skipped = summary?.verifyPartial ? (summary.skippedCases ?? 0) : 0
  const ended = verification.status !== 'SUCCEEDED'
  // 可下载产物 → 第①步同款「下载产物」下拉菜单（每项为直链，扫描副本不可下载不进菜单）
  const downloads = verification.artifacts
    .map((artifact) => {
      const baseType = artifact.artifactType.replace(/_V\d+$/, '')
      return {
        key: artifact.id,
        label: artifactLabel(artifact.artifactType),
        kind: downloadableKinds[baseType]
      }
    })
    .filter((item) => item.kind !== undefined)
  const body = (
    <>
      {!ended && summary ? (
        <p className={styles.verifyStats}>
          共 {summary.targetCount ?? 0} 个目标，通过 {summary.passedCases ?? 0}，失败{' '}
          {summary.failedCases ?? 0}
          {skipped > 0 ? `，跳过 ${skipped}` : ''}
          {summary.roundsExceeded ? '；部分目标多轮修复仍未收敛，请核对报告' : ''}
          {summary.reportSkipped ? '；报告目录为空，未生成报告' : ''}
        </p>
      ) : null}
      {!ended && summary?.sourcePublication ? (
        <PublishNotice publication={summary.sourcePublication} projectId={verification.projectId} />
      ) : null}
      {ended && summary?.failureReason ? (
        <p className={styles.verifyFailure} role="alert">
          失败原因：<code>{summary.failureReason}</code>
        </p>
      ) : null}
      {summary?.finalLine ? (
        <p className={styles.verifyStats}>
          结论行：<code>{summary.finalLine}</code>
        </p>
      ) : null}
    </>
  )
  // 与第①步入口卡同构：同一卡片容器与头部结构（图标 + 标题 + 统计 + 下载产物下拉）。
  return (
    <section className={styles.changeCard} aria-label="验证结论">
      <header className={styles.changeHeader}>
        <div className={styles.changeIdentity}>
          <span className={styles.changeIcon} aria-hidden>
            {verifyConclusionIcon(status, ended)}
          </span>
          <div>
            <p
              className={styles.verifyConclusion}
              data-status={status && !ended ? verifyStatusColors[status] : 'error'}
            >
              {ended ? '验证失败' : label}
              {skipped > 0 ? <span>（部分验证：{skipped} 个用例已跳过）</span> : null}
            </p>
          </div>
        </div>
        {downloads.length ? (
          <Dropdown
            trigger={['click']}
            menu={{
              items: downloads.map(({ key, label: itemLabel, kind }) => ({
                key,
                label: (
                  <a href={getMigrationVerificationArtifactDownloadUrl(verification.id, kind!)}>
                    {itemLabel}
                  </a>
                )
              }))
            }}
          >
            <Button icon={<DownloadOutlined aria-hidden />}>
              下载产物 <DownOutlined aria-hidden />
            </Button>
          </Dropdown>
        ) : null}
      </header>
      <div className={styles.changeCardBody}>{body}</div>
    </section>
  )
}

/**
 * 验证修复块（修订 3）：修复收尾由后端自动发布（与性能优化同款自动提交语义），
 * 面板只展示清单与补丁，不再提供手动发布入口；发布状态见 VerifySummary 的
 * PublishNotice（失败/受阻时引导到源码管理处理）。
 */
function VerifyFix({ fixDiff }: { fixDiff: AiMigrationFixDiff }) {
  const patch = fixDiff.patch ?? ''
  const truncated = patch.length > FIX_PATCH_DISPLAY_LIMIT
  return (
    <div className={styles.verifyFix} aria-label="验证修复">
      <h4 className={styles.verifyFixTitle}>验证修复</h4>
      <p className={styles.verifyStats}>
        构建验证修复了迁移缺陷{fixDiff.reason ? `（${fixDiff.reason}）` : ''}。修复已自动发布进项目源码。
      </p>
      {fixDiff.files?.length ? (
        <ul className={styles.verifyFixFiles} aria-label="修复文件清单">
          {fixDiff.files.map((file) => (
            <li key={file}>{file}</li>
          ))}
        </ul>
      ) : null}
      {patch ? (
        <details className={styles.verifyFixPatch}>
          <summary>查看补丁</summary>
          {truncated ? <p className={styles.verifyStats}>补丁过大，已截断展示</p> : null}
          <pre>{truncated ? patch.slice(0, FIX_PATCH_DISPLAY_LIMIT) : patch}</pre>
        </details>
      ) : null}
    </div>
  )
}

export default function VerificationPanel({
  projectId,
  migrationRun: run,
  onOpenEditor
}: {
  projectId: string
  migrationRun: AiMigrationRun
  /** 打开人工编辑器（导航到 run 详情页 ?view=editor）；未传则不显示编辑入口 */
  onOpenEditor?: () => void
}) {
  const client = useQueryClient()
  const verificationsQuery = useQuery({
    queryKey: keys.aiMigrationVerifications(projectId, run.id),
    queryFn: ({ signal }) => getMigrationVerifications(projectId, run.id, signal),
    retry: false,
    refetchInterval: (query) => (findActiveVerification(query.state.data) ? 10000 : false)
  })
  const verifications = verificationsQuery.data
  const activeVerify = findActiveVerification(verifications)
  const latest = verifications?.[0]
  const [launchFailed, setLaunchFailed] = useState(false)
  const [view, setView] = useState<'summary' | 'review'>('summary')
  const launch = useSessionMutation({
    sessionKey: `migration-verify:${projectId}:${run.id}`,
    active: run.status === 'SUCCEEDED',
    mutationFn: () => createMigrationVerification(projectId, run.id),
    onSuccess: async () => {
      setLaunchFailed(false)
      await client.invalidateQueries({
        queryKey: keys.aiMigrationVerifications(projectId, run.id)
      })
    },
    onError: () => {
      setLaunchFailed(true)
    }
  })
  const launchError = launchFailed ? '验证发起失败，请稍后重试。' : undefined
  const latestSucceeded = latest?.status === 'SUCCEEDED' && !findActiveVerification(verifications)
  const fixDiffQuery = useQuery({
    queryKey: [...keys.aiMigrationVerifications(projectId, run.id), latest?.id, 'fix-diff'],
    queryFn: ({ signal }) => getVerificationFixDiff(latest!.id, signal),
    enabled: latestSucceeded,
    retry: false,
    staleTime: 60_000
  })
  const fixDiff = fixDiffQuery.data
  const showFix = latestSucceeded && fixDiff?.hasFixes === true && Boolean(latest)
  // 验证报告（修订 5）：docs/verification/<目标>/ 的 report.md/coverage.txt 已发布进源码树，
  // 面板展示目标列表并可展开原文（纯文本渲染保留 markdown 源文）。
  const reportsQuery = useQuery({
    queryKey: [...keys.aiMigrationVerifications(projectId, run.id), latest?.id, 'reports'],
    queryFn: ({ signal }) => getVerificationReports(latest!.id, signal),
    enabled: latestSucceeded,
    retry: false,
    staleTime: 60_000
  })
  const reports = reportsQuery.data ?? []
  // 无修复形态的空卡模型：totals 存在且 files 空 → ChangeCard 显示「本次未修改源码」
  const noFixCard = latestSucceeded && fixDiff && fixDiff.hasFixes === false
    ? { files: new Map(), complete: true }
    : undefined
  // 查看审查入口：有修复走补丁审查；无修复（验证通过未改源码）也可进入审查视图，
  // FileReview 以逐条结论/产物说明形态展示（patch 为空 → onlyConclusions）。
  const canReview = latestSucceeded && Boolean(latest) && (showFix || noFixCard)
  return (
    // panelScope：宿主（三步流程 stepBody）没有 MigrationRun 的 .root 祖先，
    // 共享样式依赖该分支命中；包裹层同时提供与第①步一致的纵向布局与滚动上下文。
    // 审查态下面板收起底部边线（工作区即唯一主体，与第①步审查态一致）。
    <div className={styles.panelScope}>
      <section
        className={styles.verification}
        data-review={view === 'review' || undefined}
        aria-label="AI 构建验证"
      >
      <div className={styles.verifyHeader}>
        <h3>AI 构建验证</h3>
        {activeVerify ? (
          <p className={styles.verifyEmpty}>验证进行中</p>
        ) : !verificationsQuery.isPending ? (
          run.status === 'SUCCEEDED' ? (
            <>
              {canReview ? (
                <Button size="small" type="text" onClick={() => setView(view === 'review' ? 'summary' : 'review')}>
                  {view === 'review' ? '退出审查' : '查看审查'}
                </Button>
              ) : null}
              {onOpenEditor ? (
                <Button size="small" type="text" onClick={onOpenEditor}>
                  编辑修复结果
                </Button>
              ) : null}
              <Button
                size="small"
                loading={launch.isPending}
                onClick={() => launch.mutate(undefined)}
              >
                发起 AI 构建验证
              </Button>
            </>
          ) : null
        ) : null}
      </div>
      {launchError ? <Alert type="error" title={launchError} showIcon /> : null}
      {verificationsQuery.isPending ? (
        <p className={styles.verifyEmpty} role="status">
          正在读取 AI 构建验证记录
        </p>
      ) : verificationsQuery.isError ? (
        <p className={styles.verifyEmpty} role="status">
          AI 构建验证记录读取失败，刷新运行后重试。
        </p>
      ) : activeVerify?.taskId ? (
        <div className={styles.verifyLog}>
          <TaskLogPanel
            ariaLabel="AI 构建验证日志"
            className={styles.logs}
            editorClassName={styles.logEditor}
            status={activeVerify.status}
            taskId={activeVerify.taskId}
            title="AI 构建验证日志"
            collapsible
            onTaskCompleted={() => void verificationsQuery.refetch()}
          />
        </div>
      ) : view === 'review' && latest && latestSucceeded && (showFix || noFixCard) ? (
        <VerifyReview patch={showFix && fixDiff ? (fixDiff.patch ?? '') : ''}
          reason={fixDiff?.reason ?? undefined} noFix={!showFix} />
      ) : latest ? (
        <>
          <VerifySummary verification={latest} />
          {latestSucceeded && fixDiff ? (
            <>
              <ChangeCard
                patch={showFix
                  ? summarizeMigrationPatch(parseMigrationPatch(fixDiff.patch ?? ''), false)
                  : noFixCard && summarizeMigrationPatch(
                      { files: new Map(), complete: true }, false)}
                conclusionCount={showFix ? (fixDiff.files?.length ?? 0) : (latest.summary?.passedCases ?? 0)}
                canReview
                onReview={() => setView('review')}
              />
              {showFix ? <VerifyFix fixDiff={fixDiff} /> : null}
            </>
          ) : null}
          {reports.length ? <VerifyReportCard reports={reports} /> : null}
        </>
      ) : (
        <p className={styles.verifyEmpty}>尚未发起 AI 构建验证</p>
      )}
      </section>
    </div>
  )
}

/** 验证报告卡片（修订 5）：展示 docs/verification/<目标>/ 已发布的目标列表，可展开报告原文。 */
function VerifyReportCard({ reports }: {
  reports: { target: string; report: string | null; coverage: string | null }[]
}) {
  const [openTarget, setOpenTarget] = useState<string>()
  const open = reports.find(({ target }) => target === openTarget)
  return (
    <div className={styles.verifyFix} aria-label="验证报告">
      <h4 className={styles.verifyFixTitle}>验证报告</h4>
      <ul className={styles.verifyFixFiles} aria-label="验证报告目标">
        {reports.map(({ target }) => (
          <li key={target}>
            <button
              type="button"
              aria-expanded={openTarget === target}
              onClick={() => setOpenTarget(openTarget === target ? undefined : target)}
            >
              docs/verification/{target}/report.md
            </button>
          </li>
        ))}
      </ul>
      {open?.report ? (
        <pre className={styles.reportPreview}>{open.report}</pre>
      ) : null}
      {open?.coverage ? (
        <details className={styles.verifyFixPatch}>
          <summary>覆盖率明细（coverage.txt）</summary>
          <pre>{open.coverage}</pre>
        </details>
      ) : null}
    </div>
  )
}
