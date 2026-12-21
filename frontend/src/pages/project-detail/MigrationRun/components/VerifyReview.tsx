import { useMemo, useRef, useState } from 'react'
import { FolderOpenOutlined } from '@ant-design/icons'
import { Button } from 'antd'

import type { AiMigrationResultEntry } from '@/types/project/ai-migration'

import { useReviewFiles } from '../reviewFiles'
import FileReview from './FileReview'
import FileTree from './FileTree'
import VerifyReportCard from './VerifyReportCard'

import styles from '../index.module.scss'

/**
 * 第②步审查模式：与第①步同构的 FileReview + FileTree 布局。
 * 数据 = fix-diff 补丁（verifiedHead..HEAD 的修复改动）；结论视图为修复说明单条目。
 */
export default function VerifyReview({ patch, reason, noFix = false, reports = [] }: {
  patch: string
  reason?: string
  noFix?: boolean
  /** 已发布进源码树的验证报告（docs/verification/<目标>/）；noFix 时右栏展示 */
  reports?: { target: string; report: string | null; coverage: string | null }[]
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

  // 无修复（验证通过未改源码）：无补丁可解析，直接以结论形态渲染——
  // 不走"正在读取"分支（那是有修复但补丁未就绪时的形态）。
  const effective =
    review ?? (noFix
      ? { files: [], unlinked: [] as AiMigrationResultEntry[] }
      : null)
  if (!effective) {
    return (
      <section className={styles.review} aria-label="验证修复审查">
        <p className={styles.verifyEmpty} role="status">正在读取修复改动…</p>
      </section>
    )
  }
  const file = effective.files.find(({ path }) => path === selected) ?? effective.files[0]

  // 与第①步审查模式同构：workspace[data-review] 容器（左 FileReview，
  // 右 FileTree 常驻）；data-flow-review 选择本面板的两栏布局分支
  // （第②③步无运行流程左栏，文件审阅直接占满左列）。
  return (
    <div className={styles.workspace} data-review data-flow-review aria-label="验证修复工作区">
      <section className={styles.review} aria-label="验证修复审查">
        <FileReview
          file={file}
          unlinked={effective.unlinked}
          showUnlinked={false}
          onlyConclusions={!patch}
          // wide 打开「单列/并排」差异布局切换（与第①步三栏审查同款 Segmented）
          wide
          resultAvailable={Boolean(reason)}
          diffAvailable={Boolean(patch)}
          notice={
            <p className={styles.verifyStats} data-status="success">
              {noFix
                ? '构建验证通过，本次未修改源码；用例统计与报告见验证产物下载。'
                : `验证修复 ${effective.files.length} 个文件（迁移缺陷回流修复），发布状态见上方提示。`}
            </p>
          }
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
      <aside className={styles.files} id="verify-file-picker" aria-label="修复文件列表">
        {noFix && reports.length ? (
          <VerifyReportCard reports={reports} compact />
        ) : (
          <FileTree
            files={effective.files}
            expandFolders
            unlinked={0}
            selectedPath={file?.path}
            onSelect={(path) => {
              setSelected(path)
              pickerButton.current?.focus()
            }}
          />
        )}
      </aside>
    </div>
  )
}
