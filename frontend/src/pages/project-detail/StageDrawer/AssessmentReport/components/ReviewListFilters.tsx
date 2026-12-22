import { useState } from 'react'
import { Input, Select } from 'antd'

import type { ReviewListParams } from '@/types/project/assessment-review'
import { normalizeFilterValue, withAllFilterOption } from '@/utils/filterOptions'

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
  showSuggestions = true,
  filter,
  migrationState,
  onMigrationStateChange
}: {
  showSuggestions?: boolean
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
          virtual={false}
          allowClear
          aria-label="筛选问题状态"
          placeholder="全部状态"
          value={params.reviewState}
          options={withAllFilterOption(
            Object.entries(reviewStateLabels).map(([value, label]) => ({
              value,
              label
            }))
          )}
          onChange={(value) => filter('reviewState', normalizeFilterValue(value))}
        />
        <Select
          virtual={false}
          allowClear
          aria-label="筛选迁移状态"
          placeholder="全部迁移状态"
          value={migrationState}
          options={withAllFilterOption(migrationStateOptions)}
          onChange={(value) =>
            onMigrationStateChange(normalizeFilterValue(value) as MigrationReviewState | undefined)
          }
        />
        <Select
          virtual={false}
          allowClear
          aria-label="筛选问题来源"
          placeholder="全部分析来源"
          value={params.sourceType}
          options={withAllFilterOption(
            Object.entries(reviewSourceLabels).map(([value, label]) => ({
              value,
              label
            }))
          )}
          onChange={(value) => filter('sourceType', normalizeFilterValue(value))}
        />
        <Select
          virtual={false}
          allowClear
          aria-label="筛选条目来源"
          placeholder="扫描与人工"
          value={params.origin}
          options={withAllFilterOption([
            { value: 'SCANNER', label: '扫描发现' },
            { value: 'MANUAL', label: '人工补充' }
          ])}
          onChange={(value) => filter('origin', normalizeFilterValue(value))}
        />
        {showSuggestions ? (
          <Select
            virtual={false}
            allowClear
            aria-label="筛选 AI 建议"
            placeholder="全部 AI 建议"
            value={params.enhancement}
            options={withAllFilterOption([
              { value: 'PROPOSED', label: '全部待处理建议' },
              { value: 'REMOVE', label: '待处理 · 排除' },
              { value: 'ADJUST', label: '待处理 · 调整' },
              { value: 'INSERT', label: '待处理 · 新增' }
            ])}
            onChange={(value) => filter('enhancement', normalizeFilterValue(value))}
          />
        ) : null}
      </div>
    </div>
  )
}
