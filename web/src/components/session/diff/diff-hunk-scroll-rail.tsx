import { type RefObject, useLayoutEffect, useRef, useState } from 'react'

import { cn } from '@/lib/utils'

const SCROLLER_SELECTOR = '.diff-table-scroll-container'
const SYNC_THRESHOLD_PX = 1

interface DiffHunkScrollRailProps {
  index: number
  wrapperRef: RefObject<HTMLDivElement | null>
}

export function DiffHunkScrollRail({ index, wrapperRef }: DiffHunkScrollRailProps) {
  const railRef = useRef<HTMLDivElement>(null)
  const [scrollWidth, setScrollWidth] = useState(0)
  const [hasOverflow, setHasOverflow] = useState(false)

  useLayoutEffect(() => {
    const scroller = findScroller(wrapperRef.current)
    if (!scroller) {
      setScrollWidth(0)
      setHasOverflow(false)
      return undefined
    }

    const measure = () => {
      setScrollWidth(scroller.scrollWidth)
      setHasOverflow(scroller.scrollWidth > scroller.clientWidth)
    }

    measure()

    const observer = new ResizeObserver(measure)
    observer.observe(scroller)
    const content = scroller.firstElementChild
    if (content) {
      observer.observe(content)
    }

    const handleScrollerScroll = () => {
      const rail = railRef.current
      if (rail) applyScrollLeft(rail, scroller)
    }

    scroller.addEventListener('scroll', measure, { passive: true })
    scroller.addEventListener('scroll', handleScrollerScroll, { passive: true })

    return () => {
      observer.disconnect()
      scroller.removeEventListener('scroll', measure)
      scroller.removeEventListener('scroll', handleScrollerScroll)
    }
  }, [wrapperRef])

  const handleRailScroll = () => {
    const rail = railRef.current
    const scroller = findScroller(wrapperRef.current)
    if (rail && scroller) applyScrollLeft(scroller, rail)
  }

  if (!hasOverflow) {
    return null
  }

  return (
    <div
      aria-label={`Horizontal scroll for hunk ${index + 1}`}
      className={cn(
        'diff-hunk-scroll-rail sticky bottom-0 z-10 min-h-2 overflow-x-auto',
        'focus-visible:ring-ring focus-visible:ring-2 focus-visible:outline-none',
      )}
      data-testid={`diff-hunk-scroll-rail-${index}`}
      onScroll={handleRailScroll}
      ref={railRef}
      role="group"
      tabIndex={0}
    >
      <div aria-hidden="true" style={{ height: '1px', width: scrollWidth }} />
    </div>
  )
}

function applyScrollLeft(target: HTMLElement, source: HTMLElement) {
  if (Math.abs(source.scrollLeft - target.scrollLeft) <= SYNC_THRESHOLD_PX) return
  target.scrollLeft = source.scrollLeft
}

function findScroller(wrapper: HTMLElement | null): HTMLElement | null {
  return wrapper?.querySelector<HTMLElement>(SCROLLER_SELECTOR) ?? null
}
