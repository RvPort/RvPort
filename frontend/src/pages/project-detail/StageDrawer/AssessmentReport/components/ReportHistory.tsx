import { Button, Tag } from 'antd'

import { getProjectEvaluationReports } from '@/api/project/assessment-report'
import BaseTable from '@/components/BaseTable'
import type { ProjectEvaluationReport } from '@/types/project'
import { formatDateTime, getTaskStatusPresentation } from '@/utils/display'

import { HistoryButton } from '../../../components/RunHistory'
import { projectQueryKeys } from '../../../queryKeys'
import ReportCompare from './ReportCompare'

import tableButtons from '@/styles/tableButtons.module.scss'

export default function ReportHistory({
  projectId,
  onOpen
}: {
  projectId: string
  onOpen: (id: string) => void
}) {
  return (
    <BaseTable<ProjectEvaluationReport, Record<string, never>>
      autoHeight
      rowKey="id"
      queryKey={[...projectQueryKeys.evaluationReports(projectId), 'history']}
      pagination={{ initialPageSize: 20 }}
      emptyDescription="暂无评估报告记录"
      errorDescription="评估报告记录加载失败"
      request={(query) =>
        getProjectEvaluationReports(projectId, {
          page: query.page,
          pageSize: query.pageSize,
          sortBy: 'createdAt',
          sortDirection: 'desc'
        })
      }
      columns={[
        {
          title: '评估报告',
          render: (_, row) => (
            <>
              <div>{formatDateTime(row.generatedAt ?? row.createdAt)}</div>
              <small title={row.id}>#{row.id.slice(0, 8)}</small>
              {row.review?.publishState === 'CURRENT' ? <Tag>当前报告</Tag> : null}
            </>
          )
        },
        {
          title: '源码版本',
          dataIndex: 'sourceRevisionId',
          render: (revision: string) => <span title={revision}>{revision.slice(0, 8)}</span>
        },
        {
          title: '状态',
          dataIndex: 'status',
          render: (status) => {
            const { color, label } = getTaskStatusPresentation(status)
            return <Tag color={color}>{label}</Tag>
          }
        },
        {
          title: '复核与清单',
          render: (_, row) => {
            const review = row.review
            const counts = review?.draftSummary
            if (!review || !counts) return '—'
            const state = review.confirmationState
            const summary =
              state === 'CONFIRMED_EMPTY'
                ? '已确认无需修复'
                : state === 'CONFIRMED_WITH_ITEMS'
                  ? `已确认 · ${counts.toFixCount} 项待修复`
                  : state === 'NEEDS_CONFIRMATION'
                    ? '待重新确认'
                    : '待确认'
            return (
              <>
                <div>{summary}</div>
                <small>
                  已复核 {counts.total - counts.pendingReviewCount} / {counts.total}
                </small>
              </>
            )
          }
        },
        {
          title: '操作',
          render: (_, row) => (
            <>
              <Button
                className={tableButtons.textButton}
                type="link"
                onClick={() => onOpen(row.id)}
              >
                查看
              </Button>
              {row.status === 'SUCCEEDED' && (
                <HistoryButton title="报告对比" label="对比">
                  <ReportCompare target={row} />
                </HistoryButton>
              )}
            </>
          )
        }
      ]}
    />
  )
}
