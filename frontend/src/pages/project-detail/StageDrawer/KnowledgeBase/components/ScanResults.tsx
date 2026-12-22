import { LinkOutlined } from '@ant-design/icons'
import { Button, Flex, Popconfirm, Tag, Tooltip } from 'antd'

import { getProjectKnowledgeBaseFindings } from '@/api/project/knowledge-base'
import BaseTable from '@/components/BaseTable'
import ShortIdentifier from '@/components/ShortIdentifier'
import type {
  ProjectKnowledgeBaseFinding,
  ProjectKnowledgeBaseScan
} from '@/types/project/knowledge-base'
import { formatDateTime } from '@/utils/display'

import { projectViewPath } from '../../../projectView'
import { projectQueryKeys } from '../../../queryKeys'
import { knowledgeBaseSeverityOptions } from '../../components/FindingDetail/tags'
import TaskExecutionRecord from '../../components/TaskExecutionRecord'
import { getExecutionStatusText } from '../../utils'
import { getKnowledgeBaseOverview, getKnowledgeBaseScanInput } from '../presentation'
import type { FindingFilters } from '../types'
import { findingColumns } from './findingColumns'

import styles from '../index.module.scss'

export function ScanResults({
  projectId,
  scan,
  onOpenFinding,
  onRescan,
  newerBuildAvailable = false,
  onShowHistory,
  onShowScanInfo,
  readOnly = false
}: {
  projectId: string
  scan: ProjectKnowledgeBaseScan
  onOpenFinding: (findingId: string) => void
  onRescan?: () => void
  newerBuildAvailable?: boolean
  onShowHistory?: () => void
  onShowScanInfo: () => void
  readOnly?: boolean
}) {
  const overview = getKnowledgeBaseOverview(scan.summary)
  const input = getKnowledgeBaseScanInput(scan)
  const columns = findingColumns(onOpenFinding)

  return (
    <div className={styles.content}>
      <section>
        <Flex align="center" justify="space-between" gap={8} wrap>
          <h3>概览</h3>
          <Flex align="center" gap={8} wrap>
            {readOnly ? <Tag>只读记录</Tag> : null}
            {onRescan && newerBuildAvailable ? (
              <>
                <span className={styles.prerequisiteHint}>可用 x86 构建可增强下次扫描</span>
                <Button onClick={onRescan}>使用构建结果重新扫描</Button>
              </>
            ) : onRescan ? (
              <Popconfirm
                cancelText="取消"
                description="重新扫描会生成新的扫描结果。"
                okText="继续"
                title="确认重新扫描？"
                onConfirm={onRescan}
              >
                <Button>重新扫描</Button>
              </Popconfirm>
            ) : null}
            {onShowHistory ? (
              <Button type="link" onClick={onShowHistory}>
                查看历史记录
              </Button>
            ) : null}
          </Flex>
        </Flex>
        <TaskExecutionRecord
          key={scan.taskId}
          projectId={projectId}
          taskId={scan.taskId}
          status={scan.status}
          startedAt={scan.startedAt}
          finishedAt={scan.finishedAt}
        />
        <div className={styles.scanOverview}>
          <div className={styles.scanRunSummary}>
            <div className={styles.scanRunMetaItem}>
              <span>扫描输入</span>
              <strong>
                {input.mode === 'unknown'
                  ? '输入未知'
                  : input.mode === 'source'
                    ? '仅当前源码'
                    : input.buildId
                      ? `当前源码 + x86 构建 ${input.buildId}`
                      : '当前源码 + x86 构建增强'}
              </strong>
            </div>
            <div className={styles.scanRunStatus}>
              <span className={styles.scanStatusDot} aria-hidden="true" />
              <div>
                <span>扫描状态</span>
                <strong>{getExecutionStatusText(scan.status)}</strong>
              </div>
            </div>
            <div className={styles.scanRunMetaItem}>
              <span>扫描 ID</span>
              <Tooltip title="查看扫描信息">
                <Button
                  aria-label="查看扫描信息"
                  className={styles.scanLink}
                  type="link"
                  onClick={onShowScanInfo}
                >
                  <ShortIdentifier value={scan.id} />
                  <LinkOutlined />
                </Button>
              </Tooltip>
            </div>
            <div className={styles.scanRunMetaItem}>
              <span>完成时间</span>
              <strong>{formatDateTime(scan.finishedAt)}</strong>
            </div>
          </div>
          <div className={styles.scanOverviewContent}>
            <div className={styles.scanScalePanel}>
              <span className={styles.scanOverviewLabel}>扫描规模</span>
              <div className={styles.scanScaleSummary}>
                <div data-tone="findings">
                  <span>发现项</span>
                  <strong>{overview.findingCount}</strong>
                </div>
                <div data-tone="files">
                  <span>扫描文件</span>
                  <strong>{overview.files}</strong>
                </div>
              </div>
            </div>
            <div className={styles.scanComposition}>
              <span className={styles.scanOverviewLabel}>结果构成</span>
              <div className={styles.scanAttributeSummary}>
                <span data-active={overview.issueCount > 0} data-tone="issue">
                  问题 <strong>{overview.issueCount}</strong>
                </span>
                <span data-active={overview.hintCount > 0} data-tone="hint">
                  提示 <strong>{overview.hintCount}</strong>
                </span>
              </div>
            </div>
            <div className={styles.scanActionPanel}>
              <span className={styles.scanOverviewLabel}>处理关注</span>
              <div className={styles.scanAttributeSummary}>
                <span data-active={overview.blockingCount > 0} data-tone="blocking">
                  阻塞项 <strong>{overview.blockingCount}</strong>
                </span>
              </div>
            </div>
            <div className={styles.scanPathPanel}>
              <span className={styles.scanOverviewLabel}>目标路径判断</span>
              <div className={styles.scanAttributeSummary}>
                <span
                  data-active={
                    overview.portabilityGapCount !== null && overview.portabilityGapCount > 0
                  }
                  data-tone="gap"
                >
                  缺少可移植替代{' '}
                  <strong
                    title={
                      overview.portabilityGapCount === null ? '当前扫描未完成此项分析' : undefined
                    }
                  >
                    {overview.portabilityGapCount ?? '--'}
                  </strong>
                </span>
                <span data-active={overview.inactiveOrGuardedCount > 0} data-tone="inactive">
                  当前目标未选中 <strong>{overview.inactiveOrGuardedCount}</strong>
                </span>
              </div>
            </div>
          </div>
          {overview.status && overview.status !== 'complete' ? (
            <p className={styles.scanCompletenessNotice}>
              部分输入未完成，当前数据仅反映已分析范围。
            </p>
          ) : null}
        </div>
      </section>
      <section className={styles.resultsSection}>
        <Flex align="center" justify="space-between">
          <h3>扫描结果</h3>
          {!readOnly ? (
            <Button type="link" href={projectViewPath(projectId, 'steps', 'report')}>
              前往结果评估
            </Button>
          ) : null}
        </Flex>
        <BaseTable<ProjectKnowledgeBaseFinding, FindingFilters>
          autoHeight
          columns={columns}
          emptyDescription="暂无知识库扫描结果"
          errorDescription="扫描结果加载失败"
          pagination={{ initialPageSize: 10 }}
          queryKey={projectQueryKeys.knowledgeBaseFindings(scan.id)}
          request={(query) =>
            getProjectKnowledgeBaseFindings(scan.id, {
              filePath: query.filePath,
              page: query.page,
              pageSize: query.pageSize,
              severity: query.severity,
              status: query.status
            })
          }
          rowKey="id"
          scroll={{ x: 1200 }}
          tableLayout="fixed"
          toolbar={{
            filters: {
              fields: [
                { name: 'filePath', placeholder: '搜索文件路径', type: 'search' },
                {
                  name: 'severity',
                  options: knowledgeBaseSeverityOptions,
                  placeholder: '风险',
                  type: 'select'
                },
                {
                  name: 'status',
                  options: [
                    { label: '已发现', value: 'DETECTED' },
                    { label: '已抑制', value: 'SUPPRESSED' }
                  ],
                  placeholder: '状态',
                  type: 'select'
                }
              ]
            }
          }}
        />
      </section>
    </div>
  )
}
