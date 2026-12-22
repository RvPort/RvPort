import {
  lazy,
  type ReactNode,
  Suspense,
  useCallback,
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
import { rememberReadingPosition } from '../utils/readingPosition'
import ArtifactStatus from './components/ArtifactStatus'
import FileReview from './components/FileReview'
import FileTree, { UNLINKED } from './components/FileTree'
import MigrationResults from './components/MigrationResults'
import MigrationViewTitle from './components/MigrationViewTitle'
import MigrationWorkflow from './components/MigrationWorkflow'
import { RunActivity } from './components/RunActivity'
import RunOverview from './components/RunOverview'
import { reportVerification } from './components/workflowPresentation'
import { groupMigrationFiles, parseMigrationPatch, summarizeMigrationPatch } from './patch'
import { parseAiMigrationResult } from './result'
import { findMigrationArtifact, useLatestSuccessfulMigration } from './runs'
import { runPublication } from './runSummary'
import { useMigrationVersion } from './useMigrationHistory'
import { accessStatus, useMigrationArtifact, useMigrationRun } from './useMigrationRun'
import { useMigrationStages } from './useMigrationStages'
import { useReviewLayout } from './useReviewLayout'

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
  preparation,
  onDirtyChange,
  onViewTitleChange
}: {
  projectId: string
  runId: string
  activeSourceId?: string
  readOnly?: boolean
  inlineReview?: boolean
  preparation?: ReactNode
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
  const restore = useRef<() => void>(undefined)
  const [editorStage, setEditorStage] = useState<number>()
  const [targetId, setTargetId] = useState<string>()
  const focusView = useRef<'review' | 'activity' | undefined>(undefined)
  const editorOrigin = useRef<string | null>(null)
  const { layout, observeWorkspace, showFileTree } = useReviewLayout()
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
  const reviewing = canReview && view === 'review'
  const hasReviewFiles = review.files.length > 0
  const historicalSource = Boolean(
    activeSourceId && run?.sourceRevisionId && activeSourceId !== run.sourceRevisionId
  )
  const historical = Boolean(readOnly || historicalSource || fromHistory)
  const version = useMigrationVersion(projectId, run)
  const editableVersion =
    ready &&
    !historical &&
    !fromHistory &&
    version.history.isSuccess &&
    version.entry?.current &&
    (version.entry.reason === null || !EDITABLE_REASON_EXCLUDED.has(version.entry.reason)) &&
    Boolean(findMigrationArtifact(run, 'source'))
  const checkLatest = Boolean(ready && !historical && !inlineReview)
  const firstPage = useQuery({
    queryKey: projectQueryKeys.aiMigrationPage(projectId, 0),
    queryFn: ({ signal }) => getProjectAiMigrations(projectId, 0, signal),
    enabled: checkLatest
  })
  const latestSuccess = useLatestSuccessfulMigration(projectId, firstPage.data, checkLatest)
  const locked =
    historical || (checkLatest && (!firstPage.isSuccess || latestSuccess?.id !== runId))
  const stages = useMigrationStages(projectId, runId, ready, locked)
  const canEdit = editableVersion && !locked && stages.known && !stages.busy
  // 刷新阶段状态时保留未保存的文本，直到用户离开编辑器。
  const [dirty, setDirty] = useState(false)
  const reportDirty = useCallback(
    (changed: boolean) => {
      setDirty(changed)
      onDirtyChange?.(changed)
    },
    [onDirtyChange]
  )
  const editing = (canEdit || dirty) && view === 'editor'
  useLayoutEffect(() => {
    if (reviewing && focusView.current === 'review') reviewRef.current?.focus()
    if (!reviewing && focusView.current === 'activity') restore.current?.()
    focusView.current = undefined
  }, [reviewing])

  const openReview = (trigger: HTMLButtonElement, path?: string, id?: string) => {
    setExpandReviewFolders(true)
    setTargetId(id)
    if (path) setSelected(path)
    restore.current = rememberReadingPosition(trigger)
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

  const openEditor = (stage = 0) => {
    setEditorStage(stage)
    if (inlineReview) {
      void navigate(
        `${projectMigrationPath(projectId, runId)}?view=editor${stage ? '&stage=' + stage : ''}`
      )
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
    const head = version.current
    const publication =
      head && stages.known
        ? (stages.optimization.data?.find((row) => row.summary?.appliedCommit === head.hash)
            ?.summary?.sourcePublication ??
          stages.verification.data?.find((row) => row.summary?.verifyEndHead === head.hash)?.summary
            ?.sourcePublication)
        : undefined
    const report =
      head && stages.verification.isSuccess
        ? reportVerification(head, version.history.data, stages.verification.data)?.summary
            ?.reportPublication
        : undefined
    const linked =
      report?.status === 'PUBLISHED'
        ? report.projectCommit
        : publication?.status === 'PUBLISHED'
          ? publication.projectCommit
          : head?.reason === 'stage-end-success'
            ? runPublication(run).commit
            : undefined
    return (
      <section className={styles.root} aria-label="人工修复源码">
        <Suspense fallback={<ContentState kind="loading" description="正在打开 Web IDE" />}>
          <MigrationEditor
            key={runId}
            projectId={projectId}
            runId={runId}
            initialPath={file?.path}
            initialPublication={head && linked ? { base: head.hash, commit: linked } : undefined}
            onReturn={returnFromEditor}
            onTitleChange={onViewTitleChange}
            onDirtyChange={reportDirty}
            blocked={!canEdit}
          />
        </Suspense>
      </section>
    )
  }

  return (
    <section className={styles.root} aria-label="迁移修复运行">
      {reviewing && !fromHistory ? (
        <MigrationViewTitle
          title="迁移修复 · 文件审阅"
          backLabel="返回运行概览"
          onBack={returnToActivity}
          onTitleChange={onViewTitleChange}
        />
      ) : null}
      <MigrationWorkflow
        key={run.id}
        run={run}
        status={status}
        stages={stages}
        version={version}
        inline={inlineReview}
        historical={historical}
        readOnly={locked}
        reviewing={reviewing}
        initialPath={file?.path}
        onEdit={canEdit ? openEditor : undefined}
        initialStep={
          editorStage ??
          (searchParams.get('stage') === '2'
            ? 2
            : searchParams.get('stage') === '1'
              ? 1
              : undefined)
        }
      >
        {(next) => (
          <>
            {!reviewing && preparation}
            <RunOverview
              next={next}
              baselineNotice={baselineNotice}
              run={run}
              task={task.data}
              status={status}
              activeSourceId={activeSourceId}
              onRefresh={refresh}
              diffAvailable={diffAvailable}
              readOnly={locked}
              resultAvailable={resultAvailable}
              onEdit={canEdit ? () => openEditor() : undefined}
              onCancel={historical ? undefined : cancel}
              cancelling={cancelling}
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
            >
              <MigrationResults
                artifactVersion={run.summary?.artifactVersion}
                ready={ready}
                reviewing={reviewing}
                patch={patchSummary}
                lines={patch.files}
                result={parsedResult}
                onReview={openReview}
                notice={
                  status === 'SUCCEEDED' && !ready ? (
                    <p role="status">正在同步本次迁移的产物…</p>
                  ) : reviewing ? null : (
                    notice
                  )
                }
              >
                {(hidden) => (
                  <RunActivity
                    hidden={hidden}
                    activityRef={activityRef}
                    run={run}
                    task={task.data}
                    status={status}
                    connected={connected}
                    taskUnavailable={task.isError || task.data === null}
                    onRefresh={refresh}
                    artifactRevision={JSON.stringify([ready, diff.status, result.status])}
                  />
                )}
              </MigrationResults>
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
                      targetId={targetId}
                      counts={patchSummary?.files.find((item) => item.path === file?.path)?.counts}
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
          </>
        )}
      </MigrationWorkflow>
    </section>
  )
}
