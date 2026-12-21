import { useState } from 'react'
import { keepPreviousData, useQuery } from '@tanstack/react-query'
import { Card, Flex, Pagination, Tag, Typography } from 'antd'

import { getProjectTestComparisons } from '@/api/project/automated-test'
import { formatDateTime, getTaskStatusPresentation } from '@/utils/display'

import { TestFindings } from '../../components/ComparisonResults'
import { projectQueryKeys } from '../../queryKeys'
import StageStateNotice from '../components/StageStateNotice'
import StageSurface from '../components/StageSurface'
import StageViewLoading from '../components/StageViewLoading'
import type { StageDrawerProps } from '../types'
import { getComparisonPresentation, getComparisonSummary } from '../utils/comparisonPresentation'

const pageSize = 20

export default function TestComparison({
  projectId,
  visible,
  onClose,
  onStageChange
}: StageDrawerProps) {
  const [page, setPage] = useState(1)
  const records = useQuery({
    queryKey: projectQueryKeys.testComparisonPage(projectId, page, pageSize),
    queryFn: () => getProjectTestComparisons(projectId ?? '', { page, pageSize }),
    enabled: visible && !!projectId,
    placeholderData: keepPreviousData
  })

  return (
    <StageSurface
      title={{ title: '结果比对' }}
      visible={visible}
      onClose={onClose}
      refresh={{
        label: '刷新比对记录',
        loading: records.isFetching,
        onClick: () => void records.refetch()
      }}
    >
      <Flex vertical gap={12}>
        {records.isError ? (
          <StageStateNotice
            variant="request-error"
            title="比对记录加载失败"
            primaryAction={{ label: '重试加载比对记录', onClick: () => void records.refetch() }}
          />
        ) : null}
        {records.isLoading ? <StageViewLoading description="正在加载比对记录" /> : null}
        {records.isSuccess && records.data.total === 0 ? (
          <StageStateNotice
            variant="waiting"
            startup
            primaryActionInHeader
            title="等待双端自动化测试结果"
            description="同一批次的两端测试完成后，会自动生成比对记录。"
            primaryAction={
              onStageChange
                ? { label: '前往自动化测试', onClick: () => onStageChange('test') }
                : undefined
            }
          />
        ) : null}
        {records.data?.items.map((record) => {
          const status = getTaskStatusPresentation(record.status)
          const outcome = getComparisonPresentation(record)
          return (
            <Card
              key={record.id}
              size="small"
              title={outcome.headline}
              extra={<Tag color={status.color}>{status.label}</Tag>}
            >
              <Flex vertical gap={4}>
                <TestFindings id={record.id} refresh={() => void records.refetch()} />
                <Typography.Paragraph>{getComparisonSummary(record)}</Typography.Paragraph>
                <Typography.Text type="secondary">
                  {formatDateTime(record.finishedAt ?? record.createdAt)} · 测试批次{' '}
                  {record.testBatchId}
                </Typography.Text>
                {record.recommendation ? (
                  <Typography.Paragraph>{record.recommendation}</Typography.Paragraph>
                ) : null}
                {record.unavailableCode || record.errorCode ? (
                  <Typography.Text type="warning">此批次未生成可用的比对结果。</Typography.Text>
                ) : null}
              </Flex>
            </Card>
          )
        })}
        {records.data && records.data.total > pageSize ? (
          <Pagination
            current={page}
            pageSize={pageSize}
            total={records.data.total}
            showSizeChanger={false}
            onChange={setPage}
          />
        ) : null}
      </Flex>
    </StageSurface>
  )
}
