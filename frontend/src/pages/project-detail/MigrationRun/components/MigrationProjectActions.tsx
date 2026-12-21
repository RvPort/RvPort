import { Link } from 'react-router'

import { projectAssessmentPath } from '../../projectView'

import styles from './MigrationProjectActions.module.scss'

export default function MigrationProjectActions({
  projectId,
  allowRegenerate
}: {
  projectId: string
  allowRegenerate: boolean
}) {
  if (!allowRegenerate) return null

  return (
    <nav aria-label="迁移相关操作" className={styles.actions}>
      <Link to={projectAssessmentPath(projectId, 'regenerate')}>重新生成评估</Link>
    </nav>
  )
}
