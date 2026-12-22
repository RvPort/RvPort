import { useTaskLogStream } from '../../StageDrawer/hooks/useTaskLogStream'
import { isTerminalTaskLogStatus } from '../../StageDrawer/utils/taskLogStream'
import { createMigrationActivityReader } from './migrationActivity'
import { readMigrationTaskSnapshot } from './migrationSnapshot'

export function useExecutionTrace({
  taskId,
  status,
  enabled,
  onCompleted
}: {
  taskId?: string
  status?: string | null
  enabled: boolean
  onCompleted?: () => void
}) {
  return useTaskLogStream({
    enabled: enabled && Boolean(taskId),
    terminal: isTerminalTaskLogStatus(status ?? undefined),
    createReader: createMigrationActivityReader,
    readTerminalSnapshot: readMigrationTaskSnapshot,
    taskId,
    onCompleted
  })
}
