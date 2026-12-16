import { useState } from 'react'
import { Input, Select } from 'antd'

import type { ReviewListParams } from '@/types/project/assessment-review'

import {
  type MigrationReviewState,
  migrationStateOptions,
  reviewSourceLabels,
  reviewStateLabels
} from '../reviewPresentation'

import browserStyles from './AssessmentReviewBrowser.module.scss'
import styles from './AssessmentWorkspace.module.scss'

export default function ReviewListFilters({
  params,
  filter,
  migrationState,
  onMigrationStateChange
}: {
  params: ReviewListParams
  filter: (key: keyof ReviewListParams, value: string | undefined) => void
  migrationState?: MigrationReviewState
  onMigrationStateChange: (value?: MigrationReviewState) => void
}) {
  const [search, setSearch] = useState('')
  return (
    <div className={styles.batchToolbar}>
      <div className={browserStyles.filters}>
        <Input.Search
          aria-label="搜索报告问题"
          allowClear
          placeholder="搜索标题或路径"
          value={search}
          onChange={(event) => {
            setSearch(event.target.value)
            if (!event.target.value) filter('keyword', undefined)
          }}
          onSearch={(value) => filter('keyword', value.trim())}
        />
        <Select
          allowClear
          aria-label="筛选问题状态"
          placeholder="全部状态"
          value={params.reviewState}
          options={Object.entries(reviewStateLabels).map(([value, label]) => ({
            value,
            label
          }))}
          onChange={(value) => filter('reviewState', value)}
        />
        <Select
          allowClear
          aria-label="筛选迁移状态"
          placeholder="全部迁移状态"
          value={migrationState}
          options={migrationStateOptions}
          onChange={onMigrationStateChange}
        />
        <Select
          allowClear
          aria-label="筛选问题来源"
          placeholder="全部分析来源"
          value={params.sourceType}
          options={Object.entries(reviewSourceLabels).map(([value, label]) => ({
            value,
            label
          }))}
          onChange={(value) => filter('sourceType', value)}
        />
        <Select
          allowClear
          aria-label="筛选条目来源"
          placeholder="扫描与人工"
          value={params.origin}
          options={[
            { value: 'SCANNER', label: '扫描发现' },
            { value: 'MANUAL', label: '人工补充' }
          ]}
          onChange={(value) => filter('origin', value)}
        />
        <Select
          allowClear
          aria-label="筛选 AI 增强建议"
          placeholder="AI 建议过滤"
          value={params.enhancement}
          options={[
            { value: 'PROPOSED', label: '有 AI 建议' },
            { value: 'REMOVE', label: 'AI 建议剔除' },
            { value: 'ADJUST', label: 'AI 建议优化' }
          ]}
          onChange={(value) => filter('enhancement', value)}
        />
      </div>
    </div>
  )
}
