import { lazy, Suspense, useId, useState } from 'react'
import {
  CodeOutlined,
  CommentOutlined,
  EditOutlined,
  FileTextOutlined,
  FormOutlined,
  RightOutlined,
  ToolOutlined
} from '@ant-design/icons'

import LogCodeBlock from '@/components/LogCodeBlock'
import { isMarkdownFile } from '@/components/LogCodeBlock/markdownFile'

import { ShellBlock } from '../../StageDrawer/components/ExecutionHistory'
import { summarizeTaskActivity } from '../../taskActivity'
import type { MigrationAction, MigrationTool, MigrationTurn } from './migrationActivity'

import executionStyles from '../../StageDrawer/components/StageExecution.module.scss'
import styles from './MigrationTurns.module.scss'

const MarkdownFileView = lazy(() => import('@/components/LogCodeBlock/MarkdownFileView'))

function ReadOutput({ tool }: { tool: MigrationTool }) {
  if (!tool.output || tool.failed) {
    return (
      <pre className={executionStyles.shellBlock} aria-label="工具输出">
        {tool.output || (tool.done ? '无输出' : '暂无输出')}
      </pre>
    )
  }
  if (isMarkdownFile(tool.target)) {
    return (
      <Suspense
        fallback={
          <pre className={executionStyles.shellBlock} aria-label="工具输出">
            {tool.output}
          </pre>
        }
      >
        <MarkdownFileView file={tool.target} text={tool.output} />
      </Suspense>
    )
  }
  return (
    <LogCodeBlock
      className={executionStyles.shellBlock}
      label="工具输出"
      file={tool.target}
      text={tool.output}
    />
  )
}

function ToolResult({ tool }: { tool: MigrationTool }) {
  if (tool.name === 'bash') {
    return (
      <ShellBlock
        highlightCommand
        detail={{
          kind: 'command',
          command: tool.target,
          output: tool.output || undefined,
          failed: tool.failed,
          exitCode: tool.exitCode
        }}
      />
    )
  }
  if (tool.name === 'read') {
    return (
      <>
        <ReadOutput tool={tool} />
        <details className={styles.arguments}>
          <summary>读取参数</summary>
          <LogCodeBlock
            className={executionStyles.shellBlock}
            label="工具参数"
            language="json"
            text={JSON.stringify(tool.args, null, 2)}
          />
        </details>
      </>
    )
  }
  return (
    <>
      <div className={executionStyles.shellBlock}>
        {tool.patch && <LogCodeBlock label="代码差异" language="diff" text={tool.patch} />}
        <pre aria-label="工具输出">{tool.output || (tool.done ? '无输出' : '暂无输出')}</pre>
      </div>
      <details className={styles.arguments}>
        <summary>工具参数</summary>
        <pre className={executionStyles.shellBlock} aria-label="工具参数">
          {JSON.stringify(tool.args, null, 2)}
        </pre>
      </details>
    </>
  )
}

const tools: Record<string, { label: string; completed: string; icon: typeof CodeOutlined }> = {
  bash: { label: '执行命令', completed: '运行了命令', icon: CodeOutlined },
  read: { label: '读取文件', completed: '已读取文件', icon: FileTextOutlined },
  edit: { label: '编辑文件', completed: '已编辑文件', icon: EditOutlined },
  write: { label: '写入文件', completed: '已写入文件', icon: EditOutlined }
}

function actionLabel(action: MigrationAction) {
  if (action.kind === 'message') return action.role === 'user' ? '任务输入' : '模型说明'
  return tools[action.name]?.label || action.name || '工具调用'
}

function ActionRow({ action, active }: { action: MigrationAction; active: boolean }) {
  const [open, setOpen] = useState(false)
  const id = useId()
  const tool = action.kind === 'tool' ? action : undefined
  const label = actionLabel(action)
  const Icon =
    action.kind === 'tool'
      ? (tools[action.name]?.icon ?? ToolOutlined)
      : action.role === 'user'
        ? FormOutlined
        : CommentOutlined
  const summary =
    action.kind === 'tool' ? action.target : action.role === 'assistant' ? action.text : ''
  const status =
    tool && (tool.failed ? '失败' : tool.done ? undefined : active ? '执行中' : '未收到结果')
  return (
    <div className={styles.action}>
      <button type="button" aria-expanded={open} aria-controls={id} onClick={() => setOpen(!open)}>
        <Icon className={styles.kindIcon} aria-hidden />
        <span className={styles.actionText}>
          <span>{label}</span>
          {summary && (
            <span className={styles.summary} title={summary}>
              {summary}
            </span>
          )}
        </span>
        <span className={styles.rowEnd}>
          {status && <small data-failed={tool?.failed}>{status}</small>}
          <RightOutlined className={styles.disclosure} aria-hidden />
        </span>
        {tool?.failed && (
          <span className={styles.failure}>
            {summarizeTaskActivity(tool.output) ||
              (tool.exitCode !== undefined ? `退出码 ${tool.exitCode}` : '工具报告执行失败')}
          </span>
        )}
      </button>
      <div id={id} hidden={!open} className={styles.detail}>
        {open &&
          (action.kind === 'message' ? (
            <pre className={executionStyles.shellBlock}>{action.text}</pre>
          ) : (
            <ToolResult tool={action} />
          ))}
      </div>
    </div>
  )
}

function activityTitle(turn: MigrationTurn, running: boolean) {
  const calls = turn.actions.filter((action) => action.kind === 'tool')
  if (!calls.length) {
    const messages = [...new Set(turn.actions.map(actionLabel))]
    return messages.join('、') || (turn.ended ? '无活动' : '暂无活动')
  }
  const names = [...new Set(calls.map((call) => call.name))]
  const labels = names.map((name) => tools[name]?.label || name || '工具调用')
  if (running) {
    if (names.length > 1) return '正在' + labels.join('、')
    const current = calls.findLast((call) => !call.done)
    if (current) {
      const target = current.name === 'bash' ? current.target : current.target.split(/[\\/]/).pop()
      return ['正在' + labels[0], target].filter(Boolean).join(' ')
    }
  }
  const completed = new Set(
    calls.filter((call) => call.done && !call.failed).map((call) => call.name)
  )
  return names
    .map((name, index) => (completed.has(name) && tools[name]?.completed) || labels[index])
    .join('、')
}

function Turn({ turn, active }: { turn: MigrationTurn; active: boolean }) {
  const [open, setOpen] = useState(true)
  const id = useId()
  const title = activityTitle(turn, active)
  const failures = turn.actions.filter((action) => action.kind === 'tool' && action.failed).length
  return (
    <section className={styles.turn}>
      <button
        className={executionStyles.historyToggle}
        type="button"
        aria-expanded={open}
        aria-controls={id}
        onClick={() => setOpen(!open)}
      >
        <RightOutlined className={executionStyles.chevron} aria-hidden />
        <strong className={styles.turnTitle} data-active={active || undefined} title={title}>
          {title}
        </strong>
        {failures > 0 && <small data-failed="true">{failures} 项工具失败</small>}
      </button>
      <div
        id={id}
        hidden={!open}
        className={`${executionStyles.historyBody} ${executionStyles.timeline}`}
      >
        {turn.actions.map((action) => (
          <ActionRow key={action.id} action={action} active={active} />
        ))}
      </div>
    </section>
  )
}

export default function MigrationTurns({
  turns,
  active
}: {
  turns: MigrationTurn[]
  active: boolean
}) {
  return (
    <div className={styles.turns} role="log" aria-label="执行过程">
      {turns.map((turn, index) => (
        <Turn
          key={turn.id}
          turn={turn}
          active={active && !turn.ended && index === turns.length - 1}
        />
      ))}
    </div>
  )
}
