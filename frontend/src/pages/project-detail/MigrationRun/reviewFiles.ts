import { useMemo } from 'react'

import type { AiMigrationResultEntry } from '@/types/project/ai-migration'

import { groupMigrationFiles, parseMigrationPatch } from './patch'

/**
 * 审查模式数据组装（②③与①同构）：统一 unified-diff 文本 + 逐条结论 →
 * FileReview 消费的 {files, unlinked} 结构。
 * - verify: fix-diff 的补丁 + 无逐条结论（结论来自报告，见 verifyReportEntries）
 * - optimize: optimize-diff 的补丁 + 热点结论（见 optimizeHotspotEntries）
 */
export function useReviewFiles(patchText: string | undefined, entries: AiMigrationResultEntry[]) {
  return useMemo(() => {
    if (!patchText) return null
    const parsed = parseMigrationPatch(patchText)
    return groupMigrationFiles(parsed.files, entries)
  }, [patchText, entries])
}
