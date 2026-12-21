import { useMemo, useRef, useState } from 'react'
import { FolderOpenOutlined } from '@ant-design/icons'
import { Button } from 'antd'

import { useReviewFiles } from '../reviewFiles'
import { useReviewLayout } from '../useReviewLayout'
import FileReview from './FileReview'
import FileTree from './FileTree'

import styles from '../index.module.scss'

/**
 * 第②步审查模式：与第①步同构的 FileReview + FileTree 布局。
 * 数据 = fix-diff 补丁（verifiedHead..verifyEndHead 的修复改动）；结论视图为修复说明单条目。
 */
export default function VerifyReview({
  patch,
  reason,
  initialPath
}: {
  initialPath?: string
  patch: string
  reason?: string
}) {
  const review = useReviewFiles(
    patch,
    useMemo(
      () =>
        reason
          ? [
              {
                id: 'verify-reflow',
                status: 'DONE',
                changeSummary: reason,
                files: [],
                reason: undefined
              }
            ]
          : [],
      [reason]
    )
  )
  const [selected, setSelected] = useState<string | undefined>(initialPath)
  const { layout, observeWorkspace, showFileTree } = useReviewLayout()
  const [pickerOpen, setPickerOpen] = useState(false)
  const pickerButton = useRef<HTMLButtonElement>(null)

  const effective = review
  if (!effective) {
    return (
      <section className={styles.review} aria-label="验证修复审查">
        <p className={styles.verifyEmpty} role="status">
          正在读取修复改动…
        </p>
      </section>
    )
  }
  const file = effective.files.find(({ path }) => path === selected) ?? effective.files[0]

  // 与第①步审查模式同构：workspace[data-review] 容器（左 FileReview，
  // 右 FileTree 常驻）；data-flow-review 选择本面板的两栏布局分支
  // （第②③步无运行流程左栏，文件审阅直接占满左列）。
  return (
    <div
      className={styles.workspace}
      ref={observeWorkspace}
      data-layout={layout}
      data-review
      data-flow-review
      aria-label="验证修复工作区"
    >
      <section className={styles.review} aria-label="验证修复审查">
        <FileReview
          file={file}
          unlinked={effective.unlinked}
          showUnlinked={false}
          stageConclusion
          conclusionLabel="验证修复"
          onlyConclusions={false}
          // wide 打开「单列/并排」差异布局切换（与第①步三栏审查同款 Segmented）
          wide={layout === 'three'}
          resultAvailable={Boolean(reason)}
          diffAvailable
          notice={
            <p className={styles.verifyStats} data-status="success">
              {`验证修复 ${effective.files.length} 个文件`}
            </p>
          }
          filePicker={
            !showFileTree && (
              <Button
                ref={pickerButton}
                aria-controls="verify-file-picker"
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
        id="verify-file-picker"
        aria-label="修复文件列表"
      >
        <FileTree
          files={effective.files}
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
