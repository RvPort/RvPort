import {
  lazy,
  type ReactNode,
  Suspense,
  useContext,
  useLayoutEffect,
  useRef,
  useState
} from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router'
import { Button } from 'antd'

import { isMigrationWorkspaceLocked } from '../../MigrationRun/runs'
import { ProjectOverviewContext } from '../../ProjectOverviewContext'
import { projectMigrationPath, projectViewPath } from '../../projectView'
import RecordViewTitle from '../components/RecordViewTitle'
import StageSurface from '../components/StageSurface'
import StageViewLoading from '../components/StageViewLoading'
import type { StageDrawerProps } from '../types'
import AiMigrationFlow from './AiMigrationFlow'
import ConfirmedRepairEntry from './ConfirmedRepairEntry'

import styles from './index.module.scss'

const MigrationRun = lazy(() => import('../../MigrationRun'))

export default function ManualRepair(props: StageDrawerProps) {
  const navigate = useNavigate()
  const { pathname, state } = useLocation()
  const [searchParams, setSearchParams] = useSearchParams()
  const [detailTitle, setDetailTitle] = useState<ReactNode>(null)
  const refreshEntry = useRef<(() => void) | null>(null)
  const fromHistory = state?.fromMigrationHistory === true
  const overview = useContext(ProjectOverviewContext)?.data
  const source = overview?.currentContext.activeSourceRevision
  const sourceWorkspace = overview?.sourceWorkspace
  const baselineSourceId = sourceWorkspace?.baselineRevisionId ?? source?.id
  const sourceLocked = isMigrationWorkspaceLocked(sourceWorkspace?.state)
  const { projectId, migrationRunId, visible, onClose, onStageChange, onDirtyChange } = props
  const view = searchParams.get('view')
  const history = !migrationRunId && view === 'history'
  const [manualProject, setManualProject] = useState<string>()
  const manual = Boolean(
    visible && projectId && !history && !migrationRunId && manualProject === projectId
  )
  const manualButton = useRef<HTMLButtonElement>(null)
  const returning = useRef(false)
  useLayoutEffect(() => {
    if (!manual && returning.current) {
      manualButton.current?.focus({ preventScroll: true })
      returning.current = false
    }
  }, [manual])
  if (manualProject && !manual) setManualProject(undefined)
  const openHistory = () => {
    if (migrationRunId && projectId) {
      void navigate(`${projectViewPath(projectId, 'workflow', 'manual')}?view=history`, {
        replace: fromHistory
      })
    } else {
      setSearchParams({ view: 'history' })
    }
  }
  const returningToHistory = fromHistory && Boolean(migrationRunId)
  const title = history ? (
    <RecordViewTitle
      backLabel="返回迁移修复"
      title="迁移修复 · 运行历史"
      onBack={() => void navigate(pathname, { replace: true })}
    />
  ) : returningToHistory ? (
    <RecordViewTitle backLabel="返回运行历史" title="迁移修复" onBack={openHistory} />
  ) : (
    'AI 迁移流程'
  )
  return (
    <StageSurface
      executionLogs
      visible={visible}
      onClose={onClose}
      title={
        manual ? (
          <RecordViewTitle
            autoFocus
            backLabel="返回 AI 迁移流程"
            title="人工修复 · 已确认清单"
            onBack={() => {
              returning.current = true
              setManualProject(undefined)
            }}
          />
        ) : (
          (detailTitle ?? title)
        )
      }
      extra={
        projectId && !manual && !history && !migrationRunId && !detailTitle ? (
          <Button ref={manualButton} type="link" onClick={() => setManualProject(projectId)}>
            人工修复
          </Button>
        ) : undefined
      }
      panelTitleVisible
      refresh={
        !migrationRunId && !manual
          ? { label: '刷新迁移修复', onClick: () => refreshEntry.current?.() }
          : undefined
      }
      historyLabel="运行历史"
      onHistory={!manual && !history && !returningToHistory ? openHistory : undefined}
      styles={{
        header: { container: 'migration-header / inline-size' },
        body: !history
          ? { display: 'flex', flexDirection: 'column', overflowY: 'hidden' }
          : undefined
      }}
    >
      <>
        {visible && projectId && migrationRunId ? (
          <Suspense fallback={<StageViewLoading description="正在打开迁移运行" />}>
            <MigrationRun
              key={`${projectId}:${migrationRunId}`}
              projectId={projectId}
              runId={migrationRunId}
              activeSourceId={baselineSourceId}
              readOnly={sourceLocked}
              workflowStages={props.workflowStages}
              onDirtyChange={onDirtyChange}
              onViewTitleChange={setDetailTitle}
            />
          </Suspense>
        ) : projectId && visible ? (
          <>
            <div className={styles.entry} hidden={manual} data-history={history || undefined}>
              <AiMigrationFlow
                key={`${projectId}:${source?.id ?? ''}`}
                projectId={projectId}
                visible={visible}
                history={history}
                refreshRef={refreshEntry}
                onViewTitleChange={setDetailTitle}
                workflowStages={props.workflowStages}
                onStageChange={onStageChange}
                onOpenRun={(runId, review) =>
                  void navigate(projectMigrationPath(projectId, runId, review))
                }
              />
            </div>
            {manual && (
              <section className={styles.manualEntry} aria-label="已确认清单">
                <ConfirmedRepairEntry key={projectId} {...props} />
              </section>
            )}
          </>
        ) : null}
      </>
    </StageSurface>
  )
}
