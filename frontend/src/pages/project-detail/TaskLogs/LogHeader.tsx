import { useState } from 'react'
import { Link } from 'react-router'

import type { BackendTask } from '@/api/project/shared'
import { getProjectTaskTypeText } from '@/config/project-status'
import { formatDateTime, getTaskStatusPresentation } from '@/utils/display'

import LogIcon from './LogIcon'

import styles from './index.module.scss'

export default function LogHeader({
  task,
  projectName,
  type,
  line
}: {
  task: BackendTask
  projectName?: string
  type: string
  line?: number
}) {
  const [manual, setManual] = useState('')
  const [copy, setCopy] = useState('')
  const title = getProjectTaskTypeText(task.type) + '日志'
  const status = getTaskStatusPresentation(task.status)
  const seconds = Math.floor(
    (Date.parse(task.finishedAt ?? '') - Date.parse(task.startedAt ?? '')) / 1000
  )
  async function share() {
    const link = new URL(location.href)
    link.search = ''
    link.searchParams.set('stream', type)
    if (line) link.searchParams.set('line', String(line))
    try {
      await navigator.clipboard.writeText(link.href)
      setManual('')
      setCopy('链接已复制')
    } catch {
      setManual(link.href)
      setCopy('复制失败，请手动复制链接')
    }
  }
  return (
    <>
      <title>{title + ' · ' + (projectName ?? task.projectId) + ' · RvPort'}</title>
      <header className={styles.header}>
        <h1>{title}</h1>
        <span className={styles.status} data-tone={status.color}>
          {status.color === 'success' && <LogIcon name="check" />}任务{status.label}
        </span>
        <div className={styles.identity}>
          <Link to={`/projects/${task.projectId}/workflow`} title={projectName}>
            {projectName || '项目工作流'}
          </Link>
          <span aria-hidden>/</span>
          <span title={'任务编号 ' + task.id}>
            任务 <code>{task.id.slice(0, 8)}</code>
          </span>
        </div>
        <div className={styles.meta}>
          {seconds >= 0 && (
            <span>
              <LogIcon name="clock" />
              耗时 {seconds >= 60 ? Math.floor(seconds / 60) + ' 分 ' : ''}
              {seconds % 60} 秒
            </span>
          )}
          <span>
            {task.startedAt ? '开始于' : '创建于'}{' '}
            {formatDateTime(task.startedAt ?? task.createdAt)}
          </span>
        </div>
        {manual && (
          <input
            aria-label="手动复制日志链接"
            value={manual}
            readOnly
            onFocus={(e) => e.target.select()}
          />
        )}
        {copy && <span role="status">{copy}</span>}
        <button className={styles.share} onClick={() => void share()} onBlur={() => setCopy('')}>
          <LogIcon name="link" />
          复制链接
        </button>
      </header>
    </>
  )
}
