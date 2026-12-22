import { useContext, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Flex, Pagination } from 'antd'

import { getAssessmentConfirmation, getAssessmentLatest } from '@/api/project/assessment-review'
import ContentState from '@/components/ContentState'
import type { RepairBase } from '@/types/project/source-workspace'

import { confirmedReviewItem, currentConfirmedFixList } from '../../assessmentConfirmation'
import { assessmentReviewQueryKeys as keys } from '../../assessmentReviewQueryKeys'
import { ProjectOverviewContext } from '../../ProjectOverviewContext'
import type { StageDrawerProps } from '../types'
import { reviewItemTitle } from '../utils/findingTitle'
import SourceRepair from './SourceRepair'

import styles from './index.module.scss'

export default function ConfirmedRepairEntry({
  projectId,
  visible,
  onStageChange,
  onDirtyChange
}: StageDrawerProps) {
  const [base, setBase] = useState<RepairBase>()
  const workspace = useContext(ProjectOverviewContext)?.data?.sourceWorkspace
  const [cursor, setCursor] = useState<{ id: string; page: number }>()
  const latest = useQuery({
    queryKey: keys.latest(projectId ?? ''),
    queryFn: () => getAssessmentLatest(projectId ?? ''),
    enabled: visible && Boolean(projectId),
    refetchOnMount: 'always',
    refetchOnWindowFocus: 'always',
    refetchInterval: visible ? 15000 : false
  })
  const fix = latest.data?.currentFixList
  const page = cursor?.id === fix?.confirmationId ? (cursor?.page ?? 1) : 1
  const setPage = (page: number) => {
    if (fix?.confirmationId) setCursor({ id: fix.confirmationId, page })
  }
  const report = latest.data?.currentReport
  const current = Boolean(
    latest.data?.freshness === 'CURRENT' &&
    report?.sourceRevisionId &&
    report.sourceRevisionId === latest.data.context.sourceRevisionId &&
    report.draftVersion != null &&
    currentConfirmedFixList(fix, report.reportId, report.draftVersion)
  )
  const empty = current && fix?.reasonCode === 'CONFIRMED_EMPTY'
  const eligible = current && !empty && !latest.isError && !latest.isFetching
  const params = { page, pageSize: 20, scope: 'TO_FIX' as const }
  const detail = useQuery({
    queryKey: keys.confirmation(fix?.reportId ?? '', fix?.confirmationId ?? '', params),
    queryFn: () =>
      getAssessmentConfirmation(fix?.reportId ?? '', fix?.confirmationId ?? '', params),
    enabled: visible && eligible
  })
  const usable =
    eligible &&
    detail.data?.availableForCurrentWorkflow &&
    detail.data.reportId === fix?.reportId &&
    detail.data.confirmationId === fix?.confirmationId &&
    detail.data.draftVersion === fix?.draftVersion &&
    detail.data.itemCount === fix?.itemCount
  return (
    <Flex gap={12} vertical>
      {projectId && base && (
        <SourceRepair
          projectId={projectId}
          base={base}
          close={() => setBase(undefined)}
          onDirtyChange={onDirtyChange}
        />
      )}
      {latest.isPending || latest.isFetching ? (
        <ContentState kind="loading" description="正在核对当前确认清单" />
      ) : latest.isError ? (
        <ContentState kind="error" description="当前清单读取失败">
          <Button onClick={() => void latest.refetch()}>重新读取清单</Button>
        </ContentState>
      ) : !eligible ? (
        <ContentState
          kind="empty"
          description={
            empty
              ? '当前已确认无需修复。'
              : latest.data?.freshness === 'STALE' || fix?.reasonCode === 'REPORT_CONTEXT_CHANGED'
                ? '迁移上下文已变化，请重新生成并确认清单。'
                : '请先确认当前版本的待修复清单。'
          }
        >
          {onStageChange && (
            <Button onClick={() => onStageChange(empty ? 'build' : 'report')}>
              {empty ? '前往构建验证' : '前往结果评估'}
            </Button>
          )}
        </ContentState>
      ) : detail.isPending || detail.isFetching ? (
        <ContentState kind="loading" description="正在读取已确认待修复项" />
      ) : detail.isError ? (
        <ContentState kind="error" description="确认清单读取失败">
          <Button onClick={() => void detail.refetch()}>重试确认清单</Button>
        </ContentState>
      ) : !usable ? (
        <ContentState kind="error" description="该确认清单已失效，请重新核对当前版本。">
          {onStageChange && <Button onClick={() => onStageChange('report')}>前往结果评估</Button>}
        </ContentState>
      ) : (
        <>
          <Flex align="center" justify="space-between" gap={8} wrap>
            <strong>待修复 {fix?.itemCount} 项</strong>
            {onStageChange && (
              <Button type="link" onClick={() => onStageChange('report')}>
                查看评估报告
              </Button>
            )}
          </Flex>
          <ul className={styles.fixList} aria-label="待修复问题">
            {detail.data.items.map((row) => {
              const item = confirmedReviewItem(row)
              return (
                <li key={row.itemId}>
                  <span>{item?.title ? reviewItemTitle(item) : '问题名称缺失'}</span>
                  {item?.relativePath && (
                    <code>
                      {item.relativePath}
                      {item.startLine ? `:${item.startLine}` : ''}
                    </code>
                  )}
                  {item?.sourceType === 'DEPENDENCY_RESULT' && onStageChange && (
                    <Button type="link" onClick={() => onStageChange('rv-dependency-analysis')}>
                      查看依赖分析
                    </Button>
                  )}
                </li>
              )
            })}
          </ul>
          {detail.data.total > params.pageSize && (
            <Pagination
              size="small"
              current={page}
              pageSize={params.pageSize}
              total={detail.data.total}
              showSizeChanger={false}
              onChange={setPage}
            />
          )}
          {workspace?.state === 'READY' &&
            workspace.headCommit &&
            workspace.workspaceVersion &&
            workspace.headRevisionId === report?.sourceRevisionId &&
            fix?.confirmationId && (
              <div>
                <Button
                  type="primary"
                  onClick={() =>
                    setBase({
                      expectedHeadCommit: workspace.headCommit!,
                      expectedWorkspaceVersion: workspace.workspaceVersion!,
                      confirmationId: fix.confirmationId!
                    })
                  }
                >
                  在线修复源码
                </Button>
              </div>
            )}
          {onStageChange && (
            <div>
              <Button onClick={() => onStageChange('assets')}>提交修复后的源码</Button>
            </div>
          )}
        </>
      )}
    </Flex>
  )
}
