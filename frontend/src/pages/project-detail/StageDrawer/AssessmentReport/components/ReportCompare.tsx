import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Flex, Pagination, Radio, Select } from 'antd'

import { getProjectEvaluationReports } from '@/api/project/assessment-report'
import { getAssessmentConfirmations } from '@/api/project/assessment-review'
import { compareReports } from '@/api/project/run-history'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { ProjectEvaluationReport } from '@/types/project'
import type { ProjectTask } from '@/types/project/task'
import { formatDateTime } from '@/utils/display'

import { assessmentReviewQueryKeys as keys } from '../../../assessmentReviewQueryKeys'
import { ComparisonResult } from '../../../components/ComparisonResults'
import { Retry } from '../../../components/RunHistory'
import TaskLogLink from '../../../components/TaskLogLink'
import { projectQueryKeys } from '../../../queryKeys'

function ConfirmationPicker({
  id,
  label,
  value,
  change
}: {
  id: string
  label: string
  value?: string
  change: (id?: string) => void
}) {
  const [page, setPage] = useState(1)
  const params = { page, pageSize: 20 }
  const q = useQuery({
    queryKey: keys.confirmations(id, params),
    queryFn: () => getAssessmentConfirmations(id, params)
  })
  if (q.isError) return <Retry retry={q.refetch} />
  return (
    <>
      {label}
      <Select
        aria-label={label}
        placeholder="选择已确认的清单"
        value={value}
        loading={q.isFetching}
        onChange={change}
        options={q.data?.items.map((item) => ({
          value: item.id,
          label:
            '版本 ' +
            item.draftVersion +
            ' · ' +
            formatDateTime(item.confirmedAt) +
            ' · ' +
            item.itemCount +
            ' 项'
        }))}
      />
      {q.data && q.data.total > 20 && (
        <Pagination
          simple
          current={page}
          pageSize={20}
          total={q.data.total}
          showSizeChanger={false}
          onChange={(n) => {
            setPage(n)
            change()
          }}
        />
      )}
    </>
  )
}
export default function ReportCompare({ target }: { target: ProjectEvaluationReport }) {
  const [page, setPage] = useState(1)
  const [base, setBase] = useState<string>()
  const [left, setLeft] = useState<string>()
  const [right, setRight] = useState<string>()
  const [lists, setLists] = useState(false)
  const [task, setTask] = useState<ProjectTask>()
  const params = {
    page,
    pageSize: 20,
    status: 'SUCCEEDED' as const,
    sortBy: 'generatedAt' as const,
    sortDirection: 'desc' as const
  }
  const q = useQuery({
    queryKey: [...projectQueryKeys.evaluationReports(target.projectId), 'comparison', params],
    queryFn: () => getProjectEvaluationReports(target.projectId, params)
  })
  const mutation = useSessionMutation({
    sessionKey: target.id,
    active: true,
    mutationFn: () =>
      compareReports(
        target.id,
        lists
          ? {
              basis: 'CONFIRMED_FIX_LIST',
              baseReportId: base!,
              baseConfirmationId: left!,
              targetConfirmationId: right!
            }
          : { basis: 'REPORT_FACTS', baseReportId: base! }
      ),
    onSuccess: setTask
  })
  if (task)
    return typeof task.resource?.id === 'string' && task.resource.id !== task.id ? (
      <ComparisonResult projectId={target.projectId} id={task.resource.id} />
    ) : (
      <TaskLogLink projectId={target.projectId} taskId={task.id} />
    )
  const options = q.data?.items
    .filter(
      (item) =>
        item.projectId === target.projectId &&
        item.id !== target.id &&
        item.reportType === target.reportType &&
        item.status === 'SUCCEEDED'
    )
    .map((item) => ({
      value: item.id,
      label: formatDateTime(item.generatedAt) + ' · ' + item.id.slice(0, 8)
    }))
  return (
    <Flex vertical gap={12}>
      目标报告 · {formatDateTime(target.generatedAt)} · {target.id.slice(0, 8)}
      {q.isError ? (
        <Retry retry={q.refetch} />
      ) : (
        <Select
          aria-label="基准报告"
          placeholder="选择基准报告"
          value={base}
          loading={q.isFetching}
          options={options}
          disabled={mutation.isPending}
          onChange={(id) => {
            setBase(id)
            setLeft(undefined)
          }}
        />
      )}
      {q.data && q.data.total > 20 && (
        <Pagination
          simple
          current={page}
          pageSize={20}
          total={q.data.total}
          showSizeChanger={false}
          onChange={(n) => {
            setPage(n)
            setBase(undefined)
            setLeft(undefined)
          }}
        />
      )}
      <Radio.Group
        value={lists}
        disabled={mutation.isPending}
        onChange={(e) => setLists(e.target.value)}
        options={[
          { value: false, label: '报告内容' },
          { value: true, label: '已确认的修复清单' }
        ]}
      />
      {lists && base && (
        <>
          <ConfirmationPicker key={base} id={base} label="基准清单" change={setLeft} value={left} />
          <ConfirmationPicker id={target.id} label="目标清单" change={setRight} value={right} />
        </>
      )}
      <div>
        <Button
          type="primary"
          disabled={
            q.isError ||
            q.isFetching ||
            !options?.some((item) => item.value === base) ||
            (lists && (!left || !right))
          }
          loading={mutation.isPending}
          onClick={() => mutation.mutate()}
        >
          开始对比
        </Button>
      </div>
    </Flex>
  )
}
