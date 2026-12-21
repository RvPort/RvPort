import type { QueryKey } from '@tanstack/react-query'

import type { AiMigrationArtifactKind } from '@/types/project/ai-migration'
import type { ProjectTaskStatus } from '@/types/project/task'
import type { ProjectTaskLogContentType } from '@/types/project/task-log'

import { assessmentReviewQueryKeys } from './assessmentReviewQueryKeys'

export const projectQueryKeys = {
  taskActivity: (projectId: string, taskId?: string) =>
    ['project-task-activity', projectId, taskId] as const,
  specializedAnalyses: (projectId?: string, stageId?: string) =>
    stageId
      ? (['project-specialized-analysis', projectId, stageId] as const)
      : (['project-specialized-analysis', projectId] as const),
  specializedLatest: (projectId?: string, stageId?: string) =>
    [...projectQueryKeys.specializedAnalyses(projectId, stageId), 'latest'] as const,
  specializedRun: (projectId?: string, stageId?: string, runId?: string) =>
    [...projectQueryKeys.specializedAnalyses(projectId, stageId), 'run', runId] as const,
  specializedFindings: (projectId?: string, stageId?: string, runId?: string) =>
    [...projectQueryKeys.specializedAnalyses(projectId, stageId), 'findings', runId] as const,
  specializedFinding: (projectId?: string, stageId?: string, findingId?: string) =>
    [...projectQueryKeys.specializedAnalyses(projectId, stageId), 'finding', findingId] as const,
  detail: (projectId?: string) => ['project', projectId] as const,
  overview: (projectId?: string) => ['project-overview', projectId] as const,
  workflow: (projectId?: string) => ['project-workflow', projectId] as const,
  readinessPrefix: (projectId?: string) => ['project-stage-readiness', projectId] as const,
  readiness: (projectId?: string, stageId?: string) =>
    [...projectQueryKeys.readinessPrefix(projectId), stageId] as const,
  environmentScriptExecution: (executionId?: string) =>
    ['project-environment-script-execution', executionId] as const,
  environmentScriptExecutions: (projectId?: string, environmentId?: string) =>
    ['project-environment-script-executions', projectId, environmentId] as const,
  environments: (projectId?: string) => ['project-environments', projectId] as const,
  environmentOptions: (projectId?: string) => ['project-environment-options', projectId] as const,
  knowledgeBaseScans: (projectId?: string) => ['project-knowledge-base-scans', projectId] as const,
  recentSuccessfulScan: (projectId?: string) =>
    [...projectQueryKeys.knowledgeBaseScans(projectId), 'recent-success'] as const,
  aiMigrations: (projectId?: string) => ['project-ai-migrations', projectId] as const,
  recentSuccessfulMigration: (projectId: string) =>
    [...projectQueryKeys.aiMigrations(projectId), 'recent-success'] as const,
  aiMigrationPage: (projectId: string, page: number) =>
    [...projectQueryKeys.aiMigrations(projectId), 'page', page] as const,
  aiMigrationCurrent: (projectId: string, sourceId?: string) =>
    [...projectQueryKeys.aiMigrations(projectId), 'current', sourceId] as const,
  aiMigrationReadiness: (projectId: string, reportId?: string, draftVersion?: number | null) =>
    ['project-ai-migration-readiness', projectId, reportId, draftVersion] as const,
  aiMigrationRun: (projectId: string, runId: string) =>
    [...projectQueryKeys.aiMigrations(projectId), 'run', runId] as const,
  aiMigrationTask: (projectId: string, taskId?: string | null) =>
    [...projectQueryKeys.aiMigrations(projectId), 'task', taskId] as const,
  aiMigrationVerifications: (projectId: string, runId: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'verifications'] as const,
  aiMigrationOptimizations: (projectId: string, runId: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'optimizations'] as const,
  stageResult: (
    projectId: string | undefined,
    kind: 'verify' | 'optimize',
    id?: string,
    artifactId?: string
  ) => ['migration-stage-result', projectId, kind, id, artifactId] as const,
  aiMigrationOptimizeDiff: (projectId: string, optimizeRunId: string) =>
    [...projectQueryKeys.aiMigrations(projectId), 'optimize-diff', optimizeRunId] as const,
  aiMigrationSavedPublication: (projectId: string, runId: string, head?: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'saved-publication', head] as const,
  aiMigrationHistory: (projectId: string, runId: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'history'] as const,
  aiMigrationManualCommits: (projectId: string, runId: string, head?: string) =>
    [...projectQueryKeys.aiMigrationHistory(projectId, runId), 'manual', head] as const,
  aiMigrationRepoFile: (projectId: string, runId: string, path: string, ref?: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'file', path, ref] as const,
  aiMigrationEditor: (projectId: string, runId: string) =>
    [...projectQueryKeys.aiMigrationRun(projectId, runId), 'editor'] as const,
  aiMigrationEditorFile: (projectId: string, runId: string, ref: string, path: string) =>
    [...projectQueryKeys.aiMigrationEditor(projectId, runId), ref, path] as const,
  aiMigrationArtifacts: (projectId: string, runId: string) =>
    ['ai-migration-artifact', projectId, runId] as const,
  aiMigrationArtifact: (
    projectId: string,
    runId: string,
    kind: AiMigrationArtifactKind,
    artifactId?: string
  ) => [...projectQueryKeys.aiMigrationArtifacts(projectId, runId), kind, artifactId] as const,
  knowledgeBaseScan: (scanId?: string) => ['knowledge-base-scan', scanId] as const,
  knowledgeBaseScanArtifacts: (scanId?: string) =>
    ['knowledge-base-scan-artifacts', scanId] as const,
  knowledgeBaseFindings: (scanId?: string) => ['project-knowledge-base-findings', scanId] as const,
  knowledgeBaseFinding: (findingId?: string) =>
    ['project-knowledge-base-finding', findingId] as const,
  knowledgeBaseFindingCodeContext: (findingId?: string) =>
    [...projectQueryKeys.knowledgeBaseFinding(findingId), 'code-context'] as const,
  reportMigrationSummary: (projectId: string, reportId: string) =>
    ['project-evaluation-report', reportId, 'migration-summary', projectId] as const,
  evaluationReport: (reportId?: string) => ['project-evaluation-report', reportId] as const,
  evaluationReports: (projectId?: string, sourceRevisionId?: string) =>
    sourceRevisionId
      ? (['project-evaluation-reports', projectId, sourceRevisionId] as const)
      : (['project-evaluation-reports', projectId] as const),
  recentSuccessfulAssessment: (projectId: string) =>
    [...projectQueryKeys.evaluationReports(projectId), 'recent-success'] as const,
  buildValidations: (projectId?: string) => ['project-build-validations', projectId] as const,
  automatedTestBuildInputs: (projectId?: string) =>
    [...projectQueryKeys.buildValidations(projectId), 'automated-test-inputs'] as const,
  buildValidation: (buildId?: string) => ['project-build-validation', buildId] as const,
  automatedTests: (projectId?: string, sourceRevisionId?: string) =>
    sourceRevisionId
      ? (['project-automated-tests', projectId, sourceRevisionId] as const)
      : (['project-automated-tests', projectId] as const),
  testComparisons: (projectId?: string, testBatchId?: string) =>
    testBatchId
      ? (['project-test-comparisons', projectId, testBatchId] as const)
      : (['project-test-comparisons', projectId] as const),
  testComparisonPage: (projectId: string | undefined, page: number, pageSize: number) =>
    [...projectQueryKeys.testComparisons(projectId), 'page', page, pageSize] as const,
  optimizationCycles: (projectId?: string) => ['project-optimization-cycles', projectId] as const,
  optimizationLatest: (projectId?: string) =>
    [...projectQueryKeys.optimizationCycles(projectId), 'latest'] as const,
  optimizationCycle: (projectId?: string, cycleId?: string) =>
    ['project-optimization-cycle', projectId, cycleId] as const,
  archives: (projectId?: string) => ['project-archives', projectId] as const,
  archiveLatest: (projectId?: string) =>
    [...projectQueryKeys.archives(projectId), 'latest'] as const,
  archive: (archiveId?: string) => ['project-archive', archiveId] as const,
  x86Builds: (projectId?: string, sourceRevisionId?: string, status?: ProjectTaskStatus) =>
    sourceRevisionId
      ? (['project-build-validations', projectId, 'SOURCE_ONLY', sourceRevisionId, status] as const)
      : (['project-build-validations', projectId, 'SOURCE_ONLY', status] as const),
  dependencyAnalyses: (projectId?: string, sourceRevisionId?: string) =>
    sourceRevisionId
      ? (['project-dependency-analyses', projectId, sourceRevisionId] as const)
      : (['project-dependency-analyses', projectId] as const),
  dependencyAnalysisLatest: (projectId?: string) =>
    [...projectQueryKeys.dependencyAnalyses(projectId), 'latest'] as const,
  dependencyAnalysisResults: (analysisId?: string) =>
    ['dependency-analysis-results', analysisId] as const,
  dependencyAnalysisResult: (resultId?: string) =>
    ['dependency-analysis-result', resultId] as const,
  dependencyAnalysisArtifacts: (analysisId?: string) =>
    ['dependency-analysis-artifacts', analysisId] as const,
  dependencyAutoFixCandidates: (analysisId?: string) =>
    ['dependency-auto-fix-candidates', analysisId] as const,
  logTask: (projectId: string, taskId: string) => ['log-task', projectId, taskId] as const,
  combinedLog: (projectId: string, taskId: string) => ['combined-log', projectId, taskId] as const,
  logWindow: (taskId: string, stream: ProjectTaskLogContentType, offset: number) =>
    [...projectQueryKeys.taskLog(taskId, stream), 'window', offset] as const,
  logSearch: (
    taskId: string,
    stream: ProjectTaskLogContentType,
    logId: string | null,
    term: string
  ) => [...projectQueryKeys.taskLog(taskId, stream), 'search', logId, term] as const,
  taskLog: (taskId?: string, contentType?: ProjectTaskLogContentType) =>
    ['project-task-log-content', taskId, contentType] as const,
  taskLogTranscript: (taskId: string, generation: number) =>
    ['project-task-log-transcript', taskId, generation] as const,
  taskLogIncrements: (taskId?: string) => ['project-task-log-increments', taskId] as const
}

export type ProjectCurrentContextChange = 'runtime-environments' | 'source'

export function projectCurrentContextDependentQueryKeys(
  projectId: string,
  change: ProjectCurrentContextChange
): QueryKey[] {
  const environmentDependentQueryKeys: QueryKey[] = [
    assessmentReviewQueryKeys.project(projectId),
    projectQueryKeys.specializedAnalyses(projectId),
    projectQueryKeys.readiness(projectId, 'memory-order-analysis'),
    projectQueryKeys.readiness(projectId, 'floating-point-analysis'),
    projectQueryKeys.readiness(projectId, 'x86-build'),
    projectQueryKeys.readiness(projectId, 'kb'),
    projectQueryKeys.readiness(projectId, 'rv-dependency-analysis'),
    projectQueryKeys.readiness(projectId, 'report'),
    projectQueryKeys.readiness(projectId, 'build'),
    projectQueryKeys.readiness(projectId, 'test'),
    projectQueryKeys.readiness(projectId, 'archive'),
    projectQueryKeys.buildValidations(projectId),
    projectQueryKeys.dependencyAnalyses(projectId),
    projectQueryKeys.evaluationReports(projectId),
    projectQueryKeys.automatedTests(projectId),
    projectQueryKeys.testComparisons(projectId),
    projectQueryKeys.optimizationCycles(projectId),
    projectQueryKeys.archives(projectId)
  ]

  return change === 'source'
    ? [
        projectQueryKeys.readiness(projectId, 'optimize'),
        projectQueryKeys.knowledgeBaseScans(projectId),
        projectQueryKeys.aiMigrations(projectId),
        ...environmentDependentQueryKeys
      ]
    : environmentDependentQueryKeys
}
