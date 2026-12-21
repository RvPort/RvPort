import { type ReactNode, useRef, useState } from 'react'
import { Link } from 'react-router'
import { CloseOutlined, DownOutlined, UpOutlined } from '@ant-design/icons'
import { Alert, Button, Checkbox, Pagination, Segmented, Select, Tag } from 'antd'

import ContentState from '@/components/ContentState'
import type {
  CurrentFixList,
  ReviewItem,
  ReviewListParams
} from '@/types/project/assessment-review'

import { projectMigrationPath } from '../../../projectView'
import { reviewItemTitle } from '../../utils/findingTitle'
import {
  itemMigrationRunId,
  itemSource,
  migrationPresentation,
  reviewStateColors,
  reviewStateLabels,
  suggestionLabels,
  suggestionStates
} from '../reviewPresentation'
import { ReviewSubmissionContext } from '../reviewSubmissionContext'
import { useAssessmentPaneHeight } from '../useAssessmentPaneHeight'
import { useAssessmentReviewActions } from '../useAssessmentReviewActions'
import { useAssessmentReviewBrowser } from '../useAssessmentReviewBrowser'
import ReviewConfirmationFooter from './ReviewConfirmationFooter'
import ReviewDecisionControls from './ReviewDecisionControls'
import ReviewItemEvidence from './ReviewItemEvidence'
import ReviewListFilters from './ReviewListFilters'
import ReviewSourcePane from './ReviewSourcePane'
import ReviewSourceTree from './ReviewSourceTree'

import browserStyles from './AssessmentReviewBrowser.module.scss'
import styles from './AssessmentWorkspace.module.scss'

type WorkspacePane = 'source' | 'files' | 'evidence'

export default function AssessmentReviewBrowser({
  reportId,
  projectId,
  sourceRevisionId,
  active = true,
  onFooterChange,
  onConfirmedChange,
  onManualRepair,
  currentFixList,
  qualificationFresh = false,
  onDraftChange,
  showSuggestions = true,
  readOnly = false
}: {
  reportId: string
  projectId?: string
  sourceRevisionId: string
  active?: boolean
  onFooterChange?: (footer: ReactNode) => void
  onConfirmedChange?: (confirmed: boolean) => void
  onManualRepair?: () => void
  currentFixList?: CurrentFixList
  qualificationFresh?: boolean
  onDraftChange?: () => Promise<unknown>
  showSuggestions?: boolean
  readOnly?: boolean
}) {
  const browser = useAssessmentReviewBrowser(reportId, active)
  const [expanded, setExpanded] = useState(true)
  const [workspacePane, setWorkspacePane] = useState<WorkspacePane>('source')
  const paneRef = useRef<HTMLDivElement>(null)
  const paneSwitcherRef = useRef<HTMLDivElement>(null)
  const paneStyle = useAssessmentPaneHeight(paneRef, expanded, active)
  const writable = Boolean(
    active &&
    !readOnly &&
    browser.items.isSuccess &&
    !browser.items.isFetching &&
    browser.items.data?.writable &&
    browser.items.data.contextValid
  )
  const actions = useAssessmentReviewActions({
    reportId,
    version: browser.items.data?.draftVersion,
    writable,
    canConfirm: browser.items.data?.draftSummary.pendingReviewCount === 0,
    synchronize: async (result) => {
      await browser.synchronize(result)
      await onDraftChange?.()
    }
  })
  const locked = !writable || actions.pending || actions.retryable
  const detail = browser.detail.data
  const detailWritable = Boolean(
    !readOnly &&
    browser.items.data?.writable &&
    browser.items.data.contextValid &&
    detail?.writable &&
    detail.contextValid
  )
  const detailLocked =
    locked ||
    !detailWritable ||
    browser.detail.isFetching ||
    detail?.reportId !== reportId ||
    detail?.id !== browser.itemId ||
    detail?.draftVersion !== browser.items.data?.draftVersion
  const pageIds = browser.items.data?.items.map((item) => item.id) ?? []
  const onPage = pageIds.filter((id) => browser.checkedIds.includes(id)).length
  const allChecked = Boolean(
    pageIds.length && pageIds.every((id) => browser.checkedIds.includes(id))
  )
  const updateChecked = (ids: string[], checked: boolean) =>
    browser.setCheckedIds((old) =>
      checked ? [...new Set([...old, ...ids])].slice(0, 500) : old.filter((id) => !ids.includes(id))
    )
  const counts = browser.items.data?.draftSummary
  const filtered = browser.items.data?.filteredSummary
  const filter = (key: keyof ReviewListParams, value: string | undefined) =>
    browser.filter({ [key]: value || undefined })
  const showSourcePane = () => {
    if (workspacePane === 'source') return
    setWorkspacePane('source')
    paneSwitcherRef.current?.querySelector<HTMLInputElement>('input[type="radio"]')?.focus()
  }
  return (
    <ReviewSubmissionContext.Provider value={actions}>
      <div className={browserStyles.browser}>
        <div className={styles.summary} aria-label="全局问题统计">
          <div className={styles.summaryStats}>
            {counts ? (
              <>
                <span>
                  问题总数 <strong>{counts.total}</strong>
                </span>
                <span className={`${styles.summaryStatus} ${styles.summaryReview}`}>
                  待复核 <strong>{counts.pendingReviewCount}</strong>
                </span>
                <span className={`${styles.summaryStatus} ${styles.summaryIncluded}`}>
                  待修复 <strong>{counts.toFixCount}</strong>
                </span>
                <span className={`${styles.summaryStatus} ${styles.summaryExcluded}`}>
                  已排除 <strong>{counts.excludedCount}</strong>
                </span>
              </>
            ) : (
              <span>正在读取全局统计</span>
            )}
          </div>
          <Button
            type="text"
            aria-expanded={expanded}
            icon={expanded ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
            onClick={() => setExpanded(!expanded)}
          >
            {expanded ? '收起问题列表' : '展开问题列表'}
          </Button>
        </div>
        {!readOnly && actions.notice ? (
          <Alert
            type={actions.notice.type}
            title={actions.notice.text}
            showIcon
            action={
              actions.retryable ? (
                <Button size="small" loading={actions.pending} onClick={() => void actions.retry()}>
                  重试原操作
                </Button>
              ) : undefined
            }
          />
        ) : null}
        {!readOnly &&
        browser.items.data &&
        (!browser.items.data.writable || !browser.items.data.contextValid) ? (
          <Alert
            type="info"
            title={
              browser.items.data.readOnlyReason === 'REPORT_CONTEXT_CHANGED'
                ? '迁移上下文已变化，本报告只读。'
                : '本报告已失效或被新报告替代，仅可浏览。'
            }
          />
        ) : null}
        {expanded ? (
          <section className={styles.batchPanel} aria-label="报告全部问题">
            <ReviewListFilters
              showSuggestions={showSuggestions}
              params={browser.params}
              filter={filter}
              migrationState={browser.migrationState}
              onMigrationStateChange={browser.filterMigrationState}
            />
            <header className={browserStyles.listHeading} aria-label="问题列表表头">
              {!readOnly ? (
                <div className={browserStyles.selectionControls}>
                  <Checkbox
                    checked={allChecked}
                    indeterminate={
                      !allChecked && pageIds.some((id) => browser.checkedIds.includes(id))
                    }
                    disabled={
                      locked ||
                      !pageIds.length ||
                      (!allChecked && new Set([...browser.checkedIds, ...pageIds]).size > 500)
                    }
                    onChange={(event) => updateChecked(pageIds, event.target.checked)}
                  >
                    选择本页
                  </Checkbox>
                  <span
                    className={browserStyles.selectionCount}
                    title="跨页保留，最多 500 项"
                    role="status"
                  >
                    已选 <strong>{browser.checkedIds.length}</strong> 项
                    {browser.checkedIds.length > 0 && (
                      <>
                        {' '}
                        · 本页 {onPage} · 其他页 {browser.checkedIds.length - onPage}
                      </>
                    )}
                  </span>
                  <ReviewDecisionControls
                    ids={browser.checkedIds}
                    disabled={locked}
                    pending={actions.pending}
                    submit={actions.submit}
                    batch
                  />
                  {browser.checkedIds.length ? (
                    <Button
                      size="small"
                      autoInsertSpace={false}
                      icon={<CloseOutlined aria-hidden />}
                      aria-label="清空选择"
                      disabled={actions.pending || actions.retryable}
                      onClick={() => browser.setCheckedIds([])}
                    >
                      清空
                    </Button>
                  ) : null}
                </div>
              ) : (
                <strong>问题列表</strong>
              )}
              <div className={browserStyles.sortControls}>
                <Select
                  aria-label="问题排序"
                  value={browser.params.sortBy ?? 'createdAt'}
                  options={[
                    { value: 'createdAt', label: '按时间' },
                    { value: 'path', label: '按路径' },
                    { value: 'line', label: '按行号' },
                    { value: 'riskLevel', label: '按风险' },
                    { value: 'reviewState', label: '按状态' },
                    { value: 'title', label: '按标题' }
                  ]}
                  onChange={(value) => filter('sortBy', value)}
                />
                <Button
                  type="text"
                  aria-label={`排序方向：${browser.params.sortOrder === 'desc' ? '降序' : '升序'}`}
                  icon={
                    browser.params.sortOrder === 'desc' ? (
                      <DownOutlined aria-hidden />
                    ) : (
                      <UpOutlined aria-hidden />
                    )
                  }
                  onClick={() =>
                    filter('sortOrder', browser.params.sortOrder === 'desc' ? 'asc' : 'desc')
                  }
                >
                  {browser.params.sortOrder === 'desc' ? '降序' : '升序'}
                </Button>
              </div>
            </header>
            {browser.items.isPending ? (
              <ContentState compact kind="loading" description="正在读取报告问题" />
            ) : browser.items.isError ? (
              <ContentState
                compact
                kind="error"
                description={
                  browser.conflict ? '复核草稿已更新，请刷新后继续浏览。' : '报告问题加载失败'
                }
              >
                <Button onClick={browser.refresh}>刷新问题列表</Button>
              </ContentState>
            ) : browser.items.data?.items.length ? (
              <div className={styles.issueList}>
                {browser.items.data.items.map((item: ReviewItem) => {
                  const title = reviewItemTitle(item)
                  const migration = migrationPresentation(item)
                  const runId = itemMigrationRunId(item)
                  return (
                    <div
                      key={item.id}
                      className={`${styles.issueRow} ${browser.itemId === item.id ? `${styles.selectedIssue} ${browserStyles.selectedReviewItem}` : ''}`}
                      data-review-state={item.reviewState}
                    >
                      {!readOnly ? (
                        <Checkbox
                          aria-label={`选择问题：${title}`}
                          checked={browser.checkedIds.includes(item.id)}
                          disabled={
                            locked ||
                            (!browser.checkedIds.includes(item.id) &&
                              browser.checkedIds.length >= 500)
                          }
                          onChange={(event) => updateChecked([item.id], event.target.checked)}
                        />
                      ) : null}
                      <button
                        className={styles.issueSelect}
                        type="button"
                        aria-pressed={browser.itemId === item.id}
                        onClick={() => browser.selectItem(item.id)}
                      >
                        <strong title={title}>{title}</strong>
                        <small>
                          {itemSource(item)} · {item.relativePath ?? '无源码定位'}
                          {item.startLine ? `:${item.startLine}` : ''}
                        </small>
                      </button>
                      <Tag color={reviewStateColors[item.reviewState]}>
                        {reviewStateLabels[item.reviewState]}
                      </Tag>
                      {item.enhancement ? (
                        <Tag
                          color={
                            item.enhancement.state !== 'PROPOSED'
                              ? 'default'
                              : item.enhancement.verdict === 'REMOVE'
                                ? 'gold'
                                : 'blue'
                          }
                        >
                          AI {suggestionLabels[item.enhancement.verdict]}
                          {item.enhancement.state !== 'PROPOSED'
                            ? ' · ' + suggestionStates[item.enhancement.state]
                            : ''}
                        </Tag>
                      ) : null}
                      {migration ? (
                        <Tag color={migration.color}>
                          {projectId && runId ? (
                            <Link
                              to={projectMigrationPath(projectId, runId, true)}
                              aria-label={`${migration.label}，查看迁移运行：${title}`}
                            >
                              {migration.label}
                            </Link>
                          ) : (
                            migration.label
                          )}
                        </Tag>
                      ) : null}
                    </div>
                  )
                })}
              </div>
            ) : (
              <p className={styles.noFiles}>
                {counts?.total === 0 ? '本报告没有问题条目。' : '当前筛选没有匹配问题。'}
              </p>
            )}
            <div className={styles.pagination}>
              <span>
                筛选结果 {filtered?.total ?? '—'} 项；全报告待复核{' '}
                {counts?.pendingReviewCount ?? '—'} 项
              </span>
              <Pagination
                size="small"
                current={browser.params.page}
                pageSize={browser.params.pageSize}
                total={browser.items.data?.total ?? 0}
                showSizeChanger
                pageSizeOptions={[10, 20, 50, 100, 200]}
                onChange={browser.paginate}
                disabled={browser.items.isPending || browser.items.isError}
              />
            </div>
          </section>
        ) : null}
        <Segmented<WorkspacePane>
          ref={paneSwitcherRef}
          aria-label="复核工作区视图"
          className={browserStyles.paneSwitcher}
          options={[
            { label: '源码', value: 'source' },
            { label: '文件', value: 'files' },
            { label: '问题依据', value: 'evidence' }
          ]}
          value={workspacePane}
          onChange={setWorkspacePane}
        />
        <div
          ref={paneRef}
          data-active-pane={workspacePane}
          style={paneStyle}
          className={`${styles.columns} ${browserStyles.columns}`}
        >
          <ReviewSourceTree
            reportId={reportId}
            active={active}
            selectedFile={browser.file?.fileKey}
            selectedPath={browser.file?.path}
            select={(location) => {
              browser.selectFile(location)
              showSourcePane()
            }}
          />
          <ReviewSourcePane
            browser={browser}
            disabled={locked}
            pending={actions.pending}
            submitManual={actions.submitManual}
            sourceSelectionVersion={actions.sourceSelectionVersion}
            savedManualVersion={actions.manualSaveVersions[browser.file?.fileKey ?? '']}
            reportId={reportId}
            sourceRevisionId={sourceRevisionId}
          />
          <ReviewItemEvidence
            item={browser.detail.data}
            loading={
              browser.loadingFileSelection || (Boolean(browser.itemId) && browser.detail.isPending)
            }
            error={browser.detail.isError}
            emptyDescription={
              browser.file && !browser.itemId
                ? browser.fileItems.isSuccess
                  ? '当前文件没有可定位的问题。'
                  : '暂无可用的问题定位，请检查源码区的问题导航。'
                : undefined
            }
            retry={() => void browser.detail.refetch()}
            onLocation={(location) => {
              browser.selectEvidenceLocation(location)
              showSourcePane()
            }}
            enhancementDisabled={detailLocked}
            onEnhancementDecision={
              detailWritable && detail?.enhancement && detail.enhancement.itemId === detail.id
                ? (accept) => {
                    if (detailLocked || detail.enhancement?.state !== 'PROPOSED') return
                    void actions.submit(
                      [detail.id],
                      !accept
                        ? 'OVERTURN_ENHANCEMENT'
                        : detail.enhancement.verdict === 'INSERT'
                          ? 'CONFIRM_INSERT'
                          : 'ACCEPT_ENHANCEMENT'
                    )
                  }
                : undefined
            }
            actions={
              !readOnly && browser.detail.data ? (
                <ReviewDecisionControls
                  key={browser.detail.data.id}
                  ids={[browser.detail.data.id]}
                  state={browser.detail.data.reviewState}
                  restoreState={browser.detail.data.restoreState}
                  disabled={detailLocked}
                  pending={actions.pending}
                  submit={actions.submit}
                />
              ) : undefined
            }
          />
        </div>
        {!readOnly ? (
          <ReviewConfirmationFooter
            reportId={reportId}
            version={browser.items.data?.draftVersion}
            counts={counts}
            writable={writable}
            pending={actions.pending}
            retryable={actions.retryable}
            active={active}
            currentFixList={currentFixList}
            fresh={qualificationFresh && !browser.items.isFetching}
            onFooterChange={onFooterChange}
            onConfirmedChange={onConfirmedChange}
            onManualRepair={onManualRepair}
            onNextPending={() => void browser.nextPending()}
            nextPendingBusy={browser.nextPendingBusy}
            nextPendingError={browser.nextPendingError}
            confirm={actions.confirm}
          />
        ) : null}
      </div>
    </ReviewSubmissionContext.Provider>
  )
}
