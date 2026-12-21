import { type RefObject, useLayoutEffect, useRef, useState } from 'react'

const bottomTolerance = 8

export function activityScrollParent(activity: HTMLElement) {
  let parent = activity.parentElement
  while (parent && !/^(auto|scroll)$/.test(getComputedStyle(parent).overflowY)) {
    parent = parent.parentElement
  }
  return parent
}

function latestPosition(viewport: HTMLElement, activity?: HTMLElement | null) {
  const end = Math.max(0, viewport.scrollHeight - viewport.clientHeight)
  if (!activity || activity === viewport) return end
  // A previous assessment can sit below the live transcript in the same drawer.
  const padding = Number.parseFloat(getComputedStyle(viewport).paddingBottom) || 0
  const activityEnd =
    viewport.scrollTop +
    activity.getBoundingClientRect().bottom -
    viewport.getBoundingClientRect().top -
    viewport.clientTop -
    viewport.clientHeight +
    padding
  return Math.min(end, Math.max(0, activityEnd))
}

export function useActivityFollow(
  activityRef: RefObject<HTMLElement | null>,
  revision: string,
  {
    reviewing = false,
    scrollParent = false,
    enabled = true,
    taskKey = '',
    autoFollow = true,
    endRef
  }: {
    reviewing?: boolean
    scrollParent?: boolean
    enabled?: boolean
    taskKey?: string
    autoFollow?: boolean
    endRef?: RefObject<HTMLElement | null>
  } = {}
) {
  const viewportRef = useRef<HTMLElement | null>(null)
  const follow = useRef(true)
  const lastRevision = useRef<string | undefined>(undefined)
  const [position, setPosition] = useState<'latest' | 'earlier' | 'unread'>('latest')

  useLayoutEffect(() => {
    if (!enabled || !activityRef.current) return
    const activity = activityRef.current
    const viewport = (scrollParent && activityScrollParent(activity)) || activity
    viewportRef.current = viewport
    follow.current = true
    lastRevision.current = undefined

    const syncPosition = () => {
      const end = latestPosition(
        viewport,
        endRef?.current ?? (scrollParent ? activityRef.current : null)
      )
      const atBottom = Math.abs(end - viewport.scrollTop) <= bottomTolerance
      follow.current = atBottom
      setPosition((previous) =>
        end - viewport.scrollTop <= bottomTolerance
          ? 'latest'
          : previous === 'unread'
            ? previous
            : 'earlier'
      )
    }
    const sizes = new ResizeObserver(syncPosition)
    sizes.observe(viewport)
    if (activityRef.current) {
      sizes.observe(activityRef.current)
      for (const child of activityRef.current.children) sizes.observe(child)
    }
    viewport.addEventListener('scroll', syncPosition, { passive: true })
    return () => {
      sizes.disconnect()
      viewport.removeEventListener('scroll', syncPosition)
      viewportRef.current = null
    }
  }, [activityRef, enabled, endRef, reviewing, scrollParent, taskKey])

  useLayoutEffect(() => {
    const update = () => {
      const viewport = viewportRef.current
      if (!viewport) return

      const changed = lastRevision.current !== revision
      lastRevision.current = revision
      const end = latestPosition(
        viewport,
        endRef?.current ?? (scrollParent ? activityRef.current : null)
      )
      if (
        autoFollow &&
        changed &&
        follow.current &&
        viewport.scrollHeight > viewport.clientHeight
      ) {
        viewport.scrollTop = end
      }

      const atBottom = Math.abs(end - viewport.scrollTop) <= bottomTolerance
      follow.current = atBottom
      setPosition((previous) =>
        end - viewport.scrollTop <= bottomTolerance
          ? 'latest'
          : changed || previous === 'unread'
            ? 'unread'
            : 'earlier'
      )
    }
    // 审阅区的历史日志可能晚于面板到达，在尺寸观察回调前跟到新末尾。
    if (reviewing) {
      update()
      return
    }
    const frame = requestAnimationFrame(update)
    return () => cancelAnimationFrame(frame)
  }, [activityRef, autoFollow, enabled, endRef, revision, reviewing, scrollParent, taskKey])

  const jumpToLatest = () => {
    const viewport = viewportRef.current
    if (!viewport) return

    viewport.scrollTop = latestPosition(
      viewport,
      endRef?.current ?? (scrollParent ? activityRef.current : null)
    )
    viewport.focus({ preventScroll: true })
    follow.current = true
    setPosition('latest')
  }

  return { position, jumpToLatest }
}
