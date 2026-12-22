import {
  DownOutlined,
  FileOutlined,
  FolderOpenOutlined,
  FolderOutlined,
  RightOutlined
} from '@ant-design/icons'
import { Input } from 'antd'
import type { ReactNode } from 'react'

import styles from './index.module.scss'

export default function SourceDirectory({
  heading,
  label = '源码目录树',
  hint,
  compact = false,
  search,
  actions,
  children
}: {
  heading: string
  label?: string
  hint?: string
  compact?: boolean
  search?: { value: string; onChange: (value: string) => void; onSearch: (value: string) => void }
  actions?: ReactNode
  children: ReactNode
}) {
  return (
    <nav data-compact={compact || undefined} className={styles.directory} aria-label={label}>
      <header className={styles.heading}>
        <strong>{heading}</strong>
        {hint ? <small>{hint}</small> : null}
      </header>
      {search ? (
        <div className={styles.search}>
          <Input.Search
            allowClear
            size={compact ? 'small' : undefined}
            aria-label="搜索源码文件"
            placeholder="搜索文件名或路径"
            value={search.value}
            onChange={(event) => search.onChange(event.target.value)}
            onSearch={search.onSearch}
          />
        </div>
      ) : null}
      {actions ? <div className={styles.actions}>{actions}</div> : null}
      <div className={styles.scroll} tabIndex={0} aria-label="源码目录内容">
        {children}
      </div>
    </nav>
  )
}

export function SourceDirectoryList({ children }: { children: ReactNode }) {
  return <ul className={styles.nodes}>{children}</ul>
}

export function SourceDirectoryRow({
  path,
  label,
  accessibleLabel,
  expanded,
  current,
  trailing,
  reviewState,
  onClick,
  children
}: {
  path: string
  label: string
  accessibleLabel?: string
  expanded?: boolean
  current?: boolean
  trailing?: ReactNode
  reviewState?: string
  onClick: () => void
  children?: ReactNode
}) {
  const directory = expanded !== undefined
  const Icon = directory ? (expanded ? FolderOpenOutlined : FolderOutlined) : FileOutlined
  const Toggle = expanded ? DownOutlined : RightOutlined
  return (
    <li>
      <button
        type="button"
        title={path}
        className={styles.row}
        aria-expanded={expanded}
        aria-label={accessibleLabel}
        aria-current={current ? 'true' : undefined}
        data-review-state={reviewState}
        onKeyDown={(event) => {
          const button = event.currentTarget
          const rows = Array.from(
            button.closest('nav')?.querySelectorAll<HTMLButtonElement>('button.' + styles.row) ?? []
          )
          const index = rows.indexOf(button)
          if (index < 0) return
          switch (event.key) {
            case 'ArrowUp':
              rows[index - 1]?.focus()
              break
            case 'ArrowDown':
              rows[index + 1]?.focus()
              break
            case 'Home':
              rows[0]?.focus()
              break
            case 'End':
              rows.at(-1)?.focus()
              break
            case 'ArrowRight':
              if (directory && !expanded) onClick()
              else if (expanded) rows[index + 1]?.focus()
              break
            case 'ArrowLeft':
              if (expanded) onClick()
              else
                button.closest('li')?.parentElement?.closest('li')?.querySelector('button')?.focus()
              break
            default:
              return
          }
          event.preventDefault()
        }}
        onClick={onClick}
      >
        <span className={styles.toggle} aria-hidden>
          {directory ? <Toggle /> : null}
        </span>
        <Icon aria-hidden />
        <span className={styles.name}>{label}</span>
        {trailing ? <span className={styles.trailing}>{trailing}</span> : null}
      </button>
      {expanded && children ? <div className={styles.children}>{children}</div> : null}
    </li>
  )
}
