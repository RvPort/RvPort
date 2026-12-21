import {
  lazy,
  type ReactNode,
  Suspense,
  useCallback,
  useId,
  useLayoutEffect,
  useMemo,
  useRef,
  useState
} from 'react'
import { useLocation, useNavigate, useSearchParams } from 'react-router'
import { FolderOpenOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Alert, Button } from 'antd'

import { getProjectAiMigrations } from '@/api/project/ai-migration'
import ContentState from '@/components/ContentState'
import type { ProjectWorkflowStageStatus } from '@/types/project'

import { projectMigrationPath } from '../projectView'
import { projectQueryKeys } from '../queryKeys'
import ArtifactStatus from './components/ArtifactStatus'
import ChangeCard from './components/ChangeCard'
import FileReview from './components/FileReview'
import FileTree, { UNLINKED } from './components/FileTree'
import MigrationViewTitle from './components/MigrationViewTitle'
import { RunActivity } from './components/RunActivity'
import RunHistory from './components/RunHistory'
import RunOverview from './components/RunOverview'
import { groupMigrationFiles, parseMigrationPatch, summarizeMigrationPatch } from './patch'
import { parseAiMigrationResult } from './result'
import { findMigrationArtifact, isActiveMigration, useLatestSuccessfulMigration } from './runs'
import { useMigrationVersion } from './useMigrationHistory'
import { accessStatus, useMigrationArtifact, useMigrationRun } from './useMigrationRun'

import styles from './index.module.scss'

const MigrationEditor = lazy(() => import('./components/MigrationEditor'))

// 可编辑 = 当前版本处于"阶段完成态"（方案 B：编辑对象是项目当前源码状态，与走完哪个阶段无关）。
// 排除法：排除中间态/失败态 reason——迁移完成（stage-end-success）、优化落盘（optimize-apply）、
// 人工编辑保存（editor-save）、agent 完成（agent-finish）等完成态均可编辑；
// 验证失败/回滚/中断/基线初始化不可编辑。
const EDITABLE_REASON_EXCLUDED = new Set([
  'first-init',
  'agent-start',
  'stage-end-error',
  'stage-end-cancel',
  'intermediate-user-stop',
  'intermediate-error',
  'migration-rollback'
])

export default function MigrationRun({
  projectId,
  runId,
  activeSourceId,
  readOnly,
  inlineReview = false,
  baselineNotice,
  workflowStages,
  onDirtyChange,
  onViewTitleChange
}: {
  projectId: string
  runId: string
  activeSourceId?: string
  readOnly?: boolean
  inlineReview?: boolean
  baselineNotice?: ReactNode
  workflowStages?: ProjectWorkflowStageStatus[]
  onDirtyChange?: (dirty: boolean) => void
  onViewTitleChange?: (title: ReactNode) => void
}) {
  const { run, task, status, runQuery, connected, refresh, cancel, cancelError, cancelling } =
    useMigrationRun(projectId, runId)
  const diff = useMigrationArtifact(projectId, run, 'diff')
  const result = useMigrationArtifact(projectId, run, 'result')
  const { state: routeState } = useLocation()
  const navigate = useNavigate()
  const fromHistory = routeState?.fromMigrationHistory === true
  const [searchParams, setSearchParams] = useSearchParams()
  const [inlineView, setInlineView] = useState<string | null>(null)
  const view = inlineReview ? inlineView : searchParams.get('view')
  const [selected, setSelected] = useState<string>()
  const [expandReviewFolders, setExpandReviewFolders] = useState(false)
  const [filePickerOpen, setFilePickerOpen] = useState(false)
  const pickerButton = useRef<HTMLButtonElement>(null)
  const activityRef = useRef<HTMLElement>(null)
  const reviewRef = useRef<HTMLElement>(null)
  const activityPosition = useRef(0)
  const reviewOpener = useRef<HTMLElement | null>(null)
  const focusView = useRef<'review' | 'activity' | undefined>(undefined)
  const editorOrigin = useRef<string | null>(null)
  const [layout, setLayout] = useState<'three' | 'two' | 'single'>('three')
  const [flowExpanded, setFlowExpanded] = useState(false)
  const flowId = useId()
  const observeWorkspace = useCallback((element: HTMLDivElement | null) => {
    if (!element) return
    const measure = (width: number) => {
      if (width > 0) setLayout(width >= 1200 ? 'three' : width >= 720 ? 'two' : 'single')
    }
    measure(element.getBoundingClientRect().width)
    const observer = new ResizeObserver(([entry]) => measure(entry.contentRect.width))
    observer.observe(element)
    return () => observer.disconnect()
  }, [])
  const showFileTree = layout !== 'single'
  const diffContent = diff.isError ? undefined : diff.data?.content
  const resultContent = result.isError || result.data?.truncated ? undefined : result.data?.content
  const patch = useMemo(() => parseMigrationPatch(diffContent ?? ''), [diffContent])
  const patchTruncated = Boolean(diff.data?.truncated)
  const patchSummary = useMemo(
    () => (diffContent === undefined ? undefined : summarizeMigrationPatch(patch, patchTruncated)),
    [diffContent, patch, patchTruncated]
  )
  const parsedResult = useMemo(
    () => (resultContent === undefined ? undefined : parseAiMigrationResult(resultContent)),
    [resultContent]
  )
  const review = useMemo(
    () => groupMigrationFiles(patch.files, parsedResult?.entries ?? []),
    [patch, parsedResult]
  )
  const file =
    selected === UNLINKED && review.unlinked.length
      ? undefined
      : (review.files.find(({ path }) => path === selected) ?? review.files[0])
  const selectedPath = file?.path ?? (review.unlinked.length ? UNLINKED : undefined)
  const ready = status === 'SUCCEEDED' && run?.status === 'SUCCEEDED'
  const diffAvailable = Boolean(diff.isSuccess && !diff.isRefetchError && diff.data)
  const resultAvailable = Boolean(result.isSuccess && !result.isRefetchError && result.data)
  const canReview = ready && Boolean(selectedPath)
  const showChangeCard = ready && Boolean(patchSummary?.totals || parsedResult || canReview)
  const reviewing = canReview && view === 'review'
  const hasReviewFiles = review.files.length > 0
  const historicalSource = Boolean(
    activeSourceId && run?.sourceRevisionId && activeSourceId !== run.sourceRevisionId
  )
  const historical = Boolean(readOnly || historicalSource)
  const version = useMigrationVersion(projectId, run)
  const editableVersion =
    ready &&
    !historical &&
    !fromHistory &&
    version.history.isSuccess &&
    version.entry?.current &&
    (version.entry.reason === null || !EDITABLE_REASON_EXCLUDED.has(version.entry.reason)) &&
    Boolean(findMigrationArtifact(run, 'source'))
  const checkLatest = Boolean(editableVersion && !inlineReview)
  const firstPage = useQuery({
    queryKey: projectQueryKeys.aiMigrationPage(projectId, 0),
    queryFn: ({ signal }) => getProjectAiMigrations(projectId, 0, signal),
    enabled: checkLatest
  })
  const latestSuccess = useLatestSuccessfulMigration(projectId, firstPage.data, checkLatest)
  const canEdit = editableVersion && (inlineReview || (firstPage.isSuccess && latestSuccess?.id === runId))
  const editing = canEdit && view === 'editor'
  const ended = status === 'FAILED' || status === 'TIMEOUT' || status === 'CANCELLED'
  useLayoutEffect(() => {
    if (reviewing) {
      if (focusView.current === 'review') reviewRef.current?.focus({ preventScroll: true })
    } else if (activityRef.current) {
      activityRef.current.scrollTop = activityPosition.current
      if (focusView.current === 'activity') {
        const opener = reviewOpener.current?.isConnected
          ? reviewOpener.current
          : activityRef.current
        opener.focus({ preventScroll: true })
      }
    }
    focusView.current = undefined
  }, [reviewing])

  const openReview = (path?: string) => {
    setExpandReviewFolders(path === undefined)
    if (path) setSelected(path)
    activityPosition.current = activityRef.current?.scrollTop ?? 0
    reviewOpener.current =
      document.activeElement instanceof HTMLElement ? document.activeElement : null
    focusView.current = 'review'
    if (inlineReview) {
      setInlineView('review')
      return
    }
    const params = new URLSearchParams(searchParams)
    params.set('view', 'review')
    setSearchParams(params, { replace: true, preventScrollReset: true, state: routeState })
  }

  const returnToActivity = useCallback(() => {
    setFilePickerOpen(false)
    focusView.current = 'activity'
    if (inlineReview) {
      setInlineView(null)
      return
    }
    const params = new URLSearchParams(searchParams)
    params.delete('view')
    setSearchParams(params, { replace: true, preventScrollReset: true, state: routeState })
  }, [inlineReview, routeState, searchParams, setSearchParams])

  const setRunView = useCallback(
    (nextView: string | null) => {
      const params = new URLSearchParams(searchParams)
      if (nextView) params.set('view', nextView)
      else params.delete('view')
      setSearchParams(params, { preventScrollReset: true, state: routeState })
    },
    [routeState, searchParams, setSearchParams]
  )
  const returnFromEditor = useCallback(() => setRunView(editorOrigin.current), [setRunView])

  const openEditor = () => {
    if (inlineReview) {
      void navigate(`${projectMigrationPath(projectId, runId)}?view=editor`)
      return
    }
    editorOrigin.current = view
    setRunView('editor')
  }

  const notice = ready ? (
    <div className={styles.artifactStatus}>
      <ArtifactStatus label="补丁" artifact={diff} refreshRun={refresh} />
      <ArtifactStatus label="逐条结论" artifact={result} refreshRun={refresh} />
      {diffAvailable && !patchTruncated && !diffContent?.trim() ? (
        <p>本次补丁没有代码改动。</p>
      ) : view === 'review' && !diff.available ? (
        <p>本次运行未生成补丁。</p>
      ) : null}
      {!patch.complete && !patchTruncated ? (
        <Alert title="补丁格式不完整，变更统计暂不可用。" type="warning" />
      ) : null}
      {resultContent !== undefined && !parsedResult ? (
        <Alert title="逐条结论格式无法识别，可下载原文件查看。" type="warning" />
      ) : null}
    </div>
  ) : null
  const runAccess = accessStatus(runQuery.error)

  if (runQuery.isPending) return <ContentState kind="loading" description="正在读取迁移运行" />
  if (!run || !status || runAccess === 403 || runAccess === 404) {
    const description =
      runAccess === 403
        ? '没有权限查看此迁移运行'
        : runQuery.data === null
          ? '此运行不属于当前项目'
          : runAccess === 404
            ? '未找到此迁移运行'
            : '迁移运行读取失败'
    return (
      <ContentState kind="error" description={description}>
        <Button onClick={refresh}>重新读取</Button>
      </ContentState>
    )
  }

  if (editing) {
    return (
      <section className={styles.root} aria-label="人工修复源码">
        <Suspense fallback={<ContentState kind="loading" description="正在打开 Web IDE" />}>
          <MigrationEditor
            key={runId}
            projectId={projectId}
            runId={runId}
            initialPath={file?.path}
            onReturn={returnFromEditor}
            onTitleChange={onViewTitleChange}
            onDirtyChange={onDirtyChange}
          />
        </Suspense>
      </section>
    )
  }

  return (
    <section
      className={styles.root}
      data-inline-review={inlineReview || undefined}
      aria-label="迁移修复运行"
    >
      {reviewing && !fromHistory ? (
        <MigrationViewTitle
          title="迁移修复 · 文件审阅"
          backLabel="返回运行概览"
          onBack={returnToActivity}
          onTitleChange={onViewTitleChange}
        />
      ) : null}
      <RunOverview
        baselineNotice={baselineNotice}
        run={run}
        task={task.data}
        status={status}
        activeSourceId={activeSourceId}
        onRefresh={refresh}
        diffAvailable={diffAvailable}
        readOnly={historical}
        resultAvailable={resultAvailable}
        onEdit={canEdit ? openEditor : undefined}
        onCancel={historicalSource ? undefined : cancel}
        cancelling={cancelling}
      />
      <RunHistory
        key={run.id}
        version={version}
        projectId={projectId}
        run={run}
        initialPath={file?.path}
        readOnly={historical}
      />
      {cancelError ? <Alert type="error" title={cancelError} showIcon /> : null}
      {runQuery.isRefetchError ? (
        <Alert
          type="warning"
          title="运行刷新失败，已保留上次读取的数据。"
          action={
            <Button size="small" onClick={refresh}>
              重试
            </Button>
          }
        />
      ) : null}
      <div
        className={styles.workspace}
        ref={observeWorkspace}
        data-layout={layout}
        data-review={reviewing || undefined}
        data-ended={ended || undefined}
        data-running={isActiveMigration(status) || undefined}
      >
        {reviewing && layout !== 'three' ? (
          <button
            type="button"
            className={styles.flowSummary}
            aria-expanded={flowExpanded}
            aria-controls={flowId}
            onClick={() => setFlowExpanded(!flowExpanded)}
          >
            运行流程 · AI 迁移已完成 {flowExpanded ? '收起' : '展开'}
          </button>
        ) : null}
        <RunActivity
          id={flowId}
          hidden={reviewing && layout !== 'three' && !flowExpanded}
          activityRef={activityRef}
          run={run}
          task={task.data}
          status={status}
          connected={connected}
          taskUnavailable={task.isError || task.data === null}
          onRefresh={refresh}
          artifactRevision={JSON.stringify([ready, diff.status, result.status, showChangeCard])}
          reviewing={reviewing}
          scrollWithDrawer={inlineReview && !reviewing}
          showValidationStatus={ready && !historical && run.sourceRevisionId === activeSourceId}
          workflowStages={workflowStages}
        >
          <div className={styles.activityResult} hidden={reviewing}>
            {status === 'SUCCEEDED' && !ready ? <p role="status">正在同步本次迁移的产物…</p> : null}
            {showChangeCard ? (
              <ChangeCard
                patch={patchSummary}
                conclusionCount={run.doneCount + run.falsePositiveCount + run.pendingCount}
                canReview={canReview}
                onReview={openReview}
              />
            ) : null}
            {reviewing ? null : notice}
          </div>
        </RunActivity>
        {reviewing ? (
          <>
            <section
              className={styles.review}
              aria-label="文件审阅"
              ref={reviewRef}
              tabIndex={-1}
            >
              <FileReview
                file={file}
                unlinked={review.unlinked}
                showUnlinked={selectedPath === UNLINKED}
                onlyConclusions={!hasReviewFiles}
                wide={layout === 'three'}
                resultAvailable={Boolean(parsedResult)}
                diffAvailable={Boolean(patch.files.size)}
                notice={notice}
                filePicker={
                  !showFileTree ? (
                    <Button
                      ref={pickerButton}
                      aria-controls="migration-file-picker"
                      aria-expanded={filePickerOpen}
                      icon={<FolderOpenOutlined aria-hidden />}
                      size="small"
                      type="text"
                      onClick={() => setFilePickerOpen(!filePickerOpen)}
                    >
                      {filePickerOpen ? '收起文件' : '选择文件'}
                    </Button>
                  ) : undefined
                }
              />
            </section>
            <aside
              className={styles.files}
              id="migration-file-picker"
              hidden={!showFileTree && !filePickerOpen}
              aria-label="文件列表"
            >
              <FileTree
                files={review.files}
                expandFolders={expandReviewFolders}
                unlinked={review.unlinked.length}
                selectedPath={selectedPath}
                onSelect={(path) => {
                  setSelected(path)
                  if (!showFileTree) {
                    setFilePickerOpen(false)
                    pickerButton.current?.focus()
                  }
                }}
              />
            </aside>
          </>
        ) : null}
      </div>
    </section>
  )
}
