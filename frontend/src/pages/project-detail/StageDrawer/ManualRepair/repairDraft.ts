import { readCommitText } from '@/api/project/source-workspace'
import type { SourceCommitFile, SourceEdit } from '@/types/project/source-workspace'
export type DraftFile = {
  path: string
  hash?: string
  original: string
  text: string
  ending?: string
  deleted?: boolean
}
export function operationsFor(files: DraftFile[]): SourceEdit[] {
  const paths = new Set<string>()
  let total = 0
  const edits: SourceEdit[] = []
  for (const file of files) {
    const { path, text, hash, deleted } = file
    if (hash && !deleted && text === file.original) continue
    if (
      !path.trim() ||
      path.includes('\\') ||
      path.split('/').some((p) => !p || p === '.' || p === '..' || p.toLowerCase() === '.git') ||
      paths.has(path)
    )
      throw new Error('请检查相对路径，文件路径不能重复。')
    paths.add(path)
    if (deleted) {
      if (hash)
        edits.push({ path, action: 'DELETE', expectedAbsent: false, expectedContentHash: hash })
      continue
    }
    const content = text.replace(/\r\n?|\n/g, file.ending ?? '\n')
    const size = new TextEncoder().encode(content).length
    total += size
    if (content.includes('\0') || size > 2 * 1024 * 1024 || total > 8 * 1024 * 1024)
      throw new Error('仅支持文本文件，单文件不超过 2 MB，合计不超过 8 MB。')
    edits.push({
      path,
      action: 'UPSERT',
      expectedAbsent: !hash,
      expectedContentHash: hash,
      content
    })
  }
  if (edits.length > 100) throw new Error('一次最多提交 100 个文件。')
  return edits
}
export async function readDraft(
  projectId: string,
  commit: string,
  file: SourceCommitFile,
  signal: AbortSignal
): Promise<DraftFile> {
  const lines: string[] = []
  let hash: string | undefined
  for (;;) {
    const page = await readCommitText(projectId, commit, file.fileKey, lines.length + 1, signal)
    if (
      !page.contextAvailable ||
      page.path !== file.path ||
      page.commit !== commit ||
      page.fileKey !== file.fileKey ||
      !page.contentHash ||
      (hash && hash !== page.contentHash) ||
      (!page.lines.length && page.hasMore)
    )
      throw new Error('该文件不可在线编辑或版本已变化。')
    hash = page.contentHash
    for (const line of page.lines) {
      if (line.lineNumber !== lines.length + 1) throw new Error('文件内容不完整。')
      lines.push(line.text)
    }
    if (!page.hasMore) {
      if (lines.length !== page.totalLines) throw new Error('文件内容不完整。')
      break
    }
  }
  if (!crypto.subtle) throw new Error('校验源码需要 HTTPS 或 localhost。')
  for (const ending of ['\n', '\r\n', '\r']) {
    const bytes = new TextEncoder().encode(lines.join(ending))
    const digest = await crypto.subtle.digest('SHA-256', bytes)
    if (
      Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('') === hash
    ) {
      const text = lines.join('\n')
      return { path: file.path, hash, text, original: text, ending }
    }
  }
  throw new Error('无法无损还原该文件，请检查混合换行或文件版本。')
}
