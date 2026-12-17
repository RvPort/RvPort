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
export default function VerifyReview({ patch, reason, noFix = false }: {
  patch: string
  reason?: string
  noFix?: boolean
}) {
  const review = useReviewFiles(patch, useMemo(() => (noFix || reason ? [{
    id: noFix ? 'verify-pass' : 'verify-reflow',
    status: 'DONE',
    changeSummary: noFix
      ? '构建验证通过，本次未修改源码；用例统计与报告见验证产物下载。'
      : reason,
    files: [],
    reason: undefined
  }] : []), [reason, noFix]))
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
