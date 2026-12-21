export const runHistoryKeys = {
  page: (url: string, filters: unknown, page: number, pageSize: number) =>
    ['project-history', url, filters, page, pageSize] as const,
  detail: (kind: string, id: string) => ['project-run', kind, id] as const
}
