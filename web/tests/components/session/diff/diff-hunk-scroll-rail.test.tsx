import { render, screen } from '@testing-library/react'
import { createRef, type RefObject } from 'react'
import { afterEach, describe, expect, it, vi } from 'vitest'

import { DiffHunkScrollRail } from '@/components/session/diff/diff-hunk-scroll-rail'

function buildWrapper(scrollWidth: number, clientWidth: number) {
  const wrapper = document.createElement('div')
  const scroller = document.createElement('div')
  scroller.className = 'diff-table-scroll-container'
  scroller.appendChild(document.createElement('div'))
  wrapper.appendChild(scroller)
  stubLayout(scroller, scrollWidth, clientWidth)
  return { scroller, wrapper }
}

function stubLayout(element: HTMLElement, scrollWidth: number, clientWidth: number) {
  Object.defineProperty(element, 'scrollWidth', { configurable: true, value: scrollWidth })
  Object.defineProperty(element, 'clientWidth', { configurable: true, value: clientWidth })
}

describe('DiffHunkScrollRail', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('renders no rail when the scroller has no horizontal overflow', () => {
    const { wrapper } = buildWrapper(0, 0)
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>

    render(<DiffHunkScrollRail index={0} wrapperRef={wrapperRef} />)

    expect(screen.queryByTestId('diff-hunk-scroll-rail-0')).not.toBeInTheDocument()
  })

  it('renders no rail when the scroller is missing and does not throw', () => {
    const wrapper = document.createElement('div')
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>

    expect(() => render(<DiffHunkScrollRail index={3} wrapperRef={wrapperRef} />)).not.toThrow()

    expect(screen.queryByTestId('diff-hunk-scroll-rail-3')).not.toBeInTheDocument()
  })

  it('mirrors the scroller width and exposes an accessible group when the hunk overflows', () => {
    const { wrapper } = buildWrapper(1200, 400)
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>

    render(<DiffHunkScrollRail index={1} wrapperRef={wrapperRef} />)

    const rail = screen.getByRole('group', { name: 'Horizontal scroll for hunk 2' })
    expect(rail).toBeInTheDocument()
    expect(rail).toHaveClass('sticky', 'bottom-0', 'z-10')
    expect(rail.firstElementChild).toHaveStyle({ height: '1px', width: '1200px' })
  })

  it('skips the write when the scroller already matches the rail value', () => {
    const { scroller, wrapper } = buildWrapper(1200, 400)
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>
    const railScrollLeft = { value: 0 }
    const scrollerScrollLeft = { value: 50 }
    Object.defineProperty(scroller, 'scrollLeft', {
      configurable: true,
      get: () => scrollerScrollLeft.value,
      set: (scrollLeft) => {
        scrollerScrollLeft.value = scrollLeft
      },
    })

    render(<DiffHunkScrollRail index={0} wrapperRef={wrapperRef} />)
    const rail = screen.getByTestId('diff-hunk-scroll-rail-0')
    Object.defineProperty(rail, 'scrollLeft', {
      configurable: true,
      get: () => railScrollLeft.value,
      set: (scrollLeft) => {
        railScrollLeft.value = scrollLeft
      },
    })

    const scrollerWrite = vi.spyOn(scroller, 'scrollLeft', 'set')
    railScrollLeft.value = 50
    rail.scrollLeft = 50
    rail.dispatchEvent(new Event('scroll'))

    expect(scrollerWrite).not.toHaveBeenCalled()
  })

  it('copies the rail offset to the scroller and the scroller offset to the rail', () => {
    const { scroller, wrapper } = buildWrapper(1200, 400)
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>
    const railScrollLeft = { value: 0 }
    const scrollerScrollLeft = { value: 0 }
    Object.defineProperty(scroller, 'scrollLeft', {
      configurable: true,
      get: () => scrollerScrollLeft.value,
      set: (scrollLeft) => {
        scrollerScrollLeft.value = scrollLeft
      },
    })

    render(<DiffHunkScrollRail index={0} wrapperRef={wrapperRef} />)
    const rail = screen.getByTestId('diff-hunk-scroll-rail-0')
    Object.defineProperty(rail, 'scrollLeft', {
      configurable: true,
      get: () => railScrollLeft.value,
      set: (scrollLeft) => {
        railScrollLeft.value = scrollLeft
      },
    })

    railScrollLeft.value = 200
    rail.dispatchEvent(new Event('scroll'))
    expect(scrollerScrollLeft.value).toBe(200)

    scrollerScrollLeft.value = 400
    scroller.dispatchEvent(new Event('scroll'))
    expect(railScrollLeft.value).toBe(400)
  })

  it('removes the listeners and disconnects the observer on unmount', () => {
    const { scroller, wrapper } = buildWrapper(1200, 400)
    const wrapperRef = { current: wrapper } as RefObject<HTMLDivElement | null>
    const removeListenerSpy = vi.spyOn(scroller, 'removeEventListener')
    const disconnectSpy = vi.spyOn(ResizeObserver.prototype, 'disconnect')
    const observeSpy = vi.spyOn(ResizeObserver.prototype, 'observe')

    const { unmount } = render(<DiffHunkScrollRail index={0} wrapperRef={wrapperRef} />)
    expect(observeSpy).toHaveBeenCalledWith(scroller)
    expect(observeSpy).toHaveBeenCalledWith(scroller.firstElementChild)

    unmount()

    expect(removeListenerSpy).toHaveBeenCalledWith('scroll', expect.any(Function))
    expect(removeListenerSpy).toHaveBeenCalledTimes(2)
    expect(disconnectSpy).toHaveBeenCalledTimes(1)
  })

  it('renders no rail when the wrapper ref is null', () => {
    const wrapperRef = createRef<HTMLDivElement>()

    render(<DiffHunkScrollRail index={0} wrapperRef={wrapperRef} />)

    expect(screen.queryByTestId('diff-hunk-scroll-rail-0')).not.toBeInTheDocument()
  })
})
