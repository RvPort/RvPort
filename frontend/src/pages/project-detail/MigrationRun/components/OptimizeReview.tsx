import { useMemo, useRef, useState } from 'react'
import { FolderOpenOutlined } from '@ant-design/icons'
import { Button } from 'antd'

import type { AiMigrationOptimization } from '@/types/project/ai-migration'
import type { AiMigrationOptimizeHotspot } from '@/types/project/ai-migration'

import { groupMigrationFiles, parseMigrationPatch } from '../patch'
import { useReviewLayout } from '../useReviewLayout'
import FileReview from './FileReview'
import FileTree from './FileTree'
import { reviewPath } from './stageReview'

import styles from '../index.module.scss'

/**
 * 第③步审查模式：与第①步同构的 FileReview + FileTree 布局。
 * 数据 = optimize-diff 端点（appliedCommit 相对父提交的补丁）。
 */
export default function OptimizeReview({
  initialPath,
  optimization,
  hotspots,
  patchText
}: {
  initialPath?: string
  patchText?: string
  hotspots?: AiMigrationOptimizeHotspot[]
  optimization: AiMigrationOptimization
}) {
  const review = useMemo(() => parseMigrationPatch(patchText ?? ''), [patchText])
  const files = useMemo(() => groupMigrationFiles(review.files, []).files, [review])
  const [selected, setSelected] = useState<string | undefined>(initialPath)
  const { layout, observeWorkspace, showFileTree } = useReviewLayout()
  const [pickerOpen, setPickerOpen] = useState(false)
  const pickerButton = useRef<HTMLButtonElement>(null)

  if (!files.length) {
    return (
      <section className={styles.review} aria-label="性能优化审查">
        <p className={styles.verifyEmpty} role="status">
          本次优化没有可查看的代码改动。
        </p>
      </section>
    )
  }
  const file = files.find(({ path }) => path === selected) ?? files[0]
  const linked = hotspots?.filter((item) =>
    item.files?.some((path) => reviewPath(path, review.files) === file.path)
  )
  const entries = linked?.length
    ? linked.map((item, index) => ({
        id: item.hotspot + ' #' + (index + 1),
        status: 'DONE' as const,
        files: [file.path],
        changeSummary: item.conclusion || item.strategy,
        reason: item.regression?.note
      }))
    : optimization.summary?.appliedCommit
      ? [
          {
            id: 'optimize-apply',
            status: 'DONE' as const,
            files: [],
            changeSummary:
              '性能优化已落盘（commit ' +
              optimization.summary.appliedCommit.slice(0, 8) +
              '），此文件未关联到具体热点。'
          }
        ]
      : []
  // 与第①②步审查模式同构：workspace[data-review][data-flow-review] 两栏容器
  // （左 FileReview，右 FileTree 常驻），不再用 hidden 抽屉切换文件列表。
  return (
    <div
      className={styles.workspace}
      ref={observeWorkspace}
      data-layout={layout}
      data-review
      data-flow-review
      aria-label="性能优化工作区"
    >
      <section className={styles.review} aria-label="性能优化审查">
        <FileReview
          file={file}
          unlinked={entries}
          conclusionLabel={linked?.length ? '优化热点' : '优化提交'}
          showUnlinked={false}
          stageConclusion
          onlyConclusions={!patchText}
          // wide 打开「单列/并排」差异布局切换（与第①②步审查同款 Segmented）
          wide={layout === 'three'}
          resultAvailable={entries.length > 0}
          diffAvailable={Boolean(patchText)}
          notice={<p className={styles.verifyStats}>优化改动 {files.length} 个文件</p>}
          filePicker={
            !showFileTree && (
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
            )
          }
        />
      </section>
      <aside
        hidden={!showFileTree && !pickerOpen}
        className={styles.files}
        id="optimize-file-picker"
        aria-label="优化改动文件列表"
      >
        <FileTree
          files={files}
          expandFolders
          unlinked={0}
          selectedPath={file?.path}
          onSelect={(path) => {
            setSelected(path)
            if (!showFileTree) {
              setPickerOpen(false)
              pickerButton.current?.focus()
            }
          }}
        />
      </aside>
    </div>
  )
}
