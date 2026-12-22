import { useEffect, useRef, useState } from 'react'
import { ArrowDownOutlined, ArrowUpOutlined } from '@ant-design/icons'
import { Button } from 'antd'

import ContentState from '@/components/ContentState'
import type { ManualReviewItemRequest } from '@/types/project/assessment-review'

import { reviewItemTitle } from '../../utils/findingTitle'
import { type ManualSelectionSnapshot, manualSourceSelection } from '../manualSourceSelection'
import { reviewLocations, sourceReason, validSourceContext } from '../reviewPresentation'
import type { AssessmentReviewBrowser } from '../useAssessmentReviewBrowser'
import { useContinuousSource } from '../useContinuousSource'
import AssessmentSourceEditor, { type SourceSelection } from './AssessmentSourceEditor'
import FileIssueNavigation from './FileIssueNavigation'
import ManualReviewItemForm from './ManualReviewItemForm'
import SourceNavigation from './SourceNavigation'

import browserStyles from './AssessmentReviewBrowser.module.scss'
import styles from './AssessmentWorkspace.module.scss'

export default function ReviewSourcePane({
  browser,
  reportId,
  sourceRevisionId,
  disabled = true,
  pending = false,
  submitManual,
  savedManualVersion,
  sourceSelectionVersion = 0
}: {
  browser: AssessmentReviewBrowser
  reportId: string
  sourceRevisionId: string
  disabled?: boolean
  pending?: boolean
  submitManual?: (body: ManualReviewItemRequest) => Promise<boolean>
  sourceSelectionVersion?: number
  savedManualVersion?: string
}) {
  const { context, file, detail, startLine } = browser
  const paneRef = useRef<HTMLElement>(null)
  useEffect(() => {
    if (browser.navigationVersion > 0 && file?.fileKey && !context.isPending) {
      paneRef.current?.scrollIntoView?.({
        block: 'start',
        inline: 'nearest',
        behavior: window.matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth'
      })
    }
  }, [browser.navigationVersion, context.isPending, file?.fileKey])
  const anchor = context.data
  const validAnchor =
    anchor?.contextAvailable &&
    anchor.startLine === startLine &&
    validSourceContext(anchor, sourceRevisionId, file?.fileKey)
  const continuous = useContinuousSource(reportId, validAnchor ? anchor : undefined)
  const data = continuous.data ?? anchor
  const visibleLine = useRef(browser.sourceLine)
  const [navigationData, setNavigationData] = useState<NonNullable<typeof data>>()
  if (
    data?.contextAvailable &&
    validAnchor &&
    data.lines.length &&
    navigationData?.fileKey !== data.fileKey
  )
    setNavigationData(data)
  const navigation =
    data?.contextAvailable && validAnchor
      ? data
      : navigationData?.fileKey === file?.fileKey
        ? navigationData
        : undefined
  const scope = `${file?.fileKey}:${startLine}:${data?.contentHash}:${browser.navigationVersion}:${sourceSelectionVersion}`
  const [selected, setSelected] = useState<{ scope: string; value: SourceSelection }>()
  const [opened, setOpened] = useState<ManualSelectionSnapshot>()
  const [drafts, setDrafts] = useState<
    Record<string, { description: string; repairReason: string; savedVersion?: string }>
  >({})
  const selection =
    selected?.scope === scope && data?.startLine !== undefined
      ? {
          ...selected.value,
          line: selected.value.line - data.startLine + 1,
          endLine: (selected.value.endLine ?? selected.value.line) - data.startLine + 1
        }
      : undefined
  const snapshot = opened?.scope === scope ? opened : undefined
  const canAdd = Boolean(
    !disabled &&
    !context.isFetching &&
    submitManual &&
    data?.contentHash &&
    validSourceContext(data, sourceRevisionId, file?.fileKey)
  )
  const closeForm = (discard = true) => {
    if (discard && file)
      setDrafts((old) => ({ ...old, [file.fileKey]: { description: '', repairReason: '' } }))
    setOpened(undefined)
    setSelected(undefined)
  }

  const fileIssues = (browser.fileItems.data?.items ?? []).flatMap((item) =>
    reviewLocations(item)
      .filter((entry) => entry.fileKey === file?.fileKey)
      .map((entry) => ({ item, entry }))
  )
  const location = detail.data
  const selectedLocation =
    reviewLocations(location).find(
      (entry) => entry.fileKey === file?.fileKey && entry.line === file?.line
    ) ?? reviewLocations(location).find((entry) => entry.fileKey === file?.fileKey)
  const openForm = () => {
    if (!canAdd || !data || browser.items.data?.draftVersion === undefined) return
    setOpened(manualSourceSelection(data, selection, browser.items.data.draftVersion, scope))
  }
  return (
    <section
      ref={paneRef}
      className={`${styles.sourcePane} ${browserStyles.sourceViewport}`}
      aria-label="源码代码"
    >
      <header
        className={`${styles.paneHeading} ${browserStyles.sourceHeading}`}
        aria-label="源码文件信息"
      >
        <div>
          <strong title={data?.path ?? file?.path}>
            {data?.path ?? file?.path ?? '报告固定源码'}
          </strong>
          <small>
            报告生成时的源码（只读）
            {data?.contextAvailable && validAnchor ? ` · 共 ${data.totalLines ?? 0} 行` : ''}
          </small>
        </div>
        {canAdd ? (
          <Button size="small" disabled={!selection || Boolean(snapshot)} onClick={openForm}>
            新增修复项
          </Button>
        ) : null}
      </header>
      {file ? <FileIssueNavigation browser={browser} fileIssues={fileIssues} /> : null}
      {navigation?.lines.length ? (
        <SourceNavigation
          key={`${reportId}:${navigation.fileKey}:${navigation.contentHash}`}
          data={navigation}
          disabled={!validAnchor}
          reportId={reportId}
          getPosition={() => visibleLine.current}
          jump={browser.jumpToLine}
          rangeControls={
            validAnchor && (continuous.before || continuous.after) ? (
              <div className={browserStyles.sourceRange} aria-label="源码加载范围">
                <span role="status">
                  {continuous.loading
                    ? '正在加载相邻源码…'
                    : continuous.failure
                      ? '加载失败，可重试'
                      : `已加载第 ${data?.startLine}–${data?.endLine} 行`}
                </span>
                <div className={browserStyles.sourceRangeActions}>
                  {continuous.before ? (
                    <Button
                      size="small"
                      aria-label="加载上方"
                      title="加载上方源码"
                      icon={<ArrowUpOutlined />}
                      disabled={continuous.loading}
                      onClick={() => void continuous.load('before', true)}
                    />
                  ) : null}
                  {continuous.after ? (
                    <Button
                      size="small"
                      aria-label="加载下方"
                      title="加载下方源码"
                      icon={<ArrowDownOutlined />}
                      disabled={continuous.loading}
                      onClick={() => void continuous.load('after', true)}
                    />
                  ) : null}
                </div>
              </div>
            ) : undefined
          }
        />
      ) : null}
      <div className={`${styles.codeArea} ${browserStyles.codeViewport}`}>
        {!file ? (
          <ContentState
            compact
            kind="empty"
            description="从目录选择文件，或选择带源码定位的问题。"
          />
        ) : context.isPending ? (
          <ContentState compact kind="loading" description="正在读取固定源码" />
        ) : context.isError ? (
          <ContentState compact kind="error" description="源码加载失败">
            <Button onClick={() => void context.refetch()}>重试源码</Button>
          </ContentState>
        ) : !data?.contextAvailable ? (
          <ContentState compact kind="empty" description={sourceReason(data?.reasonCode)} />
        ) : !validAnchor ? (
          <ContentState compact kind="error" description="源码响应与固定版本不一致，请重新读取。">
            <Button onClick={() => void context.refetch()}>重试源码</Button>
          </ContentState>
        ) : !data.lines.length ? (
          <ContentState compact kind="empty" description="该源码文件为空。" />
        ) : (
          <AssessmentSourceEditor
            defaultAppearance
            showIssueGlyphs
            showIssueBackgrounds
            theme="github-light"
            key={`${reportId}:${file.fileKey}:${startLine}`}
            file={`${reportId}/${file.fileKey}/${startLine}`}
            sourcePath={data.path}
            firstLine={data.startLine}
            value={data.lines.map((line) => line.text).join('\n')}
            formOpen={Boolean(snapshot)}
            showSelectionAction={canAdd}
            selection={selection}
            highlightedLine={selectedLocation?.line}
            highlightedStatus={
              location
                ? location.reviewState === 'TO_FIX'
                  ? 'included'
                  : location.reviewState === 'EXCLUDED'
                    ? 'excluded'
                    : 'review'
                : undefined
            }
            revealRequest={browser.navigationVersion}
            revealLine={browser.sourceLine}
            onViewportChange={(first, last, direction) => {
              visibleLine.current = first
              if (snapshot || !data.startLine || !data.endLine) return
              if (direction === 'before' && first - data.startLine < 40)
                void continuous.load('before')
              if (direction === 'after' && data.endLine - last < 40) void continuous.load('after')
            }}
            issues={fileIssues.map(({ item, entry }) => ({
              id: item.id,
              line: entry.line,
              titleZh: reviewItemTitle(item),
              sourceZh: '报告问题定位',
              status:
                item.reviewState === 'EXCLUDED'
                  ? 'excluded'
                  : item.reviewState === 'TO_FIX'
                    ? 'included'
                    : 'review'
            }))}
            selectedIssueId={location?.id}
            onOpenForm={openForm}
            onIssueSelect={(id, line) => {
              const target = fileIssues.find(
                ({ item, entry }) => item.id === id && (line === undefined || entry.line === line)
              )
              if (target) browser.selectLocatedItem(id, target.entry)
            }}
            onSelectionChange={(value) => {
              if (snapshot) return
              if (
                value &&
                browser.items.data?.draftVersion !== undefined &&
                manualSourceSelection(data, value, browser.items.data.draftVersion, scope)
              )
                setSelected({
                  scope,
                  value: {
                    ...value,
                    line: value.line + (data.startLine ?? 1) - 1,
                    endLine: (value.endLine ?? value.line) + (data.startLine ?? 1) - 1
                  }
                })
              else setSelected(undefined)
            }}
          />
        )}
      </div>
      {snapshot && submitManual ? (
        <ManualReviewItemForm
          selection={snapshot}
          disabled={!canAdd}
          pending={pending}
          submit={submitManual}
          draft={
            drafts[file.fileKey]?.savedVersion === savedManualVersion
              ? (drafts[file.fileKey] ?? { description: '', repairReason: '' })
              : { description: '', repairReason: '' }
          }
          onDraftChange={(value) =>
            setDrafts((old) => ({
              ...old,
              [file.fileKey]: { ...value, savedVersion: savedManualVersion }
            }))
          }
          complete={(saved) => closeForm(saved)}
          cancel={() => closeForm()}
        />
      ) : undefined}
    </section>
  )
}
