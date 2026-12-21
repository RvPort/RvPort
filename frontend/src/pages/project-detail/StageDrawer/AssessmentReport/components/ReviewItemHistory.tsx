import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Pagination } from 'antd'

import { getAssessmentReviewItem } from '@/api/project/assessment-review'
import ContentState from '@/components/ContentState'
import type { ReviewState } from '@/types/project/assessment-review'

import { assessmentReviewQueryKeys as keys } from '../../../assessmentReviewQueryKeys'
import { reviewStateLabels } from '../reviewPresentation'

import styles from './AssessmentReviewBrowser.module.scss'

const actions: Record<string, string> = {
  INCLUDE: '设为待修复',
  EXCLUDE: '排除',
  RESTORE: '恢复',
  ADD: '人工补充',
  ACCEPT_ENHANCEMENT: '采纳 AI 建议',
  OVERTURN_ENHANCEMENT: '不采纳 AI 建议',
  CONFIRM_INSERT: '确认新增问题'
}
const stateLabel = (value: unknown) =>
  value && typeof value === 'object'
    ? (reviewStateLabels[(value as { reviewState: ReviewState }).reviewState] ?? '—')
    : '—'
export default function ReviewItemHistory({
  reportId,
  itemId
}: {
  reportId: string
  itemId: string
}) {
  const [open, setOpen] = useState(false)
  const [page, setPage] = useState(1)
  const params = { include: 'history' as const, historyPage: page, historyPageSize: 10 }
  const query = useQuery({
    queryKey: keys.item(reportId, itemId, params),
    queryFn: () => getAssessmentReviewItem(reportId, itemId, params),
    enabled: open
  })
  return (
    <details
      className={styles.evidenceDisclosure}
      onToggle={(event) => setOpen(event.currentTarget.open)}
    >
      <summary>复核记录</summary>
      {open ? (
        query.isPending ? (
          <ContentState compact kind="loading" description="正在读取复核记录" />
        ) : query.isError ? (
          <ContentState compact kind="error" description="复核记录读取失败">
            <Button onClick={() => void query.refetch()}>重试复核记录</Button>
          </ContentState>
        ) : (
          <>
            {query.data?.history?.items.length ? (
              <ol className={styles.auditList}>
                {query.data.history.items.map((event) => (
                  <li key={String(event.id)}>
                    <strong>{actions[String(event.action)] ?? String(event.action)}</strong>
                    <div>
                      {stateLabel(event.beforeValue)} → {stateLabel(event.afterValue)}
                    </div>
                    <div>
                      操作人：{String(event.actorId)} · {String(event.createdAt)}
                    </div>
                    <details>
                      <summary>查看变更详情</summary>
                      <pre>
                        {JSON.stringify(
                          { before: event.beforeValue, after: event.afterValue },
                          null,
                          2
                        )}
                      </pre>
                    </details>
                  </li>
                ))}
              </ol>
            ) : (
              <p>暂无人工复核记录。</p>
            )}
            {(query.data?.history?.total ?? 0) > 10 ? (
              <Pagination
                size="small"
                current={page}
                total={query.data?.history?.total}
                pageSize={10}
                showSizeChanger={false}
                onChange={setPage}
              />
            ) : null}
          </>
        )
      ) : null}
    </details>
  )
}
