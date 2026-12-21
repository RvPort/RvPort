import { createContext } from 'react'

export const MigrationReportNavigation = createContext<
  ((id: string, trigger: HTMLAnchorElement) => void) | null
>(null)
