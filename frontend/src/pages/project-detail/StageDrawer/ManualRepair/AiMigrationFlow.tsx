import { useCallback, useMemo, useState } from 'react'
import { Steps } from 'antd'

import type { ProjectWorkflowStageStatus } from '@/types/project'
import type { AiMigrationRun } from '@/types/project/ai-migration'

import FileReview from '../../MigrationRun/components/FileReview'
import OptimizationPanel from '../../MigrationRun/components/OptimizationPanel'
import VerificationPanel from '../../MigrationRun/components/VerificationPanel'
import AiMigration from '../AiMigration'
void FileReview
import styles from './aiFlow.module.scss'

interface AiMigrationFlowProps {
  projectId: string
  visible: boolean
  /** 运行历史视图（view=history）：第①步切换为运行历史列表 */
  history?: boolean
  onStageChange?: (stageId: string) => void
  onOpenRun: (id: string, review?: boolean) => void
  refreshRef?: { current: (() => void) | null }
  onViewTitleChange?: (title: React.ReactNode) => void
  workflowStages?: ProjectWorkflowStageStatus[]
  /** 人工修复清单（折叠区透传） */
  confirmedRepairEntry: React.ReactNode
}

/**
 * AI 迁移三步流程（运行流程）：①AI迁移 → ②AI构建验证 → ③性能优化。
 * 第①步复用既有 AiMigration 抽屉内容；第②步复用 VerificationPanel 并与第①步
 * 当前 SUCCEEDED run 联动；第③步复用 OptimizationPanel（同 run 联动 + 发起前置
 * 为第②步验证成功）。
 */
export default function AiMigrationFlow({
  projectId,
  visible,
  history: showHistory = false,
  onStageChange,
  onOpenRun,
  refreshRef,
  onViewTitleChange,
  workflowStages,
  confirmedRepairEntry
}: AiMigrationFlowProps) {
  const [current, setCurrent] = useState(0)
  // 第①步透出的当前 SUCCEEDED 迁移 run（完整对象，供第②③步面板使用）
  const [succeededRun, setSucceededRun] = useState<AiMigrationRun | null>(null)

  // 参数形态与 AiMigration 的 onCurrentRunChange 契约（{ id, status }）一致；
  // 需要完整 run 时按 id 用守卫断言（透出的实现保证传入完整 AiMigrationRun）
  const handleCurrentRunChange = useCallback((run: { id: string; status: string } | null) => {
    setSucceededRun(
      run && typeof (run as AiMigrationRun).projectId === 'string' && run.status === 'SUCCEEDED'
        ? (run as AiMigrationRun)
        : null
    )
  }, [])

  const refreshProxy = useMemo(
    () => ({
      get current() {
        return refreshRef?.current ?? null
      },
      set current(fn: (() => void) | null) {
        if (refreshRef) refreshRef.current = fn
      }
    }),
    [refreshRef]
  )

  const stepItems = useMemo(
    () => [
      { title: 'AI 迁移' },
      { title: 'AI 构建验证' },
      { title: '性能优化' }
    ],
    []
  )

  return (
    <div className={styles.flow} aria-label="AI 迁移流程">
      <Steps size="small" current={current} items={stepItems} onChange={setCurrent} />
      <div className={styles.stepBody}>
        {current === 0 ? (
          <>
            <AiMigration
              key={`${projectId}:flow`}
              projectId={projectId}
              visible={visible}
              history={showHistory}
              refreshRef={refreshProxy}
              onViewTitleChange={onViewTitleChange}
              workflowStages={workflowStages}
              onStageChange={onStageChange}
              onOpenRun={onOpenRun}
              onCurrentRunChange={handleCurrentRunChange}
            />
            {showHistory ? null : confirmedRepairEntry}
          </>
        ) : null}
        {current === 1 && !showHistory ? (
          succeededRun ? (
            <VerificationPanel
              projectId={projectId}
              migrationRun={succeededRun}
              onOpenEditor={() => onOpenRun(succeededRun.id, false)}
            />
          ) : (
            <p className={styles.emptyHint} role="status">
              请先完成第①步 AI 迁移，迁移成功后即可发起 AI 构建验证。
            </p>
          )
        ) : null}
        {current === 2 && !showHistory ? (
          succeededRun ? (
            <OptimizationPanel
              projectId={projectId}
              migrationRun={succeededRun}
              onOpenEditor={() => onOpenRun(succeededRun.id, false)}
            />
          ) : (
            <p className={styles.emptyHint} role="status">
              请先完成第①②步（AI 迁移与构建验证成功）后发起性能优化。
            </p>
          )
        ) : null}
      </div>
    </div>
  )
}
