import { Link } from 'react-router'
import {
  DownloadOutlined,
  DownOutlined,
  FileDoneOutlined,
  FileExclamationOutlined,
  FileSyncOutlined
} from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Alert, Button, Dropdown, Popconfirm } from 'antd'

import {
  getMigrationVerificationArtifactDownloadUrl,
  getVerificationFixDiff,
  getVerificationReports
} from '@/api/project/ai-migration'
import type {
  AiMigrationFixDiff,
  AiMigrationRun,
  AiMigrationSourcePublication,
  AiMigrationVerification,
  AiMigrationVerifyReportView
} from '@/types/project/ai-migration'

import ArtifactDownload from '../../components/ArtifactDownload'
import {
  stageLaunchError,
  verificationLabel
} from '../../components/VerificationPanel/presentation'
import { projectQueryKeys as keys } from '../../queryKeys'
import { findActiveVerification } from '../runs'
import type { MigrationStages } from '../useMigrationStages'
import { useVerificationResult } from '../useStageResults'
import StageResults, { StageHistoryEntry } from './StageResults'
import VerifyReportCard from './VerifyReportCard'
import VerifyReview from './VerifyReview'
import { reportStatus, type VerificationVersion } from './workflowPresentation'

import styles from '../index.module.scss'

function verificationStats(summary: AiMigrationVerification['summary']) {
  if (!summary) return
  const { targetCount, passedCases, failedCases, skippedCases } = summary
  const allPassed =
    passedCases && failedCases === 0 && skippedCases === 0 && summary.verifyStatus === 'PASS'
  const counts = [
    passedCases != null && '通过 ' + passedCases,
    failedCases != null && '失败 ' + failedCases,
    skippedCases != null && '跳过 ' + skippedCases
  ]
    .filter(Boolean)
    .join('，')
  return [
    targetCount != null && targetCount + ' 个验证目标',
    allPassed ? passedCases + ' 个测试用例全部通过' : counts && '测试用例' + counts
  ]
    .filter(Boolean)
    .join(' · ')
}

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

const verifyStatusColors = { PASS: 'success', PARTIAL: 'warning', FAIL: 'error' } as const

/** 结论卡图标随验证状态切换（与第①步入口卡的图标位对齐）。 */
function verifyConclusionIcon(status?: keyof typeof verifyStatusColors, ended?: boolean) {
  if (!status || ended || status === 'FAIL') return <FileExclamationOutlined />
  return status === 'PASS' ? <FileDoneOutlined /> : <FileSyncOutlined />
}

/** 补丁展示上限（Review Focus 前端兜底）：超过即截断展示并提示。 */
const FIX_PATCH_DISPLAY_LIMIT = 2 * 1024 * 1024

function artifactLabel(artifactType: string) {
  return artifactLabels[artifactType.replace(/_V\d+$/, '')] ?? artifactType
}

/**
 * 自动发布状态提示（修订 2）：验证修复收尾自动发布进项目源码管理。
 * PUBLISHED → 已发布待基线确认；NO_FIX 不渲染；其余降级状态给自然语言原因。
 */
function PublishNotice({
  publication,
  projectId
}: {
  publication: AiMigrationSourcePublication
  projectId?: string
}) {
  if (publication.status === 'PUBLISHED') {
    return (
      <p className={styles.verifyStats} data-status="success">
        已生成新的源码提交（{publication.projectCommit?.slice(0, 8) ?? ''}）， 需确认新的分析基线。
        {projectId ? (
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
        修复自动发布失败{publication.reason ? `：${publication.reason}` : ''}
        ；请到源码管理核对后手动处理。
      </p>
    )
  }
  return null
}

function useVerificationFix(
  projectId: string,
  runId: string,
  latest?: AiMigrationVerification,
  history = false
) {
  const latestSucceeded = latest?.status === 'SUCCEEDED'
  const fixDiffQuery = useQuery({
    queryKey: [...keys.aiMigrationVerifications(projectId, runId), latest?.id, 'fix-diff'],
    queryFn: ({ signal }) => getVerificationFixDiff(latest!.id, signal),
    enabled:
      latestSucceeded &&
      (!history || Boolean(latest?.summary?.verifiedHead && latest.summary.verifyEndHead)),
    retry: false,
    staleTime: 60_000
  })
  const fixDiff = fixDiffQuery.data
  const showFix =
    latestSucceeded && fixDiffQuery.isEnabled && fixDiff?.hasFixes === true && Boolean(latest)
  const mismatch =
    showFix &&
    ((latest?.summary?.verifiedHead && latest.summary.verifiedHead !== fixDiff.baseRef) ||
      (latest?.summary?.verifyEndHead && latest.summary.verifyEndHead !== fixDiff.headRef))
  const repairPatch =
    showFix && !mismatch && fixDiff.patch && fixDiff.patch.length <= FIX_PATCH_DISPLAY_LIMIT
      ? fixDiff.patch
      : undefined
  return { fixDiffQuery, showFix, fixDiff, mismatch, repairPatch }
}

function VerificationDetails({
  verification,
  result,
  fix,
  reports = []
}: {
  verification: AiMigrationVerification
  result: ReturnType<typeof useVerificationResult>
  fix: ReturnType<typeof useVerificationFix>
  reports?: AiMigrationVerifyReportView[]
}) {
  const { fixDiffQuery, showFix, fixDiff, mismatch } = fix
  const publication = reportStatus(verification.summary)
  const report = verification.summary?.reportPublication
  return (
    <>
      {publication && report?.status !== 'PUBLISHED' && (
        <Alert
          type="warning"
          title={'验证报告 · ' + publication}
          description={report?.status === 'FAILED' ? report.reason : undefined}
        />
      )}
      {result.available && result.query.isError && (
        <Alert
          type="warning"
          title="验证明细读取失败"
          action={<Button onClick={() => void result.query.refetch()}>重试</Button>}
        />
      )}
      {result.available && result.query.isPending && <p role="status">正在读取验证明细…</p>}
      <VerifyReportCard reports={reports} result={result.query.data} />
      {fixDiffQuery.isEnabled && fixDiffQuery.isError && (
        <Alert
          type="error"
          title="验证修复读取失败"
          action={<Button onClick={() => void fixDiffQuery.refetch()}>重试</Button>}
        />
      )}
      {mismatch && <Alert type="warning" title="差异与本次验证的提交范围不符，已停用预览。" />}
      {showFix && !mismatch && fixDiff && <VerifyFix fixDiff={fixDiff} />}
    </>
  )
}

function VerifySummary({ verification }: { verification: AiMigrationVerification }) {
  const result = useVerificationResult(verification)
  const fix = useVerificationFix(
    verification.projectId,
    verification.migrationRunId,
    verification,
    true
  )
  const { summary } = verification
  const status = summary?.verifyStatus
  const label = verificationLabel(verification)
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
          {verificationStats(summary)}
          {summary.roundsExceeded ? '；部分目标多轮修复仍未收敛，请核对报告' : ''}
          {summary.verifiedHead && (
            <>
              {' '}
              · 验证输入 <code>{summary.verifiedHead.slice(0, 8)}</code>
            </>
          )}
          {summary.verifyEndHead && summary.verifiedHead !== summary.verifyEndHead && (
            <>
              {' '}
              → <code>{summary.verifyEndHead.slice(0, 8)}</code>
            </>
          )}
          {summary.reportPublication?.status === 'PUBLISHED' && ' · 验证报告已发布'}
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
              {label}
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
                  <ArtifactDownload
                    href={getMigrationVerificationArtifactDownloadUrl(verification.id, kind!)}
                  >
                    {itemLabel}
                  </ArtifactDownload>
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
      <div className={styles.changeCardBody}>
        {body}
        <VerificationDetails verification={verification} result={result} fix={fix} />
      </div>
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
        构建验证修复了迁移缺陷{fixDiff.reason ? `（${fixDiff.reason}）` : ''}
        。发布情况请以本次发布状态为准。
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
  stages,
  version,
  onOptimize,
  onOpenEditor
}: {
  projectId: string
  migrationRun: AiMigrationRun
  stages: MigrationStages
  version: VerificationVersion
  onOptimize?: () => void
  /** 打开人工编辑器（导航到 run 详情页 ?view=editor）；未传则不显示编辑入口 */
  onOpenEditor?: () => void
}) {
  const verificationsQuery = stages.verification
  const verifications = verificationsQuery.data
  const activeVerify = findActiveVerification(verifications)
  const latest = activeVerify ?? verifications?.[0]
  const launchFailed = stages.failure === 'verify'
  const launch = stages.launchVerification
  const launchError = launchFailed
    ? stageLaunchError(stages.launchError, '验证发起失败，请稍后重试。')
    : undefined
  const result = useVerificationResult(latest)
  const latestSucceeded = latest?.status === 'SUCCEEDED' && !activeVerify
  const fix = useVerificationFix(projectId, run.id, latest)
  const { repairPatch, fixDiff } = fix
  const cancel = stages.cancelVerification
  const preview =
    latestSucceeded &&
    version === 'current' &&
    !latest.summary?.reportSkipped &&
    (!latest.summary?.reportPublication || latest.summary.reportPublication.status === 'PUBLISHED')
  const reportsQuery = useQuery({
    queryKey: [...keys.aiMigrationVerifications(projectId, run.id), latest?.id, 'reports'],
    queryFn: ({ signal }) => getVerificationReports(latest!.id, signal),
    enabled: preview,
    retry: false,
    staleTime: 60_000
  })
  // /reports 读取工作区当前文件。等待归档结论确认目标，避免旧目标短暂出现在新验证中。
  const reports =
    preview && (!result.available || result.query.isSuccess) ? (reportsQuery.data ?? []) : []
  const historical = latestSucceeded && version === 'historical'
  const unknown = latestSucceeded && version === 'unknown'
  return (
    // panelScope：宿主（三步流程 stepBody）没有 MigrationRun 的 .root 祖先，
    // 共享样式依赖该分支命中；包裹层同时提供与第①步一致的纵向布局与滚动上下文。
    // 审查态下面板收起底部边线（工作区即唯一主体，与第①步审查态一致）。
    <div className={styles.panelScope}>
      <section className={styles.verification} aria-label="AI 构建验证">
        {!latest && (
          <div className={styles.verifyHeader}>
            <h3>AI 构建验证</h3>
            {!verificationsQuery.isPending &&
              run.status === 'SUCCEEDED' &&
              (stages.canLaunch || launch.isPending) && (
                <Button
                  type="primary"
                  loading={launch.isPending}
                  onClick={() => launch.mutate(undefined)}
                >
                  发起 AI 构建验证
                </Button>
              )}
          </div>
        )}
        {launchError ? <Alert type="error" title={launchError} showIcon /> : null}
        {verificationsQuery.isPending ? (
          <p className={styles.verifyEmpty} role="status">
            正在读取 AI 构建验证记录
          </p>
        ) : verificationsQuery.isError ? (
          <p className={styles.verifyEmpty} role="status">
            AI 构建验证记录读取失败。
            <Button onClick={() => void verificationsQuery.refetch()}>重新读取验证记录</Button>
          </p>
        ) : latest ? (
          <>
            <StageResults
              key={latest.id}
              name="AI 构建验证"
              record={latest}
              onRefresh={() => void verificationsQuery.refetch()}
              label={
                historical
                  ? '历史版本记录 · ' + verificationLabel(latest)
                  : unknown
                    ? '适用版本未知 · ' + verificationLabel(latest)
                    : verificationLabel(latest)
              }
              stats={latestSucceeded ? verificationStats(latest.summary) : undefined}
              failed={
                !latestSucceeded ||
                (version === 'current' && latest.summary?.verifyStatus === 'FAIL')
              }
              passed={
                latestSucceeded && version === 'current' && latest.summary?.verifyStatus === 'PASS'
              }
              activeActions={
                cancel && (
                  <>
                    {cancel.error && <span role="alert">{cancel.error}</span>}
                    {cancel.pending ? (
                      <span role="status">正在确认中断结果</span>
                    ) : (
                      <Popconfirm
                        title="中断本次构建验证？"
                        description="中断后可查看已有执行记录，重新验证会创建新的记录。"
                        okText="确认中断"
                        cancelText="继续运行"
                        onConfirm={cancel.submit}
                      >
                        <Button danger>中断验证</Button>
                      </Popconfirm>
                    )}
                  </>
                )
              }
              onEdit={onOpenEditor}
              actions={
                <>
                  {(stages.canLaunch || launch.isPending) && (
                    <Button loading={launch.isPending} onClick={() => launch.mutate(undefined)}>
                      重新验证
                    </Button>
                  )}
                  {latestSucceeded && onOptimize && (
                    <Button type="primary" onClick={onOptimize}>
                      前往性能优化 →
                    </Button>
                  )}
                </>
              }
              downloads={latest.artifacts.flatMap((artifact) => {
                const kind = downloadableKinds[artifact.artifactType.replace(/_V\d+$/, '')]
                return kind
                  ? [
                      {
                        label: artifactLabel(artifact.artifactType),
                        href: getMigrationVerificationArtifactDownloadUrl(latest.id, kind)
                      }
                    ]
                  : []
              })}
              patch={repairPatch}
              review={
                repairPatch
                  ? (path) => (
                      <VerifyReview
                        initialPath={path}
                        patch={repairPatch}
                        reason={fixDiff?.reason ?? undefined}
                      />
                    )
                  : undefined
              }
              history={
                verifications &&
                verifications.length > 1 && (
                  <section aria-label="验证历史">
                    <h4>验证历史</h4>
                    {verifications.slice(1).map((row) => (
                      <StageHistoryEntry
                        key={row.id}
                        record={row}
                        name="AI 构建验证"
                        label={verificationLabel(row)}
                      >
                        <VerifySummary verification={row} />
                      </StageHistoryEntry>
                    ))}
                  </section>
                )
              }
            >
              {historical && <p className={styles.historical}>历史版本，结论不适用于当前提交</p>}
              {latest.summary?.roundsExceeded && (
                <Alert type="warning" title="部分目标多轮修复仍未收敛，请核对报告" />
              )}
              <VerificationDetails
                verification={latest}
                result={result}
                reports={reports}
                fix={fix}
              />
              {preview && reportsQuery.isPending && !result.available && (
                <p role="status">正在读取验证明细…</p>
              )}
              {latestSucceeded &&
                (!result.available || result.query.isSuccess) &&
                !result.query.data?.targets.length &&
                !result.query.data?.skipped.length &&
                (!preview || reportsQuery.isSuccess) &&
                !reports.length && <p>本次验证未提供目标明细。</p>}
              {preview && reportsQuery.isError && (
                <Alert
                  type="error"
                  title="验证报告读取失败"
                  action={<Button onClick={() => void reportsQuery.refetch()}>重试</Button>}
                />
              )}
            </StageResults>
          </>
        ) : (
          <p className={styles.verifyEmpty}>尚未发起 AI 构建验证</p>
        )}
      </section>
    </div>
  )
}
