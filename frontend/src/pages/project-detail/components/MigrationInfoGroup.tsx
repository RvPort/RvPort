import { type ReactNode, type Ref, useId, useState } from 'react'

import styles from './MigrationFlowSteps.module.scss'

export default function MigrationInfoGroup({
  title,
  defaultOpen = true,
  toggleRef,
  children
}: {
  title: string
  defaultOpen?: boolean
  toggleRef?: Ref<HTMLButtonElement>
  children: ReactNode
}) {
  const id = useId()
  const [open, setOpen] = useState(defaultOpen)
  return (
    <section aria-label={title}>
      <h3>
        <button
          type="button"
          ref={toggleRef}
          className={styles.toggle}
          aria-expanded={open}
          aria-controls={id}
          onClick={() => setOpen(!open)}
        >
          {title}
        </button>
      </h3>
      <div id={id} hidden={!open}>
        {children}
      </div>
    </section>
  )
}
