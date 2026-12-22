import { type ReactNode, useEffect, useRef, useState } from 'react'
import { ArrowRightOutlined, SearchOutlined } from '@ant-design/icons'
import { Button, Input, Space } from 'antd'

import { searchReportSource } from '@/api/project/assessment-review'
import type { AssessmentSourceContext } from '@/types/project/assessment-review'

import styles from './AssessmentReviewBrowser.module.scss'

export default function SourceNavigation({
  data,
  disabled,
  reportId,
  getPosition,
  rangeControls,
  jump
}: {
  data: AssessmentSourceContext
  disabled: boolean
  reportId: string
  getPosition: () => number
  rangeControls?: ReactNode
  jump: (line: number) => void
}) {
  const [line, setLine] = useState('')
  const [lineError, setLineError] = useState(false)
  const [previous, setPrevious] = useState<number>()
  const [search, setSearch] = useState<{
    matches: { lineNumber: number; startColumn: number; preview: string }[]
    truncated: boolean
  }>()
  const [searching, setSearching] = useState(false)
  const [sensitive, setSensitive] = useState(false)
  const controller = useRef<AbortController>(undefined)
  const [searchError, setSearchError] = useState(false)
  const request = useRef(0)
  useEffect(
    () => () => {
      controller.current?.abort()
      request.current += 1
    },
    []
  )

  const go = (target: number) => {
    setPrevious(getPosition())
    jump(target)
  }
  const find = async (value: string) => {
    controller.current?.abort()
    const needle = value
    if (!needle.trim()) {
      request.current += 1
      setSearch(undefined)
      setSearchError(false)
      setSearching(false)
      return
    }
    const id = ++request.current
    setSearching(true)
    setSearchError(false)
    setSearch(undefined)
    controller.current = new AbortController()
    try {
      const result = await searchReportSource(
        reportId,
        data.fileKey,
        needle,
        sensitive,
        controller.current.signal
      )
      if (request.current !== id) return
      if (
        !result.available ||
        result.contentHash !== data.contentHash ||
        result.sourceRevisionId !== data.sourceRevisionId ||
        result.fileKey !== data.fileKey
      )
        throw new Error('文件版本已变化')
      setSearch(result)
    } catch {
      if (request.current === id) setSearchError(true)
    } finally {
      if (request.current === id) setSearching(false)
    }
  }
  return (
    <div className={styles.sourceNavigation} aria-label="源码导航">
      <div className={styles.sourceTools}>
        <Input.Search
          size="small"
          className={styles.sourceSearch}
          aria-label="查找文件内容"
          placeholder="查找源码"
          maxLength={256}
          disabled={disabled}
          loading={searching}
          allowClear
          enterButton={
            <Button
              aria-label="搜索源码"
              disabled={disabled}
              icon={<SearchOutlined aria-hidden />}
              loading={searching}
            />
          }
          onChange={() => {
            void find('')
          }}
          onSearch={(value) => void find(value)}
        />
        <Button
          size="small"
          title="区分大小写"
          aria-label="区分大小写"
          aria-pressed={sensitive}
          type={sensitive ? 'primary' : 'text'}
          onClick={() => {
            void find('')
            setSensitive(!sensitive)
          }}
        >
          Aa
        </Button>
        <form
          className={styles.sourceJump}
          onSubmit={(event) => {
            event.preventDefault()
            const target = Number(line.trim())
            if (
              !/^\d+$/.test(line.trim()) ||
              !Number.isSafeInteger(target) ||
              target < 1 ||
              target > (data.totalLines ?? 0)
            ) {
              setLineError(true)
              return
            }
            setLineError(false)
            go(target)
          }}
        >
          <Space.Compact size="small">
            <Input
              aria-label="目标行号"
              placeholder="行号"
              disabled={disabled}
              inputMode="numeric"
              value={line}
              aria-invalid={lineError}
              status={lineError ? 'error' : undefined}
              onChange={(event) => {
                setLine(event.target.value)
                setLineError(false)
              }}
            />
            <Button
              aria-label="跳转"
              title="跳转到指定行"
              disabled={disabled}
              htmlType="submit"
              icon={<ArrowRightOutlined aria-hidden />}
            />
          </Space.Compact>
        </form>
        {previous !== undefined ? (
          <Button
            size="small"
            type="text"
            onClick={() => {
              jump(previous)
              setPrevious(undefined)
            }}
          >
            返回原位置
          </Button>
        ) : null}
        {rangeControls}
      </div>
      {searching ? (
        <Space>
          <span role="status">正在查找整个文件</span>
          <Button type="link" size="small" onClick={() => void find('')}>
            停止查找
          </Button>
        </Space>
      ) : null}
      {lineError ? <div role="alert">请输入 1–{data.totalLines} 的行号。</div> : null}
      {searchError ? <div role="alert">文件查找失败，请重试。</div> : null}
      {search ? (
        <div className={styles.sourceSearchResults}>
          <span role="status">
            {search.truncated ? '显示前 100 处匹配' : `找到 ${search.matches.length} 处匹配`}
          </span>
          {search.matches.map((match) => (
            <Button
              key={match.lineNumber + ':' + match.startColumn}
              title={match.preview}
              size="small"
              type="link"
              onClick={() => go(match.lineNumber)}
            >
              第 {match.lineNumber} 行 · 第 {match.startColumn} 列
            </Button>
          ))}
        </div>
      ) : null}
    </div>
  )
}
