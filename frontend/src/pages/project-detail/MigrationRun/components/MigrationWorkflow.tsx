import { type ReactNode, useRef, useState } from 'react'

import type { AiMigrationRun } from '@/types/project/ai-migration'
import type { ProjectTaskStatus } from '@/types/project/task'

import MigrationFlowSteps from '../../components/MigrationFlowSteps'
import type { useMigrationVersion } from '../useMigrationHistory'
import type { MigrationStages } from '../useMigrationStages'
import OptimizationPanel from './OptimizationPanel'
import RunInformation from './RunInformation'
import VerificationPanel from './VerificationPanel'
import VersionDetails from './VersionDetails'
import {
  migrationWorkflowSteps,
  reportVerification,
  verificationVersion
} from './workflowPresentation'

export default function MigrationWorkflow({
  run,
  stages,
  status,
  readOnly,
  reviewing,
  inline,
  version,
  initialPath,
  onEdit,
  historical,
  children,
  initialStep
}: {
  run: AiMigrationRun
  stages: MigrationStages
  status: ProjectTaskStatus
  readOnly: boolean
  reviewing: boolean
  inline?: boolean
  version: ReturnType<typeof useMigrationVersion>
  initialPath?: string
  onEdit?: (stage: number) => void
  historical: boolean
  initialStep?: number
  children: (next?: { label: string; open: () => void }) => ReactNode
}) {
  const [showingVersions, setShowingVersions] = useState(false)
  const trigger = useRef<HTMLButtonElement>(null)
  const versionToggle = useRef<HTMLButtonElement>(null)
  const closeVersions = () => {
    if (!showingVersions) return
    version.select(undefined)
    setShowingVersions(false)
  }
  const ready = status === 'SUCCEEDED' && run.status === 'SUCCEEDED'
  const { verification: records, optimization, verifying, optimizing, busy, prerequisite } = stages
  const latest = verifying ?? records.data?.[0]
  const skip =
    ready &&
    records.isSuccess &&
    !latest &&
    run.itemCount > 0 &&
    run.falsePositiveCount === run.itemCount &&
    run.doneCount === 0 &&
    run.pendingCount === 0
  const applicability = verificationVersion(latest, version.current?.hash, version.history.data)
  const steps = migrationWorkflowSteps(
    status === 'SUCCEEDED' ? run.status : status,
    latest,
    records.isPending,
    records.isError,
    skip,
    applicability,
    optimizing ?? optimization.data?.[0],
    optimization.isError,
    optimization.isPending,
    Boolean(prerequisite),
    stages.optimizationResult.query.data,
    stages.optimizationResult.available && stages.optimizationResult.query.isPending
  )
  const canViewVerification = ready && !skip && (!historical || Boolean(latest) || records.isError)
  const canViewOptimization =
    ready &&
    Boolean((prerequisite && !historical) || optimization.data?.length || optimization.isError)
  return (
    <MigrationFlowSteps
      steps={steps}
      reviewing={reviewing}
      information={
        <RunInformation
          run={run}
          version={version}
          historical={historical}
          inline={inline}
          trigger={trigger}
          versionToggle={versionToggle}
          verification={records.isSuccess ? latest : undefined}
          optimization={optimizing ?? optimization.data?.[0]}
          reportRecord={
            records.isSuccess
              ? reportVerification(version.current, version.history.data, records.data)
              : undefined
          }
          stagePublication={
            stages.known && version.current?.hash
              ? (optimization.data?.find(
                  (row) => row.summary?.appliedCommit === version.current?.hash
                )?.summary?.sourcePublication ??
                records.data?.find(
                  (row) =>
                    row.summary?.verifyEndHead === version.current?.hash &&
                    row.summary?.sourcePublication?.status !== 'NO_FIX'
                )?.summary?.sourcePublication)
              : undefined
          }
          showingVersions={showingVersions}
          onOpen={() => (showingVersions ? closeVersions() : setShowingVersions(true))}
        />
      }
      versions={
        showingVersions && (
          <VersionDetails
            version={version}
            run={run}
            path={initialPath}
            records={records.isSuccess ? records.data : undefined}
            optimizations={optimization.isSuccess ? optimization.data : undefined}
            visible
            readOnly={readOnly || busy || !stages.known}
            onBack={() => {
              closeVersions()
              const opener = trigger.current?.closest('[hidden]')
                ? versionToggle.current
                : trigger.current
              opener?.focus()
            }}
          />
        )
      }
      showingVersions={showingVersions}
      onExitVersions={closeVersions}
      initialStep={
        initialStep ?? (!ready || stages.pending ? undefined : optimizing ? 2 : verifying ? 1 : 0)
      }
      verification={
        canViewVerification &&
        ((open: () => void) => (
          <VerificationPanel
            onOptimize={canViewOptimization ? open : undefined}
            stages={stages}
            projectId={run.projectId}
            migrationRun={run}
            version={applicability}
            onOpenEditor={onEdit && (() => onEdit(1))}
          />
        ))
      }
      optimization={
        canViewOptimization && (
          <OptimizationPanel
            currentHead={version.current?.hash}
            prerequisiteVersion={verificationVersion(
              prerequisite,
              version.current?.hash,
              version.history.data
            )}
            stages={stages}
            projectId={run.projectId}
            migrationRun={run}
            onOpenEditor={onEdit && (() => onEdit(2))}
          />
        )
      }
    >
      {(open) => (
        <>
          {children(
            !reviewing &&
              canViewVerification &&
              !busy &&
              !readOnly &&
              (!latest || steps[1].status === 'error')
              ? { label: latest ? '查看验证问题' : '前往构建验证', open }
              : undefined
          )}
          {skip && !reviewing && <p role="status">本次迁移没有可验证的代码改动，无需构建验证。</p>}
        </>
      )}
    </MigrationFlowSteps>
  )
}
