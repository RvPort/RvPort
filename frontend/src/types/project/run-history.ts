export interface TimedRun {
  id: string
  taskId: string
  status: string
  createdAt: string
}
export interface Deployment extends TimedRun {
  sourceRevisionId: string
  environment?: { name: string }
  remotePath: string
  currentRuntimeEnvironment: boolean
  environmentConfigVersion: number
  fileCount: number | null
}
export interface Snapshot {
  id: string
  taskId: string
  status: string
  collectedAt: string | null
  environmentConfigVersion: number
  osName: string
  osVersion: string
  kernelVersion: string
  arch: string
  packageManager: string
}
export interface FixRun extends TimedRun {
  dependencyAnalysisRunId: string
  selectedCount: number
  succeededCount: number
  failedCount: number
  skippedCount: number
  errorSummary: string | null
  rerunDependencyAnalysisTaskId: string | null
  rerunDependencyAnalysisRunId: string | null
}
export interface PackageResult {
  id: string
  status: string
  installPackageName: string
  sourceProviderPackage: string
  errorSummary: string | null
  exitCode: number | null
}
export interface Finding {
  id: string
  severity: string
  title: string
  description: string
  sourceSummary: string
  targetSummary: string
  recommendation: string
  differenceType: string
}
export interface Revision {
  id: string
  active: boolean
  versionLabel: string
  createdAt: string
  versionNote: string
}
export interface Recheck {
  status: string
  previousRevision: Revision | null
  currentRevision: Revision
  recheckRun: { id: string; taskId: string } | null
}
export interface Difference {
  id: string
  title: string
  locationLabel: string
  diffStatus: string
  recommendation: string
  matchReason: string
}
export interface Comparison extends TimedRun {
  errorMessage?: string
  basis?: string
  baseConfirmationId?: string | null
  targetConfirmationId?: string | null
  baseReport: { id: string }
  targetReport: { id: string }
}
export type CompareInput = { baseReportId: string } & (
  | { basis: 'REPORT_FACTS' }
  | { basis: 'CONFIRMED_FIX_LIST'; baseConfirmationId: string; targetConfirmationId: string }
)
