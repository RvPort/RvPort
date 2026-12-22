import { useState } from 'react'
import { useIsFetching, useQuery, useQueryClient } from '@tanstack/react-query'
import { Form } from 'antd'

import { getProjectBuildValidationLatest } from '@/api/project/build-validation'
import { isKbPreviewProject } from '@/api/project/kbPreview'
import {
  createProjectKnowledgeBaseScan,
  getProjectKnowledgeBaseFinding,
  getProjectKnowledgeBaseFindingCodeContext,
  getProjectKnowledgeBaseScan,
  getProjectKnowledgeBaseScanArtifacts,
  getProjectKnowledgeBaseScanLatest,
  getProjectKnowledgeBaseScans
} from '@/api/project/knowledge-base'
import { getProjectStageReadiness } from '@/api/project/workflow'
import { readAllPages } from '@/api/readAllPages'
import { useSubmissionSession } from '@/hooks/useSubmissionSession'
import type { ProjectStageReadiness } from '@/types/project'
import type { ProjectKnowledgeBaseScanConfig } from '@/types/project/knowledge-base'
import { feedback } from '@/utils/feedback'

import { useProjectTaskEventsConnected } from '../../projectTaskEventConnection'
import { projectQueryKeys } from '../../queryKeys'
import { useStageDraft } from '../components/useStageDraft'
import { useStageSubmission } from '../components/useStageSubmission'
import { isStageActive } from '../stagePresentation'
import { initialScanConfig, type KnowledgeBaseView } from './types'

function getScanSourceBlocker(readiness?: ProjectStageReadiness) {
  const prerequisites = readiness?.prerequisites ?? []
  const source = prerequisites.find((item) => item.key === 'ACTIVE_SOURCE')
  const baseline = prerequisites.find((item) => item.key === 'SOURCE_BASELINE')

  if (baseline?.reasonCode === 'SOURCE_BASELINE_PENDING' && baseline.status !== 'SATISFIED') {
    return {
      title: '有新提交待确认',
      description: '源码已有新提交。请在源码管理中将最新提交确认为分析基线，再开始扫描。'
    }
  }
  if (source?.status !== 'SATISFIED') {
    return { description: '当前没有可用源码版本，请先完成源码导入并建立分析基线。' }
  }
  // Preview and older readiness responses can contain only the active source prerequisite.
  if (baseline && baseline.status !== 'SATISFIED') {
    return {
      title: '分析基线暂不可用',
      description:
        typeof baseline.details.message === 'string' && baseline.details.message
          ? baseline.details.message
          : '请前往源码管理检查当前分析基线。'
    }
  }
}

function getScanSubmissionContext(projectId?: string, readiness?: ProjectStageReadiness) {
  return `${projectId}:${readiness?.context.sourceRevisionId}:${readiness?.context.runtimeEnvironmentVersion}`
}

export function useKnowledgeBaseDrawer(
  projectId: string | undefined,
  visible: boolean,
  onDirtyChange?: (dirty: boolean) => void
) {
  const [view, setView] = useState<KnowledgeBaseView>({ type: 'results' })
  const eventsConnected = useProjectTaskEventsConnected(projectId ?? '')
  const preview = isKbPreviewProject(projectId ?? '')
  const [form] = Form.useForm<ProjectKnowledgeBaseScanConfig>()
  const draft = Form.useWatch([], { form, preserve: true }) as
    Partial<ProjectKnowledgeBaseScanConfig> | undefined
  const { markSubmitted, resetSubmitted } = useStageDraft(
    {
      language: draft?.language ?? initialScanConfig.language,
      sourceArch: draft?.sourceArch ?? initialScanConfig.sourceArch,
      scope: draft?.scope ?? initialScanConfig.scope,
      excludedDirectoryNames:
        draft?.excludedDirectoryNames ?? initialScanConfig.excludedDirectoryNames,
      excludedPaths: draft?.excludedPaths ?? initialScanConfig.excludedPaths,
      useX86Build: draft?.useX86Build ?? initialScanConfig.useX86Build
    },
    initialScanConfig,
    visible && view.type === 'config',
    onDirtyChange
  )
  const queryClient = useQueryClient()
  const readinessQuery = useQuery({
    queryKey: projectQueryKeys.readiness(projectId, 'kb'),
    queryFn: () => getProjectStageReadiness(projectId ?? '', 'kb'),
    enabled: visible && Boolean(projectId) && (view.type === 'results' || view.type === 'config')
  })
  const sourceBlocker = getScanSourceBlocker(readinessQuery.data)
  const sourceReady = !sourceBlocker
  const buildPrerequisite = readinessQuery.data?.prerequisites.find(
    (item) => item.key === 'X86_BUILD'
  )
  const x86BuildReady = buildPrerequisite?.status === 'SATISFIED'
  const previewBuildQuery = useQuery({
    queryKey: [...projectQueryKeys.overview(projectId), 'kb-current-build'],
    queryFn: () => getProjectBuildValidationLatest(projectId ?? '', 'SOURCE_ONLY'),
    enabled:
      preview &&
      visible &&
      Boolean(projectId) &&
      (view.type === 'results' || view.type === 'config')
  })
  const build = preview ? previewBuildQuery.data?.result : undefined
  const availableBuildId = preview
    ? build?.status === 'SUCCEEDED' && previewBuildQuery.data?.freshness === 'CURRENT'
      ? build.id
      : undefined
    : x86BuildReady
      ? (buildPrerequisite.referenceId ?? undefined)
      : undefined
  const queryKey = projectQueryKeys.knowledgeBaseScans(projectId)
  const {
    data: latestScan,
    isError: isLatestScanError,
    isLoading: isLatestScanLoading,
    refetch: refetchLatestScan
  } = useQuery({
    queryKey: [...projectQueryKeys.knowledgeBaseScans(projectId), 'latest'],
    queryFn: () => getProjectKnowledgeBaseScanLatest(projectId ?? ''),
    enabled: visible && Boolean(projectId) && view.type === 'results',
    refetchInterval: (query) =>
      !eventsConnected &&
      isStageActive(query.state.data?.execution?.status ?? query.state.data?.result?.status)
        ? 15000
        : false
  })
  // 当前结果详情直接复用 latest scan；历史详情保持历史结果页已建立的 scan 查询。
  const selectedScanId =
    view.type === 'record' ||
    view.type === 'scan-info' ||
    (view.type === 'detail' && view.returnTo !== 'results')
      ? view.scanId
      : undefined
  const {
    data: selectedScan,
    isError: isScanError,
    isLoading: isScanLoading,
    refetch: refetchScan
  } = useQuery({
    queryKey: projectQueryKeys.knowledgeBaseScan(selectedScanId),
    queryFn: () => getProjectKnowledgeBaseScan(selectedScanId ?? ''),
    enabled: visible && Boolean(selectedScanId),
    refetchInterval: (query) =>
      !eventsConnected && isStageActive(query.state.data?.status) ? 15000 : false,
    gcTime: 0,
    refetchOnMount: 'always',
    staleTime: 0
  })
  const currentScan =
    latestScan?.freshness === 'CURRENT' ? (latestScan.result ?? undefined) : undefined
  const latestSuccess = latestScan?.result?.status === 'SUCCEEDED' ? latestScan.result : undefined
  const newBaselineConfirmed =
    sourceReady &&
    Number(
      readinessQuery.data?.prerequisites.find((item) => item.key === 'SOURCE_BASELINE')?.details
        .baselineGeneration
    ) > 1
  const submissionContext = getScanSubmissionContext(projectId, readinessQuery.data)
  const submission = useStageSubmission(
    latestScan?.execution?.id ?? latestScan?.result?.id,
    submissionContext
  )
  const previousScanQuery = useQuery({
    queryKey: projectQueryKeys.recentSuccessfulScan(projectId),
    queryFn: () =>
      getProjectKnowledgeBaseScans(projectId ?? '', {
        includeStale: true,
        status: 'SUCCEEDED',
        sortBy: 'finishedAt',
        sortDirection: 'desc',
        page: 1,
        pageSize: 1
      }),
    enabled:
      visible &&
      !preview &&
      !newBaselineConfirmed &&
      !submission.pending &&
      !isStageActive(latestScan?.execution?.status ?? latestScan?.result?.status) &&
      Boolean(projectId && latestScan?.freshness !== 'EMPTY' && latestScan) &&
      view.type === 'results' &&
      !latestSuccess
  })
  const previousScan =
    latestSuccess ?? previousScanQuery.data?.items.find((item) => item.status === 'SUCCEEDED')
  const scan = selectedScanId ? selectedScan : currentScan
  const scanId = selectedScanId ?? currentScan?.id
  const isStageError =
    readinessQuery.isError || isLatestScanError || (view.type === 'results' && isScanError)
  const isStageLoading =
    isLatestScanLoading || (view.type === 'results' && Boolean(selectedScanId) && isScanLoading)
  const refetchStage = async () => {
    await Promise.all([
      readinessQuery.refetch(),
      refetchLatestScan(),
      queryClient.invalidateQueries({ queryKey: projectQueryKeys.recentSuccessfulScan(projectId) }),
      ...(previousScan
        ? [
            queryClient.invalidateQueries({
              queryKey: projectQueryKeys.knowledgeBaseFindings(previousScan.id)
            })
          ]
        : [])
    ])
  }
  const findingId = view.type === 'detail' ? view.findingId : undefined
  const {
    data: scanArtifacts,
    isError: isScanArtifactsError,
    isLoading: isScanArtifactsLoading,
    refetch: refetchScanArtifacts
  } = useQuery({
    queryKey: projectQueryKeys.knowledgeBaseScanArtifacts(scanId),
    queryFn: ({ signal }) =>
      readAllPages(
        (page, pageSize) => getProjectKnowledgeBaseScanArtifacts(scanId ?? '', { page, pageSize }),
        { signal }
      ),
    enabled: visible && view.type === 'scan-info' && Boolean(scanId)
  })
  const {
    data: finding,
    isLoading: isFindingLoading,
    isError: isFindingError,
    refetch: refetchFinding
  } = useQuery({
    queryKey: projectQueryKeys.knowledgeBaseFinding(findingId),
    queryFn: () => getProjectKnowledgeBaseFinding(findingId ?? ''),
    enabled: visible && Boolean(findingId)
  })
  const hasProjectedSourceLocation = Boolean(finding?.filePath && finding.lineStart)
  const {
    data: codeContext,
    isLoading: isCodeContextLoading,
    isError: isCodeContextError
  } = useQuery({
    queryKey: projectQueryKeys.knowledgeBaseFindingCodeContext(findingId),
    queryFn: () => getProjectKnowledgeBaseFindingCodeContext(findingId ?? ''),
    enabled: visible && Boolean(findingId) && hasProjectedSourceLocation,
    retry: false
  })
  const findingDetail = finding ? { ...finding, codeContext } : undefined
  const scanSubmission = useSubmissionSession(
    `kb-scan:${submissionContext}`,
    visible && view.type === 'config'
  )
  const showResults = () => setView({ type: 'results' })
  const showConfig = () => {
    resetSubmitted()
    setView({ type: 'config' })
  }
  const showHistory = () => setView({ type: 'history' })
  const showRecord = (selectedScanId: string) => setView({ scanId: selectedScanId, type: 'record' })
  const showScanInfo = (
    selectedScanId: string,
    returnTo: 'history' | 'results' | 'record' = 'results'
  ) => setView({ returnTo, scanId: selectedScanId, type: 'scan-info' })
  const isHistoryFetching = useIsFetching({ queryKey: [...queryKey, 'history'] }) > 0
  const handleCreateScan = () =>
    scanSubmission.run(async (isCurrent) => {
      if (
        readinessQuery.isError ||
        isLatestScanError ||
        submission.pending ||
        isStageActive(latestScan?.execution?.status ?? latestScan?.result?.status)
      )
        return
      if (sourceBlocker) {
        feedback.error(sourceBlocker.description)
        return
      }
      try {
        const values = await form.validateFields()
        if (!isCurrent()) return
        const currentReadiness = await readinessQuery.refetch({ cancelRefetch: false })
        if (!isCurrent()) return
        if (currentReadiness.isError) {
          feedback.error('暂时无法确认扫描条件，请刷新后重试。')
          return
        }
        const blocker = getScanSourceBlocker(currentReadiness.data)
        if (blocker) {
          feedback.error(blocker.description)
          return
        }
        if (getScanSubmissionContext(projectId, currentReadiness.data) !== submissionContext) {
          feedback.error('扫描上下文已更新，请核对配置后重试。')
          return
        }
        await createProjectKnowledgeBaseScan(projectId ?? '', values)
        if (!isCurrent()) return
        if (preview) {
          await Promise.all([
            queryClient.invalidateQueries({ queryKey: [...queryKey, 'latest'] }),
            queryClient.invalidateQueries({ queryKey: projectQueryKeys.overview(projectId) }),
            queryClient.invalidateQueries({ queryKey: [...queryKey, 'history'] })
          ])
        }
        submission.markSubmitted()
        markSubmitted()
        showResults()
        feedback.success('知识库扫描已启动')
      } catch {
        // Form validation and the API interceptor display errors; keep the draft for retry.
      }
    })
  return {
    latestScan,
    preview,
    readinessQuery,
    submitted: submission.pending,
    isRecordLoading: isScanLoading,
    isRecordError: isScanError,
    refetchRecord: refetchScan,
    clearScanCache: () => {
      queryClient.removeQueries({ queryKey })
      for (const cachedScanId of new Set([currentScan?.id, scanId].filter(Boolean))) {
        queryClient.removeQueries({ queryKey: projectQueryKeys.knowledgeBaseScan(cachedScanId) })
        queryClient.removeQueries({
          queryKey: projectQueryKeys.knowledgeBaseScanArtifacts(cachedScanId)
        })
        queryClient.removeQueries({
          queryKey: projectQueryKeys.knowledgeBaseFindings(cachedScanId)
        })
      }
    },
    findingDetail,
    form,
    handleCreateScan,
    isCreating: scanSubmission.busy,
    isFindingError,
    isFindingLoading,
    isCodeContextError,
    isCodeContextLoading,
    isScanArtifactsError,
    isScanArtifactsLoading,
    isStageError,
    isStageLoading,
    refetchFinding,
    refetchScanArtifacts,
    refetchScanInfo: () => Promise.all([refetchScan(), refetchScanArtifacts()]),
    refetchStage,
    refreshHistory: () =>
      queryClient.invalidateQueries({
        queryKey: [...queryKey, 'history']
      }),
    isHistoryFetching,
    scanId,
    setView,
    showConfig,
    showHistory,
    showRecord,
    showScanInfo,
    showResults,
    scan,
    scanArtifacts,
    previousScan,
    newBaselineConfirmed,
    latestScanFreshness: latestScan?.freshness,
    sourceBlocker,
    sourceReady,
    x86BuildReady,
    availableBuildId,
    isReadinessLoading: readinessQuery.isLoading,
    view
  }
}
