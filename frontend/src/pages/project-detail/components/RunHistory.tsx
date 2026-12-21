import { type ReactNode, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Button, Flex, Modal, Pagination, Popconfirm, Spin } from 'antd'

import { cancelRun, historySize } from '@/api/project/run-history'
import { useSessionMutation } from '@/hooks/useSessionMutation'
import type { PageResponse } from '@/types'

import { runHistoryKeys } from '../runHistoryKeys'
import { inProgress } from '../utils/runStatus'

import styles from './RunHistory.module.scss'

export function HistoryButton({
  title,
  children,
  label = title
}: {
  title: string
  label?: ReactNode
  children: ReactNode
}) {
  const [open, setOpen] = useState(false)
  return (
    <>
      <Button size="small" type="link" onClick={() => setOpen(true)}>
        {label}
      </Button>
      <Modal title={title} open={open} width={780} footer={null} onCancel={() => setOpen(false)}>
        {open && <div className={styles.body}>{children}</div>}
      </Modal>
    </>
  )
}
export function Retry({ retry }: { retry: () => unknown }) {
  return (
    <div role="alert">
      读取失败，
      <Button type="link" onClick={() => void retry()}>
        重新读取
      </Button>
    </div>
  )
}
interface Props<T> {
  source: {
    url: string
    filters?: unknown
    pageSize?: number
    read: (page: number, signal: AbortSignal) => Promise<PageResponse<T>>
  }
  children: (item: T, next?: T) => ReactNode
  live?: boolean
  empty?: string
}
export function RunHistory<T extends { id: string; status?: string }>(props: Props<T>) {
  return (
    <HistoryList {...props}>
      {(items) =>
        items.map((row, i) => (
          <div className={styles.item} key={row.id}>
            {props.children(row, items[i + 1])}
          </div>
        ))
      }
    </HistoryList>
  )
}

type ListProps<T> = Omit<Props<T>, 'children'> & { children: (items: T[]) => ReactNode }

export function HistoryList<T extends { id: string; status?: string }>(props: ListProps<T>) {
  const { url, filters, pageSize } = props.source
  return <HistoryPage key={JSON.stringify([url, filters, pageSize])} {...props} />
}
function HistoryPage<T extends { id: string; status?: string }>({
  source,
  children,
  live,
  empty = '暂无记录'
}: ListProps<T>) {
  const pageSize = source.pageSize ?? historySize
  const [page, setPage] = useState(1)
  const query = useQuery({
    queryKey: runHistoryKeys.page(source.url, source.filters, page, pageSize),
    queryFn: ({ signal }) => source.read(page, signal),
    refetchOnMount: 'always',
    refetchInterval: (q) =>
      live || q.state.data?.items.some((item) => inProgress(item.status ?? '')) ? 4000 : false
  })
  if (query.isError) return <Retry retry={query.refetch} />
  if (!query.data) return <Spin />
  const { items, total } = query.data
  return (
    <Flex vertical gap={12}>
      {!items.length && <span>{empty}</span>}
      {items.length > 0 && children(items)}
      {(total > pageSize || page > 1) && (
        <Pagination
          size="small"
          current={page}
          pageSize={pageSize}
          total={total}
          onChange={setPage}
          showSizeChanger={false}
        />
      )}
    </Flex>
  )
}
export function CancelRun({
  kind,
  id,
  refresh
}: {
  kind: 'test-comparisons' | 'source-deployments'
  id: string
  refresh: () => void
}) {
  const mutation = useSessionMutation({
    sessionKey: kind + id,
    active: true,
    mutationFn: () => cancelRun(kind, id),
    onSettled: refresh
  })
  const label = kind === 'test-comparisons' ? '取消比对' : '取消部署'
  return (
    <Popconfirm title={'确认' + label + '？'} onConfirm={() => mutation.mutateAsync(undefined)}>
      <Button size="small" type="link" danger loading={mutation.isPending}>
        {label}
      </Button>
    </Popconfirm>
  )
}
