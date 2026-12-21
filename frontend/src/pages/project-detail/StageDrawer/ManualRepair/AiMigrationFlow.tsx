import type { ProjectWorkflowStageStatus } from '@/types/project'

import AiMigration from '../AiMigration'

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
}

export default function AiMigrationFlow({
  projectId,
  visible,
  history: showHistory = false,
  onStageChange,
  onOpenRun,
  refreshRef,
  onViewTitleChange,
  workflowStages
}: AiMigrationFlowProps) {
  // 运行详情统一管理三个阶段，切换阶段无需卸载迁移入口或重新查找运行。
  return (
    <div className={styles.flow} aria-label="AI 迁移流程">
      <AiMigration
        key={projectId}
        projectId={projectId}
        visible={visible}
        history={showHistory}
        refreshRef={refreshRef}
        onViewTitleChange={onViewTitleChange}
        workflowStages={workflowStages}
        onStageChange={onStageChange}
        onOpenRun={onOpenRun}
      />
    </div>
  )
}
