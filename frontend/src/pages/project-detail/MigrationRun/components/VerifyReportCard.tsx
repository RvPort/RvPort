import { lazy, Suspense, useState } from 'react'
import {
  BarChartOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  FileTextOutlined
} from '@ant-design/icons'

import type { AiMigrationVerifyReportView } from '@/types/project/ai-migration'

import type { VerificationResult } from '../stageArtifacts'
import ResultDetails, { ResultGroup } from './ResultDetails'
import StageFile from './StageFile'

import styles from './StageConclusions.module.scss'

const MarkdownFileView = lazy(() => import('@/components/LogCodeBlock/MarkdownFileView'))
type Target = VerificationResult['targets'][number]
function Coverage({ label, value }: { label: string; value: number }) {
  return (
    <div className={styles.coverage}>
      <span>{label}</span>
      <span className={styles.track}>
        <span style={{ width: value + '%' }} />
      </span>
      <strong>{value}%</strong>
    </div>
  )
}
function Report({ report }: { report: AiMigrationVerifyReportView }) {
  const [view, setView] = useState<'report' | 'coverage'>()
  const showReport = view === 'report'
  const showCoverage = view === 'coverage'
  return (
    <>
      <div className={styles.actions}>
        {report.report && (
          <button
            type="button"
            aria-expanded={showReport}
            onClick={() => setView(showReport ? undefined : 'report')}
          >
            <FileTextOutlined aria-hidden />
            {showReport ? '收起' : '查看'}验证报告
          </button>
        )}
        {report.coverage && (
          <button
            type="button"
            aria-expanded={showCoverage}
            onClick={() => setView(showCoverage ? undefined : 'coverage')}
          >
            <BarChartOutlined aria-hidden />
            {showCoverage ? '收起覆盖率明细' : '覆盖率明细'}
          </button>
        )}
      </div>
      {showReport && report.report && (
        <Suspense fallback={<span>正在加载报告…</span>}>
          <MarkdownFileView file="report.md" text={report.report} />
        </Suspense>
      )}
      {showCoverage && report.coverage && <pre className={styles.raw}>{report.coverage}</pre>}
    </>
  )
}
function TargetDetail({
  target,
  report
}: {
  target?: Target
  report?: AiMigrationVerifyReportView
}) {
  return (
    <>
      {target?.reason && (
        <p className={target.status === 'PASS' ? styles.muted : styles.failure}>{target.reason}</p>
      )}
      {target && [target.passed, target.failed, target.skipped].some((x) => x !== undefined) && (
        <div className={styles.cases}>
          测试用例
          {target.passed !== undefined && (
            <span className={styles.success}>
              通过 <b>{target.passed}</b>
            </span>
          )}
          {target.failed !== undefined && (
            <span className={target.failed ? styles.failure : undefined}>
              失败 <b>{target.failed}</b>
            </span>
          )}
          {target.skipped !== undefined && (
            <span>
              跳过 <b>{target.skipped}</b>
            </span>
          )}
        </div>
      )}
      {(target?.line !== undefined || target?.branch !== undefined) && (
        <div className={styles.metrics}>
          {target.line !== undefined && <Coverage label="行覆盖率" value={target.line} />}
          {target.branch !== undefined && <Coverage label="分支覆盖率" value={target.branch} />}
        </div>
      )}
      {target?.reflow && (
        <div className={styles.note}>
          <strong>
            {target.reflow.repaired ? '已自动修复' : '自动修复记录'}
            {target.reflow.rounds ? ' · ' + target.reflow.rounds + ' 轮' : ''}
          </strong>
          {target.reflow.reason && <p>{target.reflow.reason}</p>}
          {target.reflow.files.map((file) => (
            <StageFile key={file} file={file} />
          ))}
        </div>
      )}
      {target?.comparison && (
        <div className={styles.note}>
          <strong>基线对比</strong>
          <p>{target.comparison}</p>
        </div>
      )}
      {target?.benchmark && (
        <div className={styles.note}>
          <strong>基准测试</strong>
          <p>{target.benchmark}</p>
        </div>
      )}
      {report?.report || report?.coverage ? (
        <Report report={report} />
      ) : (
        <span className={styles.muted}>暂无可预览的报告</span>
      )}
    </>
  )
}

export default function VerifyReportCard({
  reports,
  result
}: {
  reports: AiMigrationVerifyReportView[]
  result?: VerificationResult
}) {
  const byName = new Map(result?.targets.map((target) => [target.name, target]))
  const byReport = new Map(reports.map((report) => [report.target, report]))
  const names = byName.size ? byName.keys() : byReport.keys()
  return (
    <>
      <ResultDetails
        title="验证目标"
        collapsible
        items={Array.from(names, (name) => {
          const target = byName.get(name)
          const failed =
            target?.status === 'FAILED' || target?.status === 'FAIL' || target?.status === 'BLOCKED'
          return {
            key: name,
            failed,
            title: (
              <>
                <code>{name}</code>
                {target?.entryCount !== undefined && (
                  <span className={styles.muted}>{target.entryCount} 条迁移项</span>
                )}
                {failed ? (
                  <span className={styles.failure}>
                    <CloseCircleOutlined aria-hidden />{' '}
                    {target?.status === 'BLOCKED' ? '验证受阻' : '未通过'}
                  </span>
                ) : target?.status === 'PASS' ? (
                  <span className={styles.success}>
                    <CheckCircleOutlined aria-hidden /> 通过
                  </span>
                ) : null}
              </>
            ),
            detail: <TargetDetail target={target} report={byReport.get(name)} />
          }
        })}
      />
      {[true, false].map((unneeded) => {
        const rows = result?.skipped.filter((row) => row.unneeded === unneeded)
        return rows?.length ? (
          <ResultGroup
            key={String(unneeded)}
            title={unneeded ? '无需验证的迁移项' : '未验证的迁移项'}
            count={rows.length}
            defaultOpen={false}
          >
            {rows.map((row, index) => (
              <p className={styles.skipped} key={index}>
                <code>{row.id}</code> {row.reason}
              </p>
            ))}
          </ResultGroup>
        ) : null
      })}
    </>
  )
}
