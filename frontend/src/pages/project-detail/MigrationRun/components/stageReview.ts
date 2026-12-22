import { createContext } from 'react'

import { normalizeMigrationPath, type PatchLine } from '../patch'

export const StageReviewContext = createContext<
  | {
      files: Map<string, PatchLine[]>
      open: (button: HTMLElement, path: string) => void
    }
  | undefined
>(undefined)

export function reviewPath(file: string, files: Map<string, PatchLine[]>) {
  const path = normalizeMigrationPath(file)
  if (files.has(path)) return path
  const relative = path.replace(/^source\//, '')
  if (files.has(relative)) return relative
}
