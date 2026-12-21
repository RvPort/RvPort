import { screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'

import { renderWithQueryClient } from '@/test/test-utils'

import AiMigrationFlow from './AiMigrationFlow'

vi.mock('../AiMigration', () => ({
  default: ({ projectId, history }: { projectId: string; history?: boolean }) => (
    <p>
      {history ? '运行历史' : '当前迁移'} {projectId}
    </p>
  )
}))
const props = {
  projectId: 'project-1',
  visible: true,
  onOpenRun: vi.fn()
}

it('keeps the run as the single workflow owner instead of mounting a second verification panel', () => {
  renderWithQueryClient(<AiMigrationFlow {...props} />)
  expect(screen.getByText('当前迁移 project-1')).toBeVisible()
  expect(screen.queryByRole('region', { name: 'AI 构建验证' })).not.toBeInTheDocument()
})
it('keeps history separate and changes the project identity', () => {
  const view = renderWithQueryClient(<AiMigrationFlow {...props} history />)
  expect(screen.getByText('运行历史 project-1')).toBeVisible()
  view.rerender(<AiMigrationFlow {...props} projectId="project-2" />)
  expect(screen.queryByText('运行历史 project-1')).not.toBeInTheDocument()
  expect(screen.getByText('当前迁移 project-2')).toBeVisible()
})
