import { type ReactNode, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Alert, Button, Modal, Radio } from 'antd'
import { isAxiosError } from 'axios'

import {
  confirmSourceBaseline,
  getSourceAnalysisChain,
  initializeSourceWorkspace,
  resumeSourceAnalysis
} from '@/api/project/source-workspace'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { ApiErrorResponse } from '@/types'
import type {
  SourceAfterConfirm,
  SourceAnalysisChainStatus,
  SourceBaselineConfirmation,
  SourceWorkspace
} from '@/types/project/source-workspace'
import { feedback } from '@/utils/feedback'
import { generateUuid } from '@/utils/uuid'

import { assessmentReviewQueryKeys } from '../../../assessmentReviewQueryKeys'
import TaskLogLink from '../../../components/TaskLogLink'
import { projectQueryKeys } from '../../../queryKeys'
import { sourceWorkspaceQueryKeys } from '../../../sourceWorkspaceQueryKeys'
import { statusText } from '../../../utils/runStatus'
import { SourceCommitHistory } from './SourceCommitHistory'
import SourceRecords from './SourceRecords'

import styles from '../workspace.module.scss'

const afterConfirmOptions = [
  { value: 'NONE', label: '仅确认基线' },
  { value: 'KB_STANDARD', label: '执行知识库扫描并生成报告' },
  { value: 'KB_AI_ENHANCED', label: '执行知识库扫描并生成 AI 增强报告' }
]
const chainLabels: Record<SourceAnalysisChainStatus, string> = {
  PENDING_KB: '知识库扫描待执行',
  KB_RUNNING: '知识库扫描进行中',
  PENDING_REPORT: '报告待生成',
  REPORT_RUNNING: '报告生成中',
  SUCCEEDED: '扫描及报告生成已完成',
  FAILED: '自动分析未完成',
  BLOCKED: '自动分析暂时受阻',
  SUPERSEDED: '自动分析已被更新的状态替代'
}
const chainRunning = new Set(['PENDING_KB', 'KB_RUNNING', 'PENDING_REPORT', 'REPORT_RUNNING'])
const workspaceChanges = new Set([
  'SOURCE_WORKSPACE_CHANGED',
  'SOURCE_INPUT_SUPERSEDED',
  'BASELINE_ALREADY_CURRENT',
  'SOURCE_WORKSPACE_EDITING',
  'SOURCE_WORKSPACE_RECOVERY_REQUIRED'
])

type Operation =
  { kind: 'initialize'; revisionId: string } | { kind: 'confirm'; body: SourceBaselineConfirmation }

function CommitLabel({ commit }: { commit: string }) {
  return <code title={commit}>{commit.slice(0, 7)}</code>
}

function AnalysisChain({
  projectId,
  chain,
  visible
}: {
  projectId: string
  chain: NonNullable<SourceWorkspace['analysisChain']>
  visible: boolean
}) {
  const query = useQuery({
    queryKey: sourceWorkspaceQueryKeys.chain(projectId, chain.chainId),
    queryFn: ({ signal }) => getSourceAnalysisChain(projectId, chain.chainId, signal),
    enabled: visible,
    refetchInterval: (query) =>
      chainRunning.has(query.state.data?.status ?? chain.status) ? 4_000 : false
  })
  const status = query.data?.status ?? chain.status
  const client = useQueryClient()
  const attempt = useRef<{ version: number; key: string }>(null)
  const resume = useSessionMutation({
    sessionKey: chain.chainId,
    active: visible,
    mutationFn: (version: number) => {
      if (attempt.current?.version !== version) attempt.current = { version, key: generateUuid() }
      return resumeSourceAnalysis(projectId, chain.chainId, version, attempt.current.key)
    },
    onSuccess: (data) => {
      client.setQueryData(sourceWorkspaceQueryKeys.chain(projectId, chain.chainId), data)
    },
    onSettled: () => {
      void query.refetch()
      void client.invalidateQueries({ queryKey: projectQueryKeys.overview(projectId) })
    }
  })
  const data = query.data
  return (
    <Alert
      showIcon
      type={status === 'FAILED' || status === 'BLOCKED' ? 'warning' : 'info'}
      title={chainLabels[status] ?? status}
      description={
        <>
          {data?.message}
          {data?.steps?.map((step) => (
            <div key={step.step}>
              {step.step === 'KB' ? '知识库扫描' : '评估报告'} · {statusText(step.status)}{' '}
              {step.taskId && <TaskLogLink projectId={projectId} taskId={step.taskId} />}
            </div>
          ))}
        </>
      }
      action={
        query.isError ? (
          <Button size="small" onClick={() => void query.refetch()}>
            重试读取进度
          </Button>
        ) : data?.canResume && data.version && (status === 'FAILED' || status === 'BLOCKED') ? (
          <Button
            size="small"
            loading={resume.isPending}
            disabled={query.isFetching}
            onClick={() => resume.mutate(data.version!)}
          >
            继续分析
          </Button>
        ) : undefined
      }
    />
  )
}

export function SourceWorkspacePanel({
  projectId,
  workspace,
  revisionId,
  visible,
  editingSource = false,
  importAction,
  children
}: {
  projectId: string
  workspace: SourceWorkspace
  revisionId?: string
  visible: boolean
  editingSource?: boolean
  importAction?: ReactNode
  children: ReactNode
}) {
  const queryClient = useQueryClient()
  const [operation, setOperation] = useState<Operation>()
  const [notice, setNotice] = useState<string>()
  const attempt = useRef<{ fingerprint: string; key: string }>(null)
  const refresh = () => {
    void Promise.all([
      queryClient.invalidateQueries({ queryKey: projectQueryKeys.overview(projectId) }),
      queryClient.invalidateQueries({ queryKey: sourceWorkspaceQueryKeys.history(projectId) }),
      queryClient.invalidateQueries({ queryKey: projectQueryKeys.readinessPrefix(projectId) }),
      queryClient.invalidateQueries({ queryKey: assessmentReviewQueryKeys.project(projectId) })
    ])
  }
  const save = useSessionMutation({
    sessionKey: `source-workspace:${projectId}`,
    active: visible,
    mutationFn: async (request: Operation) => {
      const fingerprint = JSON.stringify(request)
      if (attempt.current?.fingerprint !== fingerprint) {
        attempt.current = { fingerprint, key: generateUuid() }
      }
      const key = attempt.current.key
      if (request.kind === 'initialize') {
        await initializeSourceWorkspace(projectId, request.revisionId, key)
      } else {
        await confirmSourceBaseline(projectId, request.body, key)
      }
    },
    onSuccess: (_, request) => {
      attempt.current = null
      setOperation(undefined)
      setNotice(undefined)
      refresh()
      feedback.success(request.kind === 'initialize' ? '源码基线已初始化' : '分析基线已确认')
    },
    onError: (error) => {
      const response = isAxiosError<ApiErrorResponse>(error) ? error.response?.data : undefined
      const code = response?.error?.code ?? response?.code
      if (code && workspaceChanges.has(code)) {
        attempt.current = null
        setOperation(undefined)
        setNotice('源码状态已变化，请核对最新版本后再操作。')
        refresh()
      } else {
        setNotice(response?.error?.message ?? response?.message ?? '操作未完成，请重试。')
      }
    }
  })
  const { baselineCommit, headCommit, workspaceVersion } = workspace
  const canConfirm =
    workspace.canConfirmBaseline && headCommit && baselineCommit && workspaceVersion
  const stale =
    operation?.kind === 'confirm'
      ? !canConfirm ||
        operation.body.expectedHeadCommit !== headCommit ||
        operation.body.expectedBaselineCommit !== baselineCommit ||
        operation.body.expectedWorkspaceVersion !== workspaceVersion
      : operation?.kind === 'initialize' &&
        (workspace.state !== 'UNINITIALIZED' || revisionId !== operation.revisionId)
  const pending = workspace.pendingCommitCount > 0
  const managed = workspace.state !== 'UNINITIALIZED'
  const statusReason =
    workspace.state === 'BASELINE_PENDING'
      ? '确认最新提交为基线后，可发起新的扫描和报告生成。'
      : workspace.reason
  const confirmLabel = operation?.kind === 'initialize' ? '初始化' : '确认基线'
  const startConfirm = () => {
    if (!canConfirm || !headCommit || !baselineCommit || !workspaceVersion) return
    setNotice(undefined)
    setOperation({
      kind: 'confirm',
      body: {
        expectedHeadCommit: headCommit,
        expectedBaselineCommit: baselineCommit,
        expectedWorkspaceVersion: workspaceVersion,
        afterConfirm: 'NONE'
      }
    })
  }

  return (
    <div className={styles.workspace} data-managed={managed || undefined}>
      {managed ? (
        <section aria-label="源码状态" className={styles.status}>
          <div>
            <div className={styles.baselineLine}>
              {baselineCommit ? (
                <span>
                  <strong>当前分析基线</strong>{' '}
                  {baselineCommit === workspace.initialCommit ? 'v1 · ' : null}
                  <CommitLabel commit={baselineCommit} />
                </span>
              ) : null}
              {headCommit && headCommit !== baselineCommit ? (
                <span>
                  最新提交 <CommitLabel commit={headCommit} />
                </span>
              ) : null}
              {pending ? (
                <span className={styles.pendingCount}>
                  {workspace.pendingCommitCount} 个提交待确认
                </span>
              ) : null}
            </div>
            {statusReason ? <p>{statusReason}</p> : null}
          </div>
          <div className={styles.statusActions}>
            {importAction}
            {canConfirm ? (
              <Button type="primary" onClick={startConfirm}>
                确认最新提交为基线
              </Button>
            ) : null}
          </div>
        </section>
      ) : revisionId ? (
        <Alert
          title="现有源码尚未纳入版本管理"
          description="从当前固定源码初始化基线，保留已有分析和报告。"
          type="info"
          action={
            <Button
              onClick={() => {
                setNotice(undefined)
                setOperation({ kind: 'initialize', revisionId })
              }}
            >
              初始化源码基线
            </Button>
          }
        />
      ) : null}
      {notice && !operation ? <Alert showIcon title={notice} type="warning" /> : null}
      {managed && !editingSource && <SourceRecords projectId={projectId} />}
      {!editingSource && workspace.analysisChain ? (
        <AnalysisChain
          key={workspace.analysisChain.chainId}
          projectId={projectId}
          chain={workspace.analysisChain}
          visible={visible}
        />
      ) : null}
      {children}
      {managed ? (
        <SourceCommitHistory
          projectId={projectId}
          workspace={workspace}
          visible={visible && !editingSource}
        />
      ) : null}
      <Modal
        open={visible && Boolean(operation)}
        title={operation?.kind === 'initialize' ? '初始化源码基线' : '确认最新提交为基线'}
        okText={confirmLabel}
        cancelText="取消"
        confirmLoading={save.isPending}
        okButtonProps={{
          'aria-label': confirmLabel,
          'aria-busy': save.isPending,
          disabled: stale || save.isPending
        }}
        cancelButtonProps={{ disabled: save.isPending }}
        onCancel={() => {
          if (!save.isPending) {
            setOperation(undefined)
            setNotice(undefined)
          }
        }}
        onOk={() => {
          if (operation && !stale) save.mutate(operation)
        }}
      >
        {stale ? (
          <Alert showIcon title="源码状态已变化，请关闭并核对最新版本后再操作。" type="warning" />
        ) : null}
        {notice ? <Alert showIcon title={notice} type="error" /> : null}
        {operation?.kind === 'initialize' ? <p>使用当前固定源码创建初始提交及分析基线。</p> : null}
        {operation?.kind === 'confirm' ? (
          <div className={styles.confirmContent}>
            <p>
              将分析基线从 <CommitLabel commit={operation.body.expectedBaselineCommit} /> 更新为{' '}
              <CommitLabel commit={operation.body.expectedHeadCommit} />。
            </p>
            <Radio.Group
              aria-label="确认后"
              disabled={save.isPending}
              orientation="vertical"
              options={afterConfirmOptions}
              value={operation.body.afterConfirm}
              onChange={(event) => {
                setNotice(undefined)
                setOperation({
                  ...operation,
                  body: {
                    ...operation.body,
                    afterConfirm: event.target.value as SourceAfterConfirm
                  }
                })
              }}
            />
          </div>
        ) : null}
      </Modal>
    </div>
  )
}
