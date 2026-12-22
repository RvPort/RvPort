export default function TaskLogLink({
  projectId,
  taskId,
  diagnostic = false,
  label,
  accessibleLabel,
  className
}: {
  projectId: string
  taskId: string
  diagnostic?: boolean
  label?: string
  accessibleLabel?: string
  className?: string
}) {
  return (
    <a
      className={className}
      aria-label={accessibleLabel}
      href={`/projects/${encodeURIComponent(projectId)}/tasks/${encodeURIComponent(taskId)}/logs`}
      target="_blank"
      rel="noopener noreferrer"
      title="在新标签页打开任务日志"
    >
      {label ?? (diagnostic ? '查看诊断日志' : '查看完整日志')} <span aria-hidden="true">↗</span>
    </a>
  )
}
