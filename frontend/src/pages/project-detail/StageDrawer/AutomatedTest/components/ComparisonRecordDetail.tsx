import type { ProjectTestComparison } from '@/types/project'
import { formatDateTimeRange } from '@/utils/display'

import { TestFindings } from '../../../components/ComparisonResults'
import RunRecordSummary from '../../components/RunRecordSummary'
import { TaskLogPanel } from '../../components/TaskLogPanel'
import { renderComparisonStatusTag, renderTestRiskTag } from '../presentation'

import styles from '../index.module.scss'
export default function ComparisonRecordDetail({
  comparison,
  onTaskCompleted
}: {
  comparison: ProjectTestComparison
  onTaskCompleted: () => void
}) {
  return (
    <div className={styles.root}>
      <RunRecordSummary
        title="对比概要"
        fields={[
          {
            label: '对比状态',
            value: renderComparisonStatusTag(comparison.overallStatus ?? comparison.status)
          },
          { label: '执行时间', value: formatDateTimeRange(comparison) },
          { label: '风险', value: renderTestRiskTag(comparison.riskLevel) },
          { label: '对比记录 ID', value: comparison.id },
          { label: '测试批次', value: comparison.testBatchId }
        ]}
      />
      <TestFindings id={comparison.id} refresh={onTaskCompleted} />
      <TaskLogPanel
        ariaLabel="测试结果对比日志"
        className={styles.logSection}
        editorClassName={styles.logEditor}
        fallbackContent={comparison.errorMessage}
        status={comparison.status}
        taskId={comparison.taskId}
        title="对比日志"
        onTaskCompleted={onTaskCompleted}
      />
    </div>
  )
}
