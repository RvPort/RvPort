import { useState } from 'react'

import styles from '../index.module.scss'

/** 验证报告卡片（修订 5）：展示 docs/verification/<目标>/ 已发布的目标列表，可展开报告原文。 */
export default function VerifyReportCard({ reports, compact = false }: {
  reports: { target: string; report: string | null; coverage: string | null }[]
  /** compact：审查视图内嵌形态（无卡片标题，直接目标列表） */
  compact?: boolean
}) {
  const [openTarget, setOpenTarget] = useState<string>()
  const open = reports.find(({ target }) => target === openTarget)
  return (
    <div className={styles.verifyFix} aria-label="验证报告">
      {compact ? null : <h4 className={styles.verifyFixTitle}>验证报告</h4>}
      <ul className={styles.verifyFixFiles} aria-label="验证报告目标">
        {reports.map(({ target }) => (
          <li key={target}>
            <button
              type="button"
              aria-expanded={openTarget === target}
              onClick={() => setOpenTarget(openTarget === target ? undefined : target)}
            >
              docs/verification/{target}/report.md
            </button>
          </li>
        ))}
      </ul>
      {open?.report ? (
        <pre className={styles.reportPreview}>{open.report}</pre>
      ) : null}
      {open?.coverage ? (
        <details className={styles.verifyFixPatch}>
          <summary>覆盖率明细（coverage.txt）</summary>
          <pre>{open.coverage}</pre>
        </details>
      ) : null}
    </div>
  )
}
