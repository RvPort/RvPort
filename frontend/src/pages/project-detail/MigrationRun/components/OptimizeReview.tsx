import { useMemo, useRef, useState } from 'react'
import { FolderOpenOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Button } from 'antd'

import { getOptimizationDiff } from '@/api/project/ai-migration'
import type { AiMigrationOptimization } from '@/types/project/ai-migration'
import type { AiMigrationResultEntry } from '@/types/project/ai-migration'

import { projectQueryKeys as keys } from '../../queryKeys'
import { useReviewFiles } from '../reviewFiles'
import FileReview from './FileReview'
import FileTree from './FileTree'

import styles from '../index.module.scss'

const optimizeStatusLabels = {
  DONE: '优化完成（含兜底退出）',
  FAIL: '优化失败'
} as const

/** 优化热点 → 逐条结论条目（复用迁移结论渲染：status=热点结论映射）。 */
function hotspotEntries(optimization: AiMigrationOptimization): AiMigrationResultEntry[] {
  // 热点结构化数据在 optimize_result.json（下载产物），summary 只存计数——
  // 审查视图以 diff 文件清单 + 落盘说明为主，热点表格留在报告下载。
  const applied = optimization.summary?.appliedCommit
  if (!applied) return []
  return [
    {
      id: 'optimize-apply',
      status: 'DONE',
      changeSummary: `性能优化已落盘（commit ${applied.slice(0, 8)}），逐热点指标见优化报告`,
      files: [],
      reason: undefined
    }
  ]
}

/**
 * 第③步审查模式：与第①步同构的 FileReview + FileTree 布局。
 * 数据 = optimize-diff 端点（appliedCommit 相对父提交的补丁）。
 */
export default function OptimizeReview({
  projectId,
  optimization
}: {
  projectId: string
  optimization: AiMigrationOptimization
}) {
  const diffQuery = useQuery({
    queryKey: keys.aiMigrationOptimizeDiff(projectId, optimization.id),
    queryFn: ({ signal }) => getOptimizationDiff(optimization.id, signal),
    enabled: Boolean(optimization.summary?.appliedCommit),
    staleTime: Infinity,
    retry: false
  })
  const patchText = diffQuery.data?.hasDiff ? (diffQuery.data.patch ?? undefined) : undefined
  const entries = useMemo(() => hotspotEntries(optimization), [optimization])
  const review = useReviewFiles(patchText, entries)
  const [selected, setSelected] = useState<string>()
  const [pickerOpen, setPickerOpen] = useState(false)
  const pickerButton = useRef<HTMLButtonElement>(null)

  if (!review) {
    return (
      <section className={styles.review} aria-label="性能优化审查">
        <p className={styles.verifyEmpty} role="status">
          {diffQuery.isPending
            ? '正在读取优化改动…'
            : '本次优化没有可查看的代码改动（无落盘或提取失败）。'}
        </p>
      </section>
    )
  }
  const file =
    review.files.find(({ path }) => path === selected) ?? review.files[0]
  const exitStatus = String(
    (optimization.summary as Record<string, unknown> | null)?.exitStatus ?? 'DONE'
  )

  // 与第①②步审查模式同构：workspace[data-review][data-flow-review] 两栏容器
  // （左 FileReview，右 FileTree 常驻），不再用 hidden 抽屉切换文件列表。
  return (
    <div className={styles.workspace} data-review data-flow-review aria-label="性能优化工作区">
      <section className={styles.review} aria-label="性能优化审查">
        <FileReview
          file={file}
          unlinked={review.unlinked}
          showUnlinked={false}
          onlyConclusions={!patchText}
          // wide 打开「单列/并排」差异布局切换（与第①②步审查同款 Segmented）
          wide
          resultAvailable={entries.length > 0}
          diffAvailable={Boolean(patchText)}
          notice={
            <p className={styles.verifyStats} data-status="success">
              {optimizeStatusLabels[exitStatus as keyof typeof optimizeStatusLabels] ?? exitStatus}：
              优化改动 {review.files.length} 个文件，逐热点指标见优化报告下载。
            </p>
          }
          filePicker={
            <Button
              ref={pickerButton}
              aria-controls="optimize-file-picker"
              aria-expanded={pickerOpen}
              icon={<FolderOpenOutlined aria-hidden />}
              size="small"
              type="text"
              onClick={() => setPickerOpen(!pickerOpen)}
            >
              {pickerOpen ? '收起文件' : '选择文件'}
            </Button>
          }
        />
      </section>
      <aside className={styles.files} id="optimize-file-picker" aria-label="优化改动文件列表">
        <FileTree
          files={review.files}
          expandFolders
          unlinked={0}
          selectedPath={file?.path}
          onSelect={(path) => {
            setSelected(path)
            pickerButton.current?.focus()
          }}
        />
      </aside>
    </div>
  )
}
