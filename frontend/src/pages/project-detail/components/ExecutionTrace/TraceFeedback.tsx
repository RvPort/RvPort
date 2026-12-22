import { Alert, Button, Typography } from 'antd'

import type { useExecutionTrace } from './useExecutionTrace'

export default function TraceFeedback({
  stream,
  active
}: {
  stream: ReturnType<typeof useExecutionTrace>
  active: boolean
}) {
  if (stream.error)
    return (
      <Alert
        type="warning"
        title="执行日志读取失败"
        action={
          <Button size="small" onClick={stream.retry}>
            重试
          </Button>
        }
      />
    )
  const { transcript, isFetching } = stream
  if (active) return null
  const note = !transcript?.turns.length
    ? isFetching || !transcript
      ? '正在读取执行记录…'
      : '暂无可展示的执行过程，请查看日志。'
    : transcript.incomplete
      ? '部分执行记录不完整，仅展示可解析的内容。'
      : null
  return note ? (
    <Typography.Paragraph type="secondary" role="status">
      {note}
    </Typography.Paragraph>
  ) : null
}
