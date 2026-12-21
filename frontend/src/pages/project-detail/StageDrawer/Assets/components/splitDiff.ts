import type { SourceDiffLine as Line } from '@/types/project/source-workspace'

type Row = { hunk: number; before?: Line; after?: Line }

// 连续增删按各自行号顺序配对。上下文行与变更块边界不参与配对。
export function splitDiff(lines: Line[]) {
  const rows: Row[] = []
  let index = 0
  while (index < lines.length) {
    const first = lines[index]
    const { hunk } = first
    if (first.kind === 'CONTEXT') {
      rows.push({ hunk, before: first, after: first })
      index++
      continue
    }
    const before: Line[] = []
    const after: Line[] = []
    while (index < lines.length && lines[index].hunk === hunk && lines[index].kind !== 'CONTEXT') {
      const line = lines[index++]
      if (line.kind === 'DELETED') before.push(line)
      else after.push(line)
    }
    for (let i = 0; i < Math.max(before.length, after.length); i++)
      rows.push({ hunk, before: before[i], after: after[i] })
  }
  return rows
}
