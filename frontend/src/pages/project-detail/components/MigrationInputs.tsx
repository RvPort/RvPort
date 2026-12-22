import { useContext } from 'react'
import { Link } from 'react-router'

import type { ProjectSourceArtifact } from '@/types/project'
import type { AiMigrationRun } from '@/types/project/ai-migration'

import { isAssessmentReportId, projectAssessmentPath } from '../projectView'
import { getSourceDisplayName } from '../utils/sourceDisplayName'
import MigrationInfoGroup from './MigrationInfoGroup'
import { MigrationReportNavigation } from './MigrationReportNavigation'

type MigrationInputsProps = {
  source?: ProjectSourceArtifact | null
  baseline?: string | null
  bindings?: { model: string; agent: string }
} & (
  | { run: AiMigrationRun; projectId?: never; reportId?: never }
  | { run?: never; projectId: string; reportId?: string | null }
)

export default function MigrationInputs({
  source,
  baseline,
  projectId,
  reportId,
  bindings,
  run
}: MigrationInputsProps) {
  const openReport = useContext(MigrationReportNavigation)
  const name = getSourceDisplayName(source)
  const revision = run ? run.sourceRevisionId : source?.id
  const version = baseline || (!run && source?.version) || revision
  const identifier = version && (version === revision || /^[0-9a-f]{12,64}$/i.test(version))
  const report = run ? run.reportId : reportId
  const reportPath = isAssessmentReportId(report)
    ? projectAssessmentPath(run ? run.projectId : projectId, { reportId: report })
    : undefined
  const configuration = run && bindings ? '当前执行配置' : '执行配置'
  return (
    <>
      <MigrationInfoGroup title="迁移输入" defaultOpen={!run}>
        <dl>
          <div>
            <dt>源码</dt>
            <dd title={name ?? undefined}>{name ?? (run ? '未知' : '未配置')}</dd>
          </div>
          <div>
            <dt>{run ? (baseline ? '输入基线' : '输入源码版本 ID') : '分析基线'}</dt>
            <dd title={version ?? undefined}>
              {identifier ? (
                <code>{version.slice(0, 8)}</code>
              ) : (
                version || (run ? '未知' : '未配置')
              )}
            </dd>
          </div>
          {reportPath && (
            <div>
              <dt>评估报告</dt>
              <dd>
                <Link
                  to={reportPath}
                  onClick={(event) => {
                    if (
                      !report ||
                      !openReport ||
                      event.button !== 0 ||
                      event.ctrlKey ||
                      event.shiftKey ||
                      event.altKey ||
                      event.metaKey
                    )
                      return
                    event.preventDefault()
                    openReport(report, event.currentTarget)
                  }}
                >
                  查看报告
                </Link>
              </dd>
            </div>
          )}
        </dl>
      </MigrationInfoGroup>
      <MigrationInfoGroup title={configuration} defaultOpen={!run}>
        {bindings ? (
          <dl>
            <div>
              <dt>迁移模型</dt>
              <dd>{bindings.model}</dd>
            </div>
            <div>
              <dt>Agent</dt>
              <dd>{bindings.agent}</dd>
            </div>
          </dl>
        ) : (
          <p>未记录运行时的模型和 Agent。</p>
        )}
      </MigrationInfoGroup>
    </>
  )
}
