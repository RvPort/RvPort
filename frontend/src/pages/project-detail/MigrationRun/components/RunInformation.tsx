import { type Ref, useContext } from 'react'
import { skipToken, useQuery } from '@tanstack/react-query'

import type {
  AiMigrationOptimization,
  AiMigrationRun,
  AiMigrationSavedCommit,
  AiMigrationSourcePublication,
  AiMigrationVerification
} from '@/types/project/ai-migration'
import { formatDateTime } from '@/utils/display'

import MigrationInfoGroup from '../../components/MigrationInfoGroup'
import MigrationInputs from '../../components/MigrationInputs'
import { ProjectOverviewContext } from '../../ProjectOverviewContext'
import { projectQueryKeys as keys } from '../../queryKeys'
import { useMigrationBindings } from '../../useMigrationBindings'
import { publicationState } from '../../utils/migrationPublication'
import { runPublication, versionPublication } from '../runSummary'
import type { useMigrationVersion } from '../useMigrationHistory'
import { isReportCommit, reportStatus } from './workflowPresentation'

import styles from './RunInformation.module.scss'

type Version = ReturnType<typeof useMigrationVersion>

export function Identifier({ value }: { value?: string | null }) {
  return value ? <code title={value}>{value.slice(0, 8)}</code> : <>未知</>
}

export default function RunInformation({
  run,
  version,
  historical,
  inline,
  trigger,
  versionToggle,
  onOpen,
  showingVersions,
  reportRecord,
  stagePublication,
  optimization,
  verification
}: {
  run: AiMigrationRun
  version: Version
  historical: boolean
  inline?: boolean
  trigger: Ref<HTMLButtonElement>
  versionToggle: Ref<HTMLButtonElement>
  onOpen: () => void
  showingVersions: boolean
  reportRecord?: AiMigrationVerification
  stagePublication?: AiMigrationSourcePublication
  optimization?: AiMigrationOptimization
  verification?: AiMigrationVerification
}) {
  const overview = useContext(ProjectOverviewContext)
  const project =
    overview?.projectId === run.projectId && !overview.isError ? overview.data : undefined
  const workspace = project?.sourceWorkspace
  const source = project?.currentContext?.activeSourceRevision
  // 抽屉已订阅当前绑定，直达页才需自行请求。历史运行不使用当前绑定。
  const { bindings } = useMigrationBindings(Boolean(project && !inline && !historical))
  const { current, history } = version
  const { data: saved } = useQuery<AiMigrationSavedCommit>({
    queryKey: keys.aiMigrationSavedPublication(run.projectId, run.id, current?.hash),
    queryFn: skipToken
  })
  const result = runPublication(run)
  const baseline =
    run.sourceRevisionId && workspace?.baselineRevisionId === run.sourceRevisionId
      ? workspace.baselineCommit
      : undefined
  const report = isReportCommit(current)
  const repair = reportRecord?.summary?.sourcePublication
  const publishedCommit = report
    ? reportRecord?.summary?.reportPublication?.projectCommit
    : stagePublication
      ? stagePublication.projectCommit
      : current?.reason === 'editor-save'
        ? publicationState(saved?.published) === 'published'
          ? saved?.projectCommit
          : undefined
        : result.commit
  const completed = run.status === 'SUCCEEDED'
  return (
    <div className={styles.groups} role="group" aria-label="本次迁移输入">
      <MigrationInfoGroup title="运行信息">
        <dl>
          <div>
            <dt>运行编号</dt>
            <dd>
              <Identifier value={run.id} />
            </dd>
          </div>
          <div>
            <dt>发起时间</dt>
            <dd>
              <time dateTime={run.createdAt}>{formatDateTime(run.createdAt)}</time>
            </dd>
          </div>
          {run.itemCount > 0 && (
            <div>
              <dt>本次提交范围</dt>
              <dd>{run.itemCount} 条迁移任务项</dd>
            </div>
          )}
        </dl>
      </MigrationInfoGroup>
      <MigrationInputs
        run={run}
        source={source?.id === run.sourceRevisionId ? source : undefined}
        baseline={baseline}
        bindings={historical || !project ? undefined : bindings}
      />
      <MigrationInfoGroup title="版本与发布" toggleRef={versionToggle}>
        <dl>
          <div>
            <dt>迁移版本</dt>
            <dd>
              {history.isPending ? (
                '读取中'
              ) : history.isError ? (
                '读取失败'
              ) : (
                <Identifier value={current?.hash} />
              )}
              {!history.isPending && (completed || version.entry) && (
                <button
                  ref={trigger}
                  type="button"
                  className={styles.link}
                  aria-expanded={showingVersions}
                  onClick={onOpen}
                >
                  版本历史
                </button>
              )}
            </dd>
          </div>
          {completed && (
            <>
              <div>
                <dt>{historical ? '运行时的项目源码' : '项目源码'}</dt>
                <dd>
                  <Identifier value={historical ? result.commit : workspace?.headCommit} />
                </dd>
              </div>
              {report ? (
                <>
                  <div>
                    <dt>提交来源</dt>
                    <dd>验证报告更新</dd>
                  </div>
                  {repair && (
                    <div>
                      <dt>源码修复</dt>
                      <dd>
                        {repair.status === 'NO_FIX'
                          ? '本次无需修复'
                          : versionPublication(run, current, saved, repair)}
                      </dd>
                    </div>
                  )}
                  <div>
                    <dt>验证报告</dt>
                    <dd>{reportStatus(reportRecord?.summary) ?? '发布情况待确认'}</dd>
                  </div>
                </>
              ) : (
                <div>
                  <dt>发布状态</dt>
                  <dd>{versionPublication(run, current, saved, stagePublication)}</dd>
                </div>
              )}
              {!historical && publishedCommit && publishedCommit !== workspace?.headCommit && (
                <div>
                  <dt>
                    {report
                      ? '报告发布时项目提交'
                      : current?.reason === 'editor-save'
                        ? '保存时项目提交'
                        : '运行时项目提交'}
                  </dt>
                  <dd>
                    <Identifier value={publishedCommit} />
                  </dd>
                </div>
              )}
            </>
          )}
          {verification?.summary?.verifiedHead && (
            <div>
              <dt>验证输入</dt>
              <dd>
                <Identifier value={verification.summary.verifiedHead} />
              </dd>
            </div>
          )}
          {optimization?.verifyRunId && optimization.verifyRunId !== verification?.id && (
            <div>
              <dt>优化关联验证</dt>
              <dd>
                <Identifier value={optimization.verifyRunId} />
              </dd>
            </div>
          )}
          {optimization?.summary?.appliedCommit && (
            <div>
              <dt>优化提交</dt>
              <dd>
                <Identifier value={optimization.summary.appliedCommit} />
              </dd>
            </div>
          )}
          {verification && (
            <div>
              <dt>最近验证编号</dt>
              <dd>
                <Identifier value={verification.id} />
              </dd>
            </div>
          )}
        </dl>
      </MigrationInfoGroup>
    </div>
  )
}
