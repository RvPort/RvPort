import { useContext } from 'react'

import { reviewPath, StageReviewContext } from './stageReview'

import styles from './StageConclusions.module.scss'

export default function StageFile({ file }: { file: string }) {
  const review = useContext(StageReviewContext)
  const path = review && reviewPath(file, review.files)
  return (
    <div className={styles.actions}>
      <code>{file}</code>
      {review && path && (
        <button
          type="button"
          aria-label={'审阅 ' + file}
          onClick={(e) => review.open(e.currentTarget, path)}
        >
          审阅
        </button>
      )}
    </div>
  )
}
