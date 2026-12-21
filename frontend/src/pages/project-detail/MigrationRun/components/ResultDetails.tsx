import { type ReactNode, useId, useState } from 'react'
import { RightOutlined } from '@ant-design/icons'

import styles from './StageConclusions.module.scss'

type Item = { key: string; title: ReactNode; detail: ReactNode; failed?: boolean }

export function ResultGroup({
  title,
  count,
  defaultOpen,
  actions,
  children
}: {
  title: string
  count: number
  defaultOpen?: boolean
  actions?: ReactNode
  children: ReactNode
}) {
  const [expanded, setExpanded] = useState(defaultOpen ?? true)
  const id = useId()
  const collapsible = defaultOpen !== undefined
  return (
    <section className={styles.list} aria-label={title}>
      <div className={styles.heading}>
        {collapsible ? (
          <button
            type="button"
            className={styles.groupToggle}
            aria-controls={id}
            aria-expanded={expanded}
            onClick={() => setExpanded(!expanded)}
          >
            <RightOutlined aria-hidden />
            <span>
              {title}
              <span className={styles.muted}>（{count}）</span>
            </span>
          </button>
        ) : (
          <strong>
            {title} <span>{count}</span>
          </strong>
        )}
        {expanded && actions}
      </div>
      <div id={id} hidden={!expanded} className={collapsible ? styles.groupBody : undefined}>
        {children}
      </div>
    </section>
  )
}

export default function ResultDetails({
  title,
  items,
  collapsible = false
}: {
  title: string
  items: Item[]
  collapsible?: boolean
}) {
  const [expanded, setExpanded] = useState<Record<string, boolean>>({})
  const open = (item: Item) =>
    Object.hasOwn(expanded, item.key) ? expanded[item.key] : items.length === 1 || !!item.failed
  const allOpen = items.every(open)
  const toggleAll = (value: boolean) =>
    setExpanded(Object.fromEntries(items.map((item) => [item.key, value])))
  if (!items.length) return null
  return (
    <ResultGroup
      title={title}
      count={items.length}
      defaultOpen={collapsible ? true : undefined}
      actions={
        items.length > 1 && (
          <div className={styles.actions}>
            <button type="button" disabled={allOpen} onClick={() => toggleAll(true)}>
              全部展开
            </button>
            <button type="button" disabled={!items.some(open)} onClick={() => toggleAll(false)}>
              全部收起
            </button>
          </div>
        )
      }
    >
      {[...items]
        .sort((a, b) => Number(!!b.failed) - Number(!!a.failed))
        .map((item) => (
          <div className={styles.row} key={item.key}>
            <button
              className={styles.toggle}
              type="button"
              aria-expanded={open(item)}
              onClick={() => setExpanded({ ...expanded, [item.key]: !open(item) })}
            >
              <RightOutlined aria-hidden />
              {item.title}
            </button>
            {open(item) && <div className={styles.detail}>{item.detail}</div>}
          </div>
        ))}
    </ResultGroup>
  )
}
