import { useState } from 'react'
import { FileOutlined, FolderOutlined } from '@ant-design/icons'
import { useQuery } from '@tanstack/react-query'
import { Button, Flex, Input, Pagination, Spin } from 'antd'

import { listSourceCommitFiles } from '@/api/project/source-workspace'
import type { SourceCommitFile } from '@/types/project/source-workspace'

import { sourceWorkspaceQueryKeys as keys } from '../sourceWorkspaceQueryKeys'
import { Retry } from './RunHistory'

import styles from './CommitDirectory.module.scss'

export default function CommitDirectory({
  projectId,
  commit,
  onSelect
}: {
  projectId: string
  commit: string
  onSelect: (entry: SourceCommitFile) => void
}) {
  const [trail, setTrail] = useState<SourceCommitFile[]>([])
  const [keyword, setKeyword] = useState('')
  const [page, setPage] = useState(1)
  const folder = trail.at(-1)
  const parent = keyword ? undefined : folder?.fileKey
  const q = useQuery({
    queryKey: [...keys.history(projectId), 'files', commit, parent, keyword, page],
    queryFn: ({ signal }) =>
      listSourceCommitFiles(projectId, commit, parent, keyword, page, signal),
    retry: false
  })
  return (
    <Flex vertical gap={6} className={styles.directory}>
      <Input.Search
        aria-label="搜索完整源码"
        placeholder="搜索文件名或路径"
        size="small"
        maxLength={500}
        allowClear
        value={keyword}
        onChange={(e) => {
          setPage(1)
          setKeyword(e.target.value)
        }}
      />
      {folder && !keyword && (
        <Button
          type="text"
          size="small"
          onClick={() => {
            setPage(1)
            setTrail(trail.slice(0, -1))
          }}
        >
          ↑ {folder.path}
        </Button>
      )}
      {q.isError ? (
        <Retry retry={q.refetch} />
      ) : !q.data ? (
        <Spin />
      ) : !q.data.total ? (
        '未找到文件'
      ) : (
        q.data.items.map((row) => {
          const folder = row.kind === 'DIRECTORY'
          return (
            <button
              key={row.fileKey}
              type="button"
              disabled={!folder && Boolean(row.mode && !['100644', '100755'].includes(row.mode))}
              onClick={() => {
                if (!folder) return onSelect(row)
                setTrail(keyword ? [row] : [...trail, row])
                setKeyword('')
                setPage(1)
              }}
            >
              {folder ? <FolderOutlined /> : <FileOutlined />} {keyword ? row.path : row.name}
            </button>
          )
        })
      )}
      {q.data && q.data.total > 100 && (
        <Pagination
          simple
          size="small"
          current={page}
          pageSize={100}
          total={q.data.total}
          onChange={setPage}
          showSizeChanger={false}
        />
      )}
    </Flex>
  )
}
