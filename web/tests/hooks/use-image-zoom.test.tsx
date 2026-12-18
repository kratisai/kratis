import { fireEvent, render, screen } from '@testing-library/react'
import { describe, expect, it } from 'vitest'

import { DOUBLE_CLICK_ZOOM, MAX_ZOOM, MIN_ZOOM, useImageZoom } from '@/hooks/use-image-zoom'

function setElementDimensions(element: Element, width: number, height: number) {
  Object.defineProperty(element, 'clientWidth', { configurable: true, value: width })
  Object.defineProperty(element, 'clientHeight', { configurable: true, value: height })
}

function ZoomHarness({ enabled = true }: { enabled?: boolean }) {
  const {
    handleDoubleClick,
    handlePointerDown,
    handlePointerEnd,
    handlePointerMove,
    imageRef,
    isDragging,
    pan,
    resetView,
    setViewportElement,
    zoom,
    zoomIn,
    zoomOut,
    zoomPercent,
  } = useImageZoom({ enabled })

  return (
    <div
      data-testid="viewport"
      onDoubleClick={handleDoubleClick}
      onPointerCancel={handlePointerEnd}
      onPointerDown={handlePointerDown}
      onPointerMove={handlePointerMove}
      onPointerUp={handlePointerEnd}
      ref={setViewportElement}
    >
      <img
        alt="test image"
        ref={imageRef}
        src="/test.png"
        style={{ transform: `translate3d(${pan.x}px, ${pan.y}px, 0) scale(${zoom})` }}
      />
      <output data-testid="percent">{zoomPercent}%</output>
      <output data-testid="dragging">{isDragging ? 'dragging' : 'idle'}</output>
      <button onClick={zoomIn} type="button">
        Zoom in
      </button>
      <button onClick={zoomOut} type="button">
        Zoom out
      </button>
      <button onClick={resetView} type="button">
        Reset zoom
      </button>
    </div>
  )
}

describe('useImageZoom', () => {
  it('starts at fit (100%) with a zero pan offset', () => {
    render(<ZoomHarness />)

    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
    expect(screen.getByAltText('test image')).toHaveStyle({
      transform: 'translate3d(0px, 0px, 0) scale(1)',
    })
    expect(screen.getByTestId('dragging')).toHaveTextContent('idle')
    expect(MIN_ZOOM).toBe(1)
    expect(MAX_ZOOM).toBe(5)
    expect(DOUBLE_CLICK_ZOOM).toBe(2)
  })

  it('zooms with buttons clamped to [1x, 5x]', () => {
    render(<ZoomHarness />)
    const zoomIn = screen.getByRole('button', { name: 'Zoom in' })
    const zoomOut = screen.getByRole('button', { name: 'Zoom out' })

    for (let step = 0; step < 10; step += 1) fireEvent.click(zoomIn)
    expect(screen.getByTestId('percent')).toHaveTextContent('500%')

    for (let step = 0; step < 10; step += 1) fireEvent.click(zoomOut)
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('zooms proportionally on wheel and prevents default', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')

    expect(!fireEvent.wheel(viewport, { deltaY: -100 })).toBe(true)
    expect(screen.getByTestId('percent')).toHaveTextContent('116%')

    expect(!fireEvent.wheel(viewport, { deltaY: 100_000 })).toBe(true)
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('normalizes line-mode wheel deltas from mouse wheels', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')

    expect(!fireEvent.wheel(viewport, { deltaMode: 1, deltaY: -3 })).toBe(true)
    expect(screen.getByTestId('percent')).toHaveTextContent('107%')

    expect(!fireEvent.wheel(viewport, { deltaMode: 1, deltaY: 3 })).toBe(true)
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('normalizes page-mode wheel deltas using the viewport height', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')
    setElementDimensions(viewport, 800, 600)

    expect(!fireEvent.wheel(viewport, { deltaMode: 2, deltaY: -1 })).toBe(true)
    expect(screen.getByTestId('percent')).toHaveTextContent('246%')
  })

  it('ignores wheel events when disabled', () => {
    render(<ZoomHarness enabled={false} />)
    const viewport = screen.getByTestId('viewport')

    fireEvent.wheel(viewport, { deltaY: -100 })
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('toggles between fit and double-click zoom on double click', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')

    fireEvent.doubleClick(viewport)
    expect(screen.getByTestId('percent')).toHaveTextContent('200%')

    fireEvent.doubleClick(viewport)
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('ignores double clicks on buttons inside the viewport', () => {
    render(<ZoomHarness />)

    fireEvent.doubleClick(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByTestId('percent')).toHaveTextContent('100%')
  })

  it('pans with drag at zoom > 1 and clamps to the viewport bounds', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')
    const image = screen.getByAltText('test image')
    setElementDimensions(viewport, 800, 600)
    setElementDimensions(image, 800, 600)

    fireEvent.pointerDown(viewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    expect(screen.getByTestId('dragging')).toHaveTextContent('idle')

    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))

    fireEvent.pointerDown(viewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    expect(screen.getByTestId('dragging')).toHaveTextContent('dragging')

    fireEvent.pointerMove(viewport, { clientX: 1000, clientY: 1000, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(400px, 300px, 0) scale(2)' })

    fireEvent.pointerUp(viewport, { pointerId: 1 })
    expect(screen.getByTestId('dragging')).toHaveTextContent('idle')

    fireEvent.click(screen.getByRole('button', { name: 'Reset zoom' }))
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1)' })
  })

  it('ignores a second pointer while a drag is active', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')
    const image = screen.getByAltText('test image')
    setElementDimensions(viewport, 800, 600)
    setElementDimensions(image, 800, 600)
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))

    fireEvent.pointerDown(viewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    fireEvent.pointerDown(viewport, { button: 0, clientX: 300, clientY: 300, pointerId: 2 })
    fireEvent.pointerMove(viewport, { clientX: 320, clientY: 310, pointerId: 2 })
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(2)' })

    fireEvent.pointerMove(viewport, { clientX: 150, clientY: 140, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(50px, 40px, 0) scale(2)' })

    fireEvent.pointerUp(viewport, { pointerId: 1 })
    expect(screen.getByTestId('dragging')).toHaveTextContent('idle')
  })

  it('keeps the clamped pan when zoom changes mid-drag', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')
    const image = screen.getByAltText('test image')
    setElementDimensions(viewport, 800, 600)
    setElementDimensions(image, 800, 600)
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))

    fireEvent.pointerDown(viewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    fireEvent.pointerMove(viewport, { clientX: 1000, clientY: 1000, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(400px, 300px, 0) scale(2)' })

    fireEvent.click(screen.getByRole('button', { name: 'Zoom out' }))
    expect(image).toHaveStyle({ transform: 'translate3d(200px, 150px, 0) scale(1.5)' })

    fireEvent.pointerMove(viewport, { clientX: 980, clientY: 990, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(180px, 140px, 0) scale(1.5)' })
  })

  it('keeps the pan offset at zero when back at 1x', () => {
    render(<ZoomHarness />)
    const viewport = screen.getByTestId('viewport')
    const image = screen.getByAltText('test image')
    setElementDimensions(viewport, 800, 600)
    setElementDimensions(image, 800, 600)

    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    fireEvent.pointerDown(viewport, { button: 0, clientX: 50, clientY: 50, pointerId: 1 })
    fireEvent.pointerMove(viewport, { clientX: 150, clientY: 150, pointerId: 1 })
    fireEvent.pointerUp(viewport, { pointerId: 1 })
    expect(image).not.toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1.5)' })

    fireEvent.click(screen.getByRole('button', { name: 'Zoom out' }))
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1)' })
  })
})
