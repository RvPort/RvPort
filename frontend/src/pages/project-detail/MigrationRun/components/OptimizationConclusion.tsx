import { Alert, Button } from 'antd'

import type { AiMigrationOptimization, OptimizationRegression } from '@/types/project/ai-migration'

import TaskLogLink from '../../components/TaskLogLink'
import type { OptimizationResult } from '../stageArtifacts'
import type { useOptimizationResult } from '../useStageResults'
import ResultDetails from './ResultDetails'
import StageFile from './StageFile'

import styles from './StageConclusions.module.scss'

const verdicts = { PASS: '通过', FAIL: '未通过', NOT_RUN: '未执行' }
function Regression({ value }: { value?: OptimizationRegression }) {
  if (!value) return null
  return (
    <div className={styles.note}>
      <div className={styles.cases}>
        <strong>回归验证</strong>
        {value.correctness && <span>正确性 · {verdicts[value.correctness]}</span>}
        {value.l2_regress && <span>性能回归 · {verdicts[value.l2_regress]}</span>}
      </div>
      {value.note && <p>{value.note}</p>}
    </div>
  )
}

function Hotspots({ items }: { items: OptimizationResult['hotspots'] }) {
  return (
    <ResultDetails
      title="优化热点"
      items={items.map((item, index) => {
        const failed =
          item.regression?.correctness === 'FAIL' || item.regression?.l2_regress === 'FAIL'
        return {
          key: item.hotspot + index,
          failed,
          title: (
            <>
              <code>{item.hotspot}</code>
              {item.files?.length ? (
                <span className={styles.muted}>{item.files.length} 个文件</span>
              ) : null}
              {failed && <span className={styles.failure}>回归未通过</span>}
            </>
          ),
          detail: (
            <>
              <dl className={styles.facts}>
                {item.files?.length ? (
                  <>
                    <dt>涉及文件</dt>
                    <dd>
                      {item.files.map((file) => (
                        <StageFile file={file} key={file} />
                      ))}
                    </dd>
                  </>
                ) : null}
                {item.strategy && (
                  <>
                    <dt>优化方案</dt>
                    <dd>{item.strategy}</dd>
                  </>
                )}
                {item.environment && (
                  <>
                    <dt>测试环境</dt>
                    <dd>{item.environment}</dd>
                  </>
                )}
                {item.conclusion && (
                  <>
                    <dt>优化结论</dt>
                    <dd>{item.conclusion}</dd>
                  </>
                )}
              </dl>
              {item.comparisons?.length ? (
                <table className={styles.comparison}>
                  <thead>
                    <tr>
                      <th>指标</th>
                      <th>优化前</th>
                      <th>优化后</th>
                    </tr>
                  </thead>
                  <tbody>
                    {item.comparisons.map((row) => (
                      <tr key={row.label}>
                        <td>{row.label}</td>
                        <td>{row.before}</td>
                        <td>{row.after}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              ) : null}
              <Regression value={item.regression} />
              {!item.files?.length &&
                !item.strategy &&
                !item.environment &&
                !item.conclusion &&
                !item.comparisons?.length &&
                !item.regression && <p className={styles.muted}>该热点未提供详细结果。</p>}
            </>
          )
        }
      })}
    />
  )
}

export default function OptimizationConclusion({
  record,
  state
}: {
  record: AiMigrationOptimization
  state: ReturnType<typeof useOptimizationResult>
}) {
  const { query, available } = state
  const result = query.data
  const taskFailed = record.status !== 'SUCCEEDED'
  const diagnostic = record.taskId && (
    <TaskLogLink projectId={record.projectId} taskId={record.taskId} diagnostic />
  )
  if (taskFailed)
    return (
      <>
        {!record.summary?.failureReason && record.status === 'FAILED' && (
          <p>本次任务未返回失败原因。</p>
        )}
        {diagnostic && <div>{diagnostic}</div>}
      </>
    )
  if (!available) return <p>本次运行未提供优化结果，无法确认优化结论。</p>
  if (!result)
    return query.isError ? (
      <Alert
        type="warning"
        title="优化结果读取失败"
        action={<Button onClick={() => void query.refetch()}>重试</Button>}
      />
    ) : (
      <p role="status">正在读取优化结果…</p>
    )
  const missingTool = /NOT FOUND|未找到|未安装/i.test(result.llvm)
  const version = result.required.match(/LLVM\s*(?:>=|≥)\s*([\d.]+)/i)?.[1]
  return (
    <div className={styles.outcome}>
      {result.failed && (
        <>
          <Alert
            type="error"
            showIcon
            title={missingTool ? '执行环境缺少 llvm-mca，无法完成优化' : '本次性能优化未能完成'}
            description={
              missingTool ? (
                <>
                  请联系管理员在执行环境中安装
                  {version ? ' LLVM ' + version + ' 或更高版本' : '符合要求的 LLVM'}，确认可以调用
                  llvm-mca 后再重新优化。
                </>
              ) : (
                result.reason || result.conclusion
              )
            }
          />
          {(result.llvm || result.required) && (
            <details className={styles.extra}>
              <summary>环境检查详情</summary>
              <dl className={styles.facts}>
                {missingTool && result.reason && (
                  <>
                    <dt>失败原因</dt>
                    <dd>{result.reason}</dd>
                  </>
                )}
                {result.required && (
                  <>
                    <dt>工具要求</dt>
                    <dd>{result.required}</dd>
                  </>
                )}
                {result.llvm && (
                  <>
                    <dt>llvm-mca</dt>
                    <dd>{result.llvm}</dd>
                  </>
                )}
              </dl>
            </details>
          )}
        </>
      )}
      {!result.failed && result.conclusion && <p>{result.conclusion}</p>}
      {!result.failed &&
        !result.regressionFailed &&
        !result.hotspots.length &&
        !record.summary?.appliedCommit &&
        !result.conclusion && <p>本次分析未发现需要优化的热点。</p>}
      <Regression value={result.regression} />
      {(result.failed || result.regressionFailed) && diagnostic && <div>{diagnostic}</div>}
      <Hotspots items={result.hotspots} />
    </div>
  )
}
