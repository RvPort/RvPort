import { useCallback, useState } from 'react'
export function useReviewLayout() {
  const [layout, setLayout] = useState<'three' | 'two' | 'single'>('three')
  const observeWorkspace = useCallback((element: HTMLDivElement | null) => {
    if (!element) return
    const measure = (width: number) => {
      if (width > 0) setLayout(width >= 1200 ? 'three' : width >= 720 ? 'two' : 'single')
    }
    measure(element.getBoundingClientRect().width)
    const observer = new ResizeObserver(([entry]) => measure(entry.contentRect.width))
    observer.observe(element)
    return () => observer.disconnect()
  }, [])
  const showFileTree = layout !== 'single'

  return { layout, observeWorkspace, showFileTree }
}
