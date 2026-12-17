import { useMemo, useRef, useState } from 'react'
import { Button } from 'antd'
import { FolderOpenOutlined } from '@ant-design/icons'

import FileReview from './FileReview'
import FileTree from './FileTree'
import { useReviewFiles } from '../reviewFiles'

import styles from '../index.module.scss'

/**
 * 第②步审查模式：与第①步同构的 FileReview + FileTree 布局。
 * 数据 = fix-diff 补丁（verifiedHead..HEAD 的修复改动）；结论视图为修复说明单条目。
 */
export default function VerifyReview({ patch, reason }: { patch: string; reason?: string }) {
  const review = useReviewFiles(patch, useMemo(() => (reason ? [{
    id: 'verify-reflow',
    status: 'DONE',
    changeSummary: reason,
    files: [],
    reason: undefined
  }] : []), [reason]))
  const [selected, setSelected] = useState<string>()
  const [pickerOpen, setPickerOpen] = useState(false)
  const pickerButton = useRef<HTMLButtonElement>(null)

  if (!review) {
    return (
      <section className={styles.review} aria-label="验证修复审查">
        <p className={styles.verifyEmpty} role="status">正在读取修复改动…</p>
      </section>
    )
  }
  const file = review.files.find(({ path }) => path === selected) ?? review.files[0]

  return (
    <>
      <section className={styles.review} aria-label="验证修复审查">
        <p className={styles.verifyStats} data-status="success">
          验证修复 {review.files.length} 个文件（迁移缺陷回流修复），发布状态见上方提示。
        </p>
        <FileReview
          file={file}
          unlinked={review.unlinked}
          showUnlinked={false}
          onlyConclusions={!patch}
          wide={false}
          resultAvailable={Boolean(reason)}
          diffAvailable={Boolean(patch)}
          filePicker={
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
          }
        />
      </section>
      <aside
        className={styles.files}
        id="verify-file-picker"
        hidden={!pickerOpen}
        aria-label="修复文件列表"
      >
        <FileTree
          files={review.files}
          expandFolders
          unlinked={0}
          selectedPath={file?.path}
          onSelect={(path) => {
            setSelected(path)
            setPickerOpen(false)
            pickerButton.current?.focus()
          }}
        />
      </aside>
    </>
  )
}
