import {
  CheckCircleOutlined,
  DownloadOutlined,
  DownOutlined,
  LoadingOutlined
} from '@ant-design/icons'
import { Button, Dropdown, Flex, Popconfirm } from 'antd'
import type { ReactNode } from 'react'

import { getAiMigrationArtifactDownloadUrl } from '@/api/project/ai-migration'
import type { AiMigrationRun } from '@/types/project/ai-migration'
import type { ProjectTask, ProjectTaskStatus } from '@/types/project/task'
import { getTaskStatusPresentation } from '@/utils/display'

import ArtifactDownload from '../../components/ArtifactDownload'
import RunElapsed from '../../components/RunElapsed'
import { findMigrationArtifact, isActiveMigration } from '../runs'
import { migrationCounts } from '../runSummary'
import MigrationProjectActions from './MigrationProjectActions'

import styles from '../index.module.scss'

export default function RunOverview({
  run,
  task,
  status,
  activeSourceId,
  baselineNotice,
  diffAvailable,
  readOnly,
  resultAvailable,
  next,
  onEdit,
  onCancel,
  onRefresh,
  cancelling
}: {
  run: AiMigrationRun
  task?: ProjectTask | null
  status: ProjectTaskStatus
  activeSourceId?: string
  baselineNotice?: ReactNode
  diffAvailable: boolean
  readOnly?: boolean
  resultAvailable: boolean
  next?: { label: string; open: () => void }
  onEdit?: () => void
  onCancel?: () => void
  onRefresh: () => void
  cancelling?: boolean
}) {
  const ready = status === 'SUCCEEDED' && run.status === 'SUCCEEDED'
  const currentResult = ready && !readOnly && run.sourceRevisionId === activeSourceId
  const projectionPending = ready && run.summary?.migrationProjectionState === 'PENDING'
  const stopping = status === 'CANCELLED' && isActiveMigration(run.status)
  const active = isActiveMigration(status)
  const presentation = getTaskStatusPresentation(status, {
    labels: {
      PENDING: '等待迁移任务',
      QUEUED: '迁移任务排队中',
      RUNNING: '正在执行 AI 迁移',
      FAILED: 'AI 迁移未完成',
      TIMEOUT: 'AI 迁移超时',
      CANCELLED: stopping ? '正在确认中断结果' : 'AI 迁移已取消',
      SUCCEEDED: 'AI 迁移完成'
    }
  })
  const downloads = (
    [
      { kind: 'diff', label: '下载迁移补丁', available: diffAvailable },
      { kind: 'result', label: '下载逐条结论', available: resultAvailable },
      { kind: 'source', label: '下载源码快照', available: true },
      { kind: 'patch-series', label: '下载补丁序列', available: true }
    ] as const
  ).map(({ kind, label, available }) => ({
    kind,
    label,
    artifact: available ? findMigrationArtifact(run, kind) : undefined
  }))
  const canDownload = ready && downloads.some(({ artifact }) => artifact)
  const patchHead = downloads.find((item) => item.kind === 'diff')?.artifact?.runCommit
  const counts = migrationCounts(run)
  return (
    <header className={styles.overview} data-active={active || undefined}>
      <div className={styles.statusLine}>
        <h3 aria-live="polite" data-status={presentation.color}>
          {ready ? <CheckCircleOutlined aria-hidden /> : null}
          {active ? <LoadingOutlined aria-hidden /> : null}
          {status === 'SUCCEEDED' && !ready ? '正在同步运行结果' : presentation.label}
        </h3>
        {ready ? <span>{counts}</span> : null}
        {projectionPending ? (
          <span role="status">
            迁移结论正在回写评估报告{' '}
            <Button type="link" size="small" onClick={onRefresh}>
              刷新状态
            </Button>
          </span>
        ) : null}
        <RunElapsed active={active} startedAt={task?.startedAt} finishedAt={task?.finishedAt} />
        {readOnly || (run.sourceRevisionId && activeSourceId !== run.sourceRevisionId) ? (
          <span className={styles.historical}>
            {run.sourceRevisionId && activeSourceId !== run.sourceRevisionId
              ? '历史源码'
              : '只读结果'}
          </span>
        ) : null}
      </div>
      <Flex align="center" gap={8} wrap>
        {baselineNotice}
        {onCancel ? (
          <Popconfirm
            title="中断本次迁移？"
            description="中断后可查看执行记录和已有版本。未发布的改动不会成为项目源码，重新发起会创建新的运行。"
            okText="确认中断"
            cancelText="继续运行"
            onConfirm={onCancel}
          >
            <Button danger loading={cancelling} aria-label={cancelling ? '正在取消' : '中断迁移'}>
              {cancelling ? '正在取消' : '中断迁移'}
            </Button>
          </Popconfirm>
        ) : null}
        {ready && (
          <MigrationProjectActions
            projectId={run.projectId}
            allowRegenerate={currentResult && !projectionPending}
          />
        )}
        {onEdit ? <Button onClick={onEdit}>编辑修复结果</Button> : null}
        {canDownload ? (
          <Dropdown
            trigger={['click']}
            popupRender={(menu) => (
              <div className={styles.downloads}>
                <p>迁移制品 v{run.summary?.artifactVersion} · 逐条结论为初始版本</p>
                {patchHead && (
                  <p>
                    补丁对应提交 <code title={patchHead}>{patchHead.slice(0, 8)}</code>
                  </p>
                )}
                {menu}
                <p>制品不含草稿，可能未包含后续人工提交和验证修复。</p>
              </div>
            )}
            menu={{
              items: downloads.map(({ kind, label, artifact }) => ({
                key: kind,
                disabled: !artifact,
                label: artifact ? (
                  <ArtifactDownload
                    href={getAiMigrationArtifactDownloadUrl(run.id, kind, artifact.version)}
                  >
                    {label}
                  </ArtifactDownload>
                ) : (
                  label
                )
              }))
            }}
          >
            <Button icon={<DownloadOutlined aria-hidden />}>
              下载产物 <DownOutlined aria-hidden />
            </Button>
          </Dropdown>
        ) : null}
        {next && (
          <button type="button" className={styles.nextStep} onClick={next.open}>
            {next.label}
            <span aria-hidden> →</span>
          </button>
        )}
      </Flex>
    </header>
  )
}
