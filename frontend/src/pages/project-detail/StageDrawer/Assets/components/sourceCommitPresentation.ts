import type { SourceCommit } from '@/types/project/source-workspace'

const origins: Record<string, string> = {
  IMPORT: '源码导入',
  MANUAL_REPAIR: '人工修复',
  AI_REPAIR: 'AI 修复',
  AI_REVERT: 'AI 修复回滚',
  VERIFY_REPAIR: '构建验证',
  OPTIMIZE_REPAIR: '性能优化'
}

// 验证报告和编辑器保存共用 MANUAL_REPAIR。只识别系统固定摘要，保留用户输入的斜杠和双语标题。
const systemSummaries = [
  {
    origin: 'MANUAL_REPAIR',
    title: '验证报告更新',
    en: 'Verification report update',
    source: '构建验证'
  },
  { origin: 'MANUAL_REPAIR', title: '人工编辑迁移结果', en: 'Editor manual save' },
  { origin: 'VERIFY_REPAIR', title: 'AI 构建验证修复', en: 'Verify reflow fix' },
  { origin: 'OPTIMIZE_REPAIR', title: 'AI 性能优化', en: 'Performance optimization' }
]

export function presentSourceCommit({
  origin,
  summary,
  summaryEn
}: Pick<SourceCommit, 'origin' | 'summary' | 'summaryEn'>) {
  const system = systemSummaries.find(
    (item) =>
      item.origin === origin &&
      (summaryEn == null || summaryEn === item.en) &&
      (summary === item.title + ' / ' + item.en ||
        (summary === item.title && summaryEn === item.en))
  )
  return {
    title: system?.title ?? summary,
    source: system?.source ?? origins[origin] ?? origin
  }
}
