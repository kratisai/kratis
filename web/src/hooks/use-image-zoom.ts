import {
  type MouseEvent as ReactMouseEvent,
  type PointerEvent as ReactPointerEvent,
  useCallback,
  useEffect,
  useRef,
  useState,
} from 'react'

export const MIN_ZOOM = 1
export const MAX_ZOOM = 5
export const DOUBLE_CLICK_ZOOM = 2
const ZOOM_STEP = 0.5
const WHEEL_ZOOM_SENSITIVITY = 0.0015
const WHEEL_DELTA_MODE_LINE = 1
const WHEEL_DELTA_MODE_PAGE = 2
const WHEEL_LINE_HEIGHT_PX = 16

export interface PanOffset {
  x: number
  y: number
}

interface DragState {
  lastX: number
  lastY: number
  pointerId: number
}

interface UseImageZoomOptions {
  /** When false, wheel zoom and pointer/double-click interactions stay inert. */
  enabled?: boolean
}

/**
 * Zoom/pan state and interactions for a single image viewport: button and wheel
 * zooming, drag-to-pan with pointer capture, and double-click toggling between
 * fit and {@link DOUBLE_CLICK_ZOOM}. Pan resets to the origin at 1x and clamps to
 * the viewport whenever the zoom level changes.
 */
export function useImageZoom({ enabled = true }: UseImageZoomOptions = {}) {
  const [zoom, setZoom] = useState(MIN_ZOOM)
  const [pan, setPan] = useState<PanOffset>({ x: 0, y: 0 })
  const [isDragging, setIsDragging] = useState(false)
  const [viewportNode, setViewportNode] = useState<HTMLDivElement | null>(null)
  const viewportRef = useRef<HTMLDivElement | null>(null)
  const imageRef = useRef<HTMLImageElement>(null)
  const dragStateRef = useRef<DragState | null>(null)
  const panRef = useRef<PanOffset>({ x: 0, y: 0 })

  const setViewportElement = useCallback((node: HTMLDivElement | null) => {
    viewportRef.current = node
    setViewportNode(node)
  }, [])

  const resetView = useCallback(() => {
    dragStateRef.current = null
    panRef.current = { x: 0, y: 0 }
    setZoom(MIN_ZOOM)
    setPan({ x: 0, y: 0 })
    setIsDragging(false)
  }, [])

  const clampPan = useCallback((nextPan: PanOffset, atZoom: number): PanOffset => {
    if (atZoom <= MIN_ZOOM) return { x: 0, y: 0 }
    const viewport = viewportRef.current
    const image = imageRef.current
    if (!viewport || !image) return nextPan
    const maxX = Math.max(0, (image.clientWidth * atZoom - viewport.clientWidth) / 2)
    const maxY = Math.max(0, (image.clientHeight * atZoom - viewport.clientHeight) / 2)
    return {
      x: Math.min(maxX, Math.max(-maxX, nextPan.x)),
      y: Math.min(maxY, Math.max(-maxY, nextPan.y)),
    }
  }, [])

  useEffect(() => {
    const nextPan = clampPan(panRef.current, zoom)
    if (nextPan.x === panRef.current.x && nextPan.y === panRef.current.y) return
    panRef.current = nextPan
    setPan(nextPan)
  }, [zoom, clampPan])

  useEffect(() => {
    if (!enabled || !viewportNode) return
    const onWheel = (event: WheelEvent) => {
      event.preventDefault()
      const deltaY = normalizeWheelDelta(event, viewportNode.clientHeight)
      setZoom((currentZoom) => clampZoom(currentZoom * Math.exp(-deltaY * WHEEL_ZOOM_SENSITIVITY)))
    }
    viewportNode.addEventListener('wheel', onWheel, { passive: false })
    return () => {
      viewportNode.removeEventListener('wheel', onWheel)
    }
  }, [enabled, viewportNode])

  const zoomIn = useCallback(() => setZoom((currentZoom) => clampZoom(currentZoom + ZOOM_STEP)), [])
  const zoomOut = useCallback(
    () => setZoom((currentZoom) => clampZoom(currentZoom - ZOOM_STEP)),
    [],
  )

  const handleDoubleClick = useCallback(
    (event: ReactMouseEvent<HTMLDivElement>) => {
      if (!enabled) return
      if (event.target instanceof Element && event.target.closest('button')) return
      if (zoom <= MIN_ZOOM) {
        setZoom(DOUBLE_CLICK_ZOOM)
        return
      }
      resetView()
    },
    [enabled, zoom, resetView],
  )

  const handlePointerDown = useCallback(
    (event: ReactPointerEvent<HTMLDivElement>) => {
      if (!enabled || zoom <= MIN_ZOOM || event.button !== 0) return
      if (dragStateRef.current) return
      if (event.target instanceof Element && event.target.closest('button')) return
      event.preventDefault()
      event.currentTarget.setPointerCapture(event.pointerId)
      dragStateRef.current = {
        lastX: event.clientX,
        lastY: event.clientY,
        pointerId: event.pointerId,
      }
      setIsDragging(true)
    },
    [enabled, zoom],
  )

  const handlePointerMove = useCallback(
    (event: ReactPointerEvent<HTMLDivElement>) => {
      const drag = dragStateRef.current
      if (!drag || drag.pointerId !== event.pointerId) return
      const dx = event.clientX - drag.lastX
      const dy = event.clientY - drag.lastY
      drag.lastX = event.clientX
      drag.lastY = event.clientY
      const nextPan = clampPan({ x: panRef.current.x + dx, y: panRef.current.y + dy }, zoom)
      panRef.current = nextPan
      setPan(nextPan)
    },
    [zoom, clampPan],
  )

  const handlePointerEnd = useCallback((event: ReactPointerEvent<HTMLDivElement>) => {
    const drag = dragStateRef.current
    if (!drag || drag.pointerId !== event.pointerId) return
    if (event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId)
    }
    dragStateRef.current = null
    setIsDragging(false)
  }, [])

  const atDefault = zoom <= MIN_ZOOM && pan.x === 0 && pan.y === 0

  return {
    atDefault,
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
    zoomPercent: Math.round(zoom * 100),
  }
}

function clampZoom(value: number): number {
  const clamped = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, value))
  return Math.round(clamped * 100) / 100
}

function normalizeWheelDelta(event: WheelEvent, viewportHeight: number): number {
  if (event.deltaMode === WHEEL_DELTA_MODE_LINE) return event.deltaY * WHEEL_LINE_HEIGHT_PX
  if (event.deltaMode === WHEEL_DELTA_MODE_PAGE) return event.deltaY * viewportHeight
  return event.deltaY
}
