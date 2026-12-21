import { getTaskStatusPresentation } from '@/utils/display'
export const inProgress = (status: string) => ['PENDING', 'QUEUED', 'RUNNING'].includes(status)
export const statusText = (status: string) =>
  getTaskStatusPresentation(status, {
    labels: {
      PARTIALLY_SUCCEEDED: '部分成功',
      SUCCEEDED_WITH_REANALYSIS_FAILED: '修复完成，重新分析失败',
      SKIPPED: '已跳过',
      SKIPPED_ALREADY_SATISFIED: '已满足要求，跳过安装',
      SKIPPED_UNAVAILABLE: '软件包不可用，跳过安装',
      UNAVAILABLE: '不可用'
    }
  }).label

const diffLabels: Record<string, string> = {
  NEW: '新增',
  NOT_OBSERVED: '本次未发现',
  UNCHANGED: '未变化',
  CHANGED: '有变化',
  EXCLUDED: '已排除',
  NO_LONGER_SELECTED: '不再选中',
  RESOLVED: '已解决'
}
export const differenceText = (status: string) => diffLabels[status] ?? status
