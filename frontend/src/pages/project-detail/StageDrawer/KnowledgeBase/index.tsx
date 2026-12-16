import { lazy, Suspense, useCallback, useState } from 'react'
import { useMutation } from '@tanstack/react-query'
import { Form } from 'antd'

import {
  createEnhancementScan,
  getEnhancementScan
} from '@/api/project/enhancement-scan'
import { WORKFLOW_DRAWER_WIDTHS } from '@/theme'
import { generateUuid } from '@/utils/uuid'

import { projectQueryKeys } from '../../queryKeys'
import PreviousAnalysis from '../components/PreviousAnalysis'
import StageOverview from '../components/StageOverview'
import StageStateNotice from '../components/StageStateNotice'
import StageSurface from '../components/StageSurface'
import StageViewLoading from '../components/StageViewLoading'
import { isStageActive, presentPrerequisites } from '../stagePresentation'
import type { StageDrawerProps } from '../types'
import { KnowledgeBaseFooter, KnowledgeBaseTitle } from './components/drawer-chrome'
import { ScanResults } from './components/ScanResults'
import { initialScanConfig } from './types'
import { useKnowledgeBaseDrawer } from './useKnowledgeBaseDrawer'

import styles from './index.module.scss'

const FindingDetail = lazy(() =>
  import('../components/FindingDetail/index').then((module) => ({ default: module.FindingDetail }))
)
const ScanHistory = lazy(() =>
  import('./components/ScanHistory').then((module) => ({ default: module.ScanHistory }))
)
const ScanInfo = lazy(() =>
  import('./components/ScanInfo').then((module) => ({ default: module.ScanInfo }))
)
const ScanConfig = lazy(() =>
  import('./components/ScanConfig').then((module) => ({ default: module.ScanConfig }))
)
const MigrationInputDetailFooter = lazy(() =>
  import('../components/MigrationInputActions').then((module) => ({
    default: module.MigrationInputDetailFooter
  }))
)

export default function Kb({
  projectId,
  visible,
  stage,
  onClose,
  onStageChange,
  onDirtyChange
}: StageDrawerProps) {
  const [expandedScanId, setExpandedScanId] = useState<string>()
  const [configReady, setConfigReady] = useState(false)
  const {
    latestScan,
    preview,
    readinessQuery,
    submitted,
    isRecordLoading,
    isRecordError,
    refetchRecord,
    clearScanCache,
    findingDetail,
    form,
    handleCreateScan,
    isCreating,
    isCodeContextError,
    isCodeContextLoading,
    isFindingError,
    isFindingLoading,
    isHistoryFetching,
    isScanArtifactsError,
    isScanArtifactsLoading,
    isStageError,
    isStageLoading,
    refetchFinding,
    refetchScanInfo,
    refetchStage,
    refreshHistory,
    setView,
    showConfig,
    showHistory,
    showRecord,
    showScanInfo,
    showResults,
    scan,
    previousScan,
    newBaselineConfirmed,
    scanArtifacts,
    sourceBlocker,
    sourceReady,
    availableBuildId,
    isReadinessLoading,
    view
  } = useKnowledgeBaseDrawer(projectId, visible, onDirtyChange)
  // AI 增强扫描（执行器版）：发起 + 运行状态跟随（基于当前扫描）
  const currentScanId = scan?.id
  const [enhancementRun, setEnhancementRun] = useState<{
    status: string
    runId: string
  } | null>(null)
  const [enhancing, setEnhancing] = useState(false)
  const enhanceMutation = useMutation({
    mutationFn: (scanRunId: string) =>
      createEnhancementScan(projectId ?? '', scanRunId, generateUuid()),
    onSuccess: (data) => {
      const runId = data.runId
      setEnhancementRun({ status: 'PENDING', runId })
      // 轮询运行状态直到终态（10s 间隔）
      const poll = window.setInterval(async () => {
        try {
          const run = await getEnhancementScan(projectId ?? '', runId)
          const status = String(run.status ?? '')
          setEnhancementRun({ status, runId })
          if (['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMEOUT'].includes(status)) {
            window.clearInterval(poll)
            setEnhancing(false)
          }
        } catch {
          window.clearInterval(poll)
          setEnhancing(false)
        }
      }, 10000)
    },
    onError: () => setEnhancing(false)
  })

  const markConfigReady = useCallback(() => {
    form.resetFields()
    form.setFieldsValue(initialScanConfig)
    setConfigReady(true)
  }, [form])
  const openConfig = () => {
    if (!sourceReady || isStageError || isReadinessLoading) return
    setConfigReady(false)
    showConfig()
  }
  const scanStatus = latestScan?.execution?.status ?? latestScan?.result?.status
  const scanInProgress = isCreating || submitted || isStageActive(scanStatus)
  const hasCompletedResult = sourceReady && scan?.status === 'SUCCEEDED' && !scanInProgress
  const inlineScan =
    !hasCompletedResult && !newBaselineConfirmed && !scanInProgress ? previousScan : undefined
  const standardDrawer =
    view.type === 'config' ||
    view.type === 'scan-info' ||
    view.type === 'history' ||
    (view.type === 'results' && !hasCompletedResult && !inlineScan)
  const drawerWidth = standardDrawer ? WORKFLOW_DRAWER_WIDTHS.standard : WORKFLOW_DRAWER_WIDTHS.wide
  const manageSource = onStageChange ? () => onStageChange('assets') : undefined
  const scanPrerequisites = presentPrerequisites(
    readinessQuery.data?.prerequisites.filter((item) => item.key !== 'SOURCE_BASELINE') ?? [],
    onStageChange
  ).map((item) =>
    item.key === 'X86_BUILD'
      ? {
          ...item,
          label: 'x86 构建（可选增强）',
          optional: true,
          hint: '匹配的编译数据库会自动用于增强扫描。'
        }
      : item
  )
  const showParentView = () => {
    if (view.type === 'record') return showHistory()
    if (view.type === 'detail')
      return view.returnTo === 'record' ? showRecord(view.scanId) : showResults()
    if (view.type === 'scan-info') {
      if (view.returnTo === 'history') return showHistory()
      if (view.returnTo === 'record') return showRecord(view.scanId)
    }
    return showResults()
  }

  return (
    <StageSurface
      executionLogs
      size={drawerWidth}
      onHistory={view.type === 'results' ? showHistory : undefined}
      afterOpenChange={(open) => {
        if (open) return
        clearScanCache()
        setConfigReady(false)
        setView({ type: 'results' })
      }}
      refresh={
        view.type === 'history'
          ? {
              label: '刷新扫描记录',
              loading: isHistoryFetching,
              onClick: () => void refreshHistory()
            }
          : view.type === 'results'
            ? {
                label: '刷新知识库扫描',
                loading: isStageLoading,
                onClick: () => void refetchStage()
              }
            : undefined
      }
      footer={
        view.type === 'config' && configReady ? (
          <KnowledgeBaseFooter
            isCreating={isCreating}
            sourceReady={sourceReady && !isReadinessLoading && !isStageError}
            view={view}
            onCreateScan={() => void handleCreateScan()}
            onShowResults={showResults}
          />
        ) : undefined
      }
      loading={false}
      panelTitleVisible={view.type !== 'results'}
      panelScrollKey={`${view.type}:${'scanId' in view ? view.scanId : ''}:${'findingId' in view ? view.findingId : ''}`}
      title={
        <KnowledgeBaseTitle
          disabled={isCreating && view.type === 'config'}
          stage={stage}
          view={view}
          onBack={showParentView}
        />
      }
      visible={visible}
      onClose={onClose}
    >
      {preview ? (
        <p className={styles.previewNotice} role="status">
          模拟数据 · 仅用于预览知识库扫描，不会创建真实任务。
        </p>
      ) : null}
      <Suspense
        fallback={
          <StageViewLoading
            description="正在加载扫描视图"
            variant={view.type === 'config' ? 'form' : view.type === 'history' ? 'table' : 'detail'}
          />
        }
      >
        {view.type === 'config' ? (
          <Form
            disabled={isCreating}
            form={form}
            initialValues={initialScanConfig}
            layout="vertical"
          >
            <ScanConfig
              sourceReady={sourceReady || isReadinessLoading}
              sourceBlocker={sourceBlocker}
              readinessError={isStageError}
              preview={preview}
              availableBuildId={availableBuildId}
              onManageSource={manageSource}
              onReady={markConfigReady}
            />
          </Form>
        ) : null}
        {view.type === 'detail' ? (
          isFindingError ? (
            <StageStateNotice
              description="无法读取该扫描结果，请重新加载。"
              embedded
              primaryAction={{ label: '重新加载', onClick: () => void refetchFinding() }}
              secondaryActions={[{ label: '返回', onClick: showParentView }]}
              title="扫描结果详情加载失败"
              variant="request-error"
            />
          ) : (
            <FindingDetail
              codeContextError={isCodeContextError}
              codeContextLoading={isCodeContextLoading}
              detail={findingDetail}
              loading={isFindingLoading}
              reportActions={
                view.returnTo === 'results' &&
                findingDetail &&
                scan &&
                scan.currentSourceRevision !== false ? (
                  <Suspense fallback={null}>
                    <MigrationInputDetailFooter
                      invalidateQueryKeys={[
                        projectQueryKeys.knowledgeBaseFinding(findingDetail.id),
                        projectQueryKeys.knowledgeBaseFindings(scan.id)
                      ]}
                      migrationInputRefId={findingDetail.migrationInputRefId}
                      projectId={projectId ?? ''}
                      sourceRefId={findingDetail.id}
                      sourceRevisionId={scan.sourceRevisionId}
                      sourceType="KB_FINDING"
                      status={findingDetail.migrationInputStatus}
                    />
                  </Suspense>
                ) : undefined
              }
              showMigrationInputStatus={view.returnTo !== 'results'}
            />
          )
        ) : null}
        {view.type === 'scan-info' ? (
          <ScanInfo
            artifacts={scanArtifacts}
            error={isScanArtifactsError}
            loading={isScanArtifactsLoading}
            scan={scan}
            onRetry={() => void refetchScanInfo()}
            onEnhance={() => {
              if (!currentScanId) return
              setEnhancing(true)
              enhanceMutation.mutate(currentScanId)
            }}
            enhancing={enhancing}
            enhancementRun={enhancementRun}
          />
        ) : null}
        {view.type === 'history' ? (
          <ScanHistory projectId={projectId ?? ''} onOpenScan={showRecord} />
        ) : null}
      </Suspense>
      {view.type === 'record' && isRecordLoading ? (
        <StageViewLoading description="正在读取扫描记录" variant="detail" />
      ) : null}
      {view.type === 'record' && isRecordError ? (
        <StageStateNotice
          title="扫描记录加载失败"
          description="请重新读取此记录。"
          variant="request-error"
          primaryAction={{ label: '重新加载', onClick: () => void refetchRecord() }}
        />
      ) : null}
      {view.type === 'record' && scan ? (
        <ScanResults
          projectId={projectId ?? ''}
          readOnly
          scan={scan}
          onOpenFinding={(findingId) =>
            setView({ findingId, returnTo: 'record', scanId: scan.id, type: 'detail' })
          }
          onShowScanInfo={() => showScanInfo(scan.id, 'record')}
        />
      ) : null}
      {view.type === 'results' ? (
        <>
          <StageOverview
            compact
            executionProjectId={projectId ?? ''}
            label="知识库扫描"
            request={{
              loading: isStageLoading || isReadinessLoading,
              error: isStageError,
              hasData: Boolean(readinessQuery.data && latestScan),
              reload: () => void refetchStage()
            }}

            gate={{
              ready: sourceReady,
              prerequisites: sourceBlocker?.title
                ? scanPrerequisites.filter((item) => item.optional)
                : scanPrerequisites,
              blockedTitle: sourceBlocker?.title ?? '导入源码后即可扫描',
              blockedDescription: sourceBlocker?.title ? sourceBlocker.description : undefined,
              blockedAction: manageSource
                ? { label: '前往源码管理', onClick: manageSource }
                : undefined,
              readyTitle: newBaselineConfirmed ? '新基线待扫描' : '可以开始扫描',
              readyDescription: newBaselineConfirmed
                ? '新基线已确认，请重新扫描当前源码。'
                : '扫描当前源码，识别架构相关实现和迁移风险。',
              staleDescription: newBaselineConfirmed
                ? '新基线已确认，请重新扫描当前源码。'
                : inlineScan
                  ? '当前基线暂无扫描结果。'
                  : undefined
            }}
            result={{
              record: latestScan?.result ?? undefined,
              execution: latestScan?.execution,
              status: scanStatus,
              freshness: latestScan?.freshness,
              hasResult: Boolean(scan)
            }}
            operation={{
              submitting: isCreating || submitted,
              start: {
                label: newBaselineConfirmed ? '重新扫描当前基线' : '新建扫描',
                onClick: openConfig
              }
            }}
          >
            {scan ? (
              <ScanResults
                projectId={projectId ?? ''}
                scan={scan}
                onOpenFinding={(findingId) =>
                  setView({ findingId, returnTo: 'results', scanId: scan.id, type: 'detail' })
                }
                onRescan={sourceReady && !isStageError ? openConfig : undefined}
                newerBuildAvailable={
                  preview
                    ? Boolean(scan.inputX86BuildId === null && availableBuildId)
                    : scan.enhancementAvailable === true
                }
                onShowScanInfo={() => showScanInfo(scan.id)}
              />
            ) : null}
          </StageOverview>
          {inlineScan ? (
            <PreviousAnalysis
              title="最近一次成功扫描"
              expanded={expandedScanId === inlineScan.id}
              onToggle={() =>
                setExpandedScanId(expandedScanId === inlineScan.id ? undefined : inlineScan.id)
              }
            >
              <ScanResults
                key={inlineScan.id}
                projectId={projectId ?? ''}
                scan={inlineScan}
                readOnly
                onOpenFinding={(findingId) =>
                  setView({
                    findingId,
                    returnTo: 'previous',
                    scanId: inlineScan.id,
                    type: 'detail'
                  })
                }
                onShowScanInfo={() => showScanInfo(inlineScan.id)}
              />
            </PreviousAnalysis>
          ) : null}
        </>
      ) : null}
    </StageSurface>
  )
}
