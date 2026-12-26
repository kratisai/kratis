import { AlertCircle, GripVertical, Loader2, Maximize, ZoomIn, ZoomOut } from 'lucide-react'
import {
  type CSSProperties,
  type KeyboardEvent,
  type PointerEvent as ReactPointerEvent,
  type SyntheticEvent,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from 'react'

import type { DiffSummaryFileDto, GitDiffStatus } from '@/types/diff-types'

import { Button } from '@/components/ui/button'
import { MAX_ZOOM, MIN_ZOOM, useImageZoom } from '@/hooks/use-image-zoom'
import { fetchDiffImage } from '@/lib/diff-api'
import { cn } from '@/lib/utils'

const MODES = [
  { id: 'side-by-side', label: 'Side-by-Side' },
  { id: 'swipe', label: 'Swipe' },
  { id: 'onion', label: 'Onion Skin' },
  { id: 'difference', label: 'Difference' },
] as const

export interface DiffImageViewerProps {
  chatId: string
  executionId: string
  file: Pick<DiffSummaryFileDto, 'mimeType' | 'newImageSha' | 'oldImageSha' | 'path' | 'status'>
}

export type ImageComparisonMode = (typeof MODES)[number]['id']

interface ImageDimensions {
  height: number
  width: number
}

type ImageSide = 'new' | 'old'

interface LoadedImage {
  size: number
  url: string
}

interface SideImageState {
  error: null | string
  image: LoadedImage | null
  loading: boolean
}

function useDiffImageSide(
  chatId: string,
  executionId: string,
  path: string,
  side: ImageSide,
  version: string | undefined,
  enabled: boolean,
): SideImageState {
  const [image, setImage] = useState<LoadedImage | null>(null)
  const [error, setError] = useState<null | string>(null)
  const [loading, setLoading] = useState(enabled)

  useEffect(() => {
    let cancelled = false
    let objectUrl: null | string = null
    setError(null)
    setImage(null)
    setLoading(enabled)
    if (!enabled) return undefined

    const load = async () => {
      try {
        const blob = await fetchDiffImage(chatId, executionId, path, side, version)
        if (cancelled) return
        objectUrl = URL.createObjectURL(blob)
        setImage({ size: blob.size, url: objectUrl })
      } catch {
        if (!cancelled) setError('Failed to load image diff.')
      } finally {
        if (!cancelled) setLoading(false)
      }
    }
    void load()

    return () => {
      cancelled = true
      if (objectUrl) URL.revokeObjectURL(objectUrl)
    }
  }, [chatId, enabled, executionId, path, side, version])

  return { error, image, loading }
}

const STATUS_LABELS: Record<GitDiffStatus, string> = {
  ADDED: 'Added',
  DELETED: 'Deleted',
  MODIFIED: 'Modified',
  RENAMED: 'Renamed',
}

const CHECKERBOARD_STYLE: CSSProperties = {
  backgroundColor: '#fafafa',
  backgroundImage:
    'linear-gradient(45deg, #e5e7eb 25%, transparent 25%, transparent 75%, #e5e7eb 75%), linear-gradient(45deg, #e5e7eb 25%, transparent 25%, transparent 75%, #e5e7eb 75%)',
  backgroundPosition: '0 0, 8px 8px',
  backgroundSize: '16px 16px',
}

const DIFFERENCE_WRAPPER_STYLE: CSSProperties = {
  backgroundColor: '#000',
  filter: 'sepia(1) saturate(8) hue-rotate(-25deg) brightness(1.5) contrast(1.2)',
}

const VIEWPORT_CLASS = 'relative h-80 w-full overflow-hidden sm:h-96'

export function DiffImageViewer({ chatId, executionId, file }: DiffImageViewerProps) {
  const { newImageSha, oldImageSha, path, status } = file
  const needsOld = status !== 'ADDED'
  const needsNew = status !== 'DELETED'
  const canCompare = needsOld && needsNew

  const [mode, setMode] = useState<ImageComparisonMode>('side-by-side')
  const [sliderPosition, setSliderPosition] = useState(50)
  const [onionOpacity, setOnionOpacity] = useState(50)
  const oldSide = useDiffImageSide(chatId, executionId, path, 'old', oldImageSha, needsOld)
  const newSide = useDiffImageSide(chatId, executionId, path, 'new', newImageSha, needsNew)
  const oldImage = oldSide.image
  const newImage = newSide.image
  const [dimensions, setDimensions] = useState<Partial<Record<ImageSide, ImageDimensions>>>({})
  const [decodeError, setDecodeError] = useState<null | string>(null)
  const error = oldSide.error ?? newSide.error ?? decodeError
  const sliderDragRef = useRef(false)
  const stageRef = useRef<HTMLDivElement | null>(null)

  const {
    atDefault,
    createImageRef,
    createViewportRef,
    handleDoubleClick,
    handlePointerDown,
    handlePointerEnd,
    handlePointerMove,
    isDragging,
    pan,
    resetView,
    zoom,
    zoomIn,
    zoomOut,
    zoomPercent,
  } = useImageZoom({ enabled: Boolean(oldImage || newImage) })

  const oldViewportRef = useMemo(() => createViewportRef(), [createViewportRef])
  const newViewportRef = useMemo(() => createViewportRef(), [createViewportRef])
  const oldImageRef = useMemo(() => createImageRef(), [createImageRef])
  const newImageRef = useMemo(() => createImageRef(), [createImageRef])
  const setOverlayViewport = useCallback(
    (node: HTMLDivElement | null) => {
      stageRef.current = node
      newViewportRef(node)
    },
    [newViewportRef],
  )

  useEffect(() => {
    resetView()
  }, [chatId, executionId, newImageSha, oldImageSha, path, resetView])

  useEffect(() => {
    setDimensions((previous) => {
      if (!('old' in previous)) return previous
      const next = { ...previous }
      delete next.old
      return next
    })
  }, [oldImage])

  useEffect(() => {
    setDimensions((previous) => {
      if (!('new' in previous)) return previous
      const next = { ...previous }
      delete next.new
      return next
    })
  }, [newImage])

  useEffect(() => {
    setDecodeError(null)
  }, [newImage, oldImage])

  useEffect(() => {
    if (!canCompare) setMode('side-by-side')
  }, [canCompare])

  const isInitialLoading = !error && !oldImage && !newImage && (oldSide.loading || newSide.loading)
  const isOverlayLoading =
    !error &&
    mode !== 'side-by-side' &&
    canCompare &&
    (!oldImage || !newImage) &&
    (oldSide.loading || newSide.loading)
  const isLoading = isInitialLoading || isOverlayLoading
  const showOldPane = Boolean(oldImage) || (needsOld && oldSide.loading)
  const showNewPane = Boolean(newImage) || (needsNew && newSide.loading)

  const handleImageLoad = (side: ImageSide, event: SyntheticEvent<HTMLImageElement>) => {
    const { naturalHeight, naturalWidth } = event.currentTarget
    if (naturalWidth > 0 && naturalHeight > 0) {
      setDimensions((previous) => ({
        ...previous,
        [side]: { height: naturalHeight, width: naturalWidth },
      }))
    }
  }

  const handleImageError = () => {
    setDecodeError('Failed to decode image.')
  }

  const updateSliderFromClientX = (clientX: number) => {
    const rect = stageRef.current?.getBoundingClientRect()
    if (!rect || rect.width <= 0) return
    const percent = ((clientX - rect.left) / rect.width) * 100
    setSliderPosition(Math.min(100, Math.max(0, percent)))
  }

  const handleSliderPointerDown = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (zoom > MIN_ZOOM || event.button !== 0) return
    event.preventDefault()
    event.currentTarget.setPointerCapture(event.pointerId)
    sliderDragRef.current = true
    updateSliderFromClientX(event.clientX)
  }

  const handleSliderPointerMove = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (!sliderDragRef.current) return
    updateSliderFromClientX(event.clientX)
  }

  const handleSliderPointerEnd = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (!sliderDragRef.current) return
    if (event.currentTarget.hasPointerCapture(event.pointerId)) {
      event.currentTarget.releasePointerCapture(event.pointerId)
    }
    sliderDragRef.current = false
  }

  const handleSliderKeyDown = (event: KeyboardEvent<HTMLButtonElement>) => {
    const step = event.shiftKey ? 10 : 1
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowLeft':
        event.preventDefault()
        setSliderPosition((value) => Math.max(0, value - step))
        break
      case 'ArrowRight':
      case 'ArrowUp':
        event.preventDefault()
        setSliderPosition((value) => Math.min(100, value + step))
        break
      case 'End':
        event.preventDefault()
        setSliderPosition(100)
        break
      case 'Home':
        event.preventDefault()
        setSliderPosition(0)
        break
    }
  }

  const transformStyle: CSSProperties = {
    transform: `translate3d(${pan.x}px, ${pan.y}px, 0) scale(${zoom})`,
    transformOrigin: 'center center',
  }

  const viewportCursorClass =
    zoom > MIN_ZOOM ? (isDragging ? 'cursor-grabbing' : 'cursor-grab') : 'cursor-zoom-in'

  const dimensionText = formatDimensionComparison(dimensions.old, dimensions.new)
  const sizeText = formatSizeComparison(oldImage?.size, newImage?.size)
  const activeModeLabel = MODES.find((candidate) => candidate.id === mode)?.label ?? ''

  return (
    <div data-testid="diff-image-viewer">
      <div className="border-border/40 flex flex-wrap items-center justify-between gap-2 border-b px-3 py-2">
        <div
          aria-label="Image comparison mode"
          className="bg-muted inline-flex flex-wrap items-center gap-0.5 rounded-md p-0.5 text-xs"
          role="tablist"
        >
          {MODES.map((candidate) => {
            const disabled = !canCompare && candidate.id !== 'side-by-side'
            return (
              <button
                aria-selected={mode === candidate.id}
                className={cn(
                  'rounded px-2 py-1 text-xs font-medium transition-colors',
                  mode === candidate.id
                    ? 'bg-background text-foreground shadow-xs'
                    : 'text-muted-foreground hover:text-foreground',
                  disabled && 'cursor-not-allowed opacity-40',
                )}
                data-testid={`image-mode-${candidate.id}`}
                disabled={disabled}
                key={candidate.id}
                onClick={() => setMode(candidate.id)}
                role="tab"
                title={
                  disabled ? 'Comparison modes require both before and after images' : undefined
                }
                type="button"
              >
                {candidate.label}
              </button>
            )
          })}
        </div>

        <div
          aria-label="Image zoom controls"
          className="bg-background border-border text-muted-foreground flex shrink-0 items-center gap-0.5 rounded-md border p-0.5 shadow-sm"
          role="toolbar"
        >
          <Button
            aria-label="Zoom out"
            className="h-7 w-7"
            disabled={zoom <= MIN_ZOOM}
            onClick={zoomOut}
            size="icon"
            type="button"
            variant="ghost"
          >
            <ZoomOut className="h-3.5 w-3.5" />
          </Button>
          <span
            aria-live="polite"
            className="text-foreground min-w-12 px-1 text-center text-xs font-medium tabular-nums"
            data-testid="image-zoom-badge"
          >
            {zoomPercent}%
          </span>
          <Button
            aria-label="Zoom in"
            className="h-7 w-7"
            disabled={zoom >= MAX_ZOOM}
            onClick={zoomIn}
            size="icon"
            type="button"
            variant="ghost"
          >
            <ZoomIn className="h-3.5 w-3.5" />
          </Button>
          <Button
            aria-label="Zoom to 100% (1:1)"
            className="h-7 px-1.5 text-[11px]"
            disabled={atDefault}
            onClick={resetView}
            size="sm"
            title="100% (1:1)"
            type="button"
            variant="ghost"
          >
            1:1
          </Button>
          <Button
            aria-label="Fit to container"
            className="h-7 gap-1 px-1.5 text-[11px]"
            disabled={atDefault}
            onClick={resetView}
            size="sm"
            title="Fit to container"
            type="button"
            variant="ghost"
          >
            <Maximize className="h-3.5 w-3.5" />
            <span className="hidden sm:inline">Fit</span>
          </Button>
        </div>
      </div>

      <div
        className="text-muted-foreground flex flex-wrap items-center gap-1.5 border-b px-3 py-1.5 font-mono text-[10px]"
        data-testid="image-metadata-bar"
      >
        <span
          className="bg-primary/10 text-primary rounded px-1.5 py-0.5 font-semibold uppercase"
          data-testid="image-status-badge"
        >
          {STATUS_LABELS[status]}
        </span>
        {dimensionText && (
          <span
            className="bg-muted text-foreground rounded px-1.5 py-0.5"
            data-testid="image-dimensions-badge"
          >
            {dimensionText}
          </span>
        )}
        {sizeText && (
          <span
            className="bg-muted text-foreground rounded px-1.5 py-0.5"
            data-testid="image-size-badge"
          >
            {sizeText}
          </span>
        )}
        <span className="ml-auto hidden text-[10px] tracking-wide uppercase sm:inline">
          {activeModeLabel}
        </span>
      </div>

      {isLoading && (
        <div
          className="text-muted-foreground flex items-center justify-center gap-2 py-10 text-xs"
          data-testid="image-loader"
        >
          <Loader2 className="h-3.5 w-3.5 animate-spin" />
          <span>Loading image diff...</span>
        </div>
      )}

      {error && (
        <div
          className="text-destructive flex items-center justify-center gap-2 py-10 text-xs"
          data-testid="image-error"
          role="alert"
        >
          <AlertCircle className="h-3.5 w-3.5" />
          <span>{error}</span>
        </div>
      )}

      {!isLoading && !error && mode === 'side-by-side' && (
        <div
          className={cn('grid grid-cols-1', showOldPane && showNewPane && 'md:grid-cols-2')}
          data-testid="image-side-by-side"
        >
          {oldImage && (
            <div className="border-border/40 relative min-w-0 border-b md:border-r md:border-b-0">
              <PaneLabel side="old" />
              <div
                className={cn(VIEWPORT_CLASS, viewportCursorClass, 'touch-none select-none')}
                data-testid="image-viewport-old"
                onDoubleClick={handleDoubleClick}
                onPointerCancel={handlePointerEnd}
                onPointerDown={handlePointerDown}
                onPointerMove={handlePointerMove}
                onPointerUp={handlePointerEnd}
                ref={oldViewportRef}
                style={CHECKERBOARD_STYLE}
              >
                <div className="flex h-full w-full items-center justify-center overflow-hidden p-4">
                  <img
                    alt={`Before version of ${path}`}
                    className="block max-h-full max-w-full object-contain select-none"
                    data-testid="image-old"
                    draggable={false}
                    onError={handleImageError}
                    onLoad={(event) => handleImageLoad('old', event)}
                    ref={oldImageRef}
                    src={oldImage.url}
                    style={transformStyle}
                  />
                </div>
              </div>
            </div>
          )}
          {!oldImage && needsOld && oldSide.loading && <PanePlaceholder side="old" />}
          {newImage && (
            <div className="border-border/40 relative min-w-0">
              <PaneLabel side="new" />
              <div
                className={cn(VIEWPORT_CLASS, viewportCursorClass, 'touch-none select-none')}
                data-testid="image-viewport-new"
                onDoubleClick={handleDoubleClick}
                onPointerCancel={handlePointerEnd}
                onPointerDown={handlePointerDown}
                onPointerMove={handlePointerMove}
                onPointerUp={handlePointerEnd}
                ref={newViewportRef}
                style={CHECKERBOARD_STYLE}
              >
                <div className="flex h-full w-full items-center justify-center overflow-hidden p-4">
                  <img
                    alt={`After version of ${path}`}
                    className="block max-h-full max-w-full object-contain select-none"
                    data-testid="image-new"
                    draggable={false}
                    onError={handleImageError}
                    onLoad={(event) => handleImageLoad('new', event)}
                    ref={newImageRef}
                    src={newImage.url}
                    style={transformStyle}
                  />
                </div>
              </div>
            </div>
          )}
          {!newImage && needsNew && newSide.loading && <PanePlaceholder side="new" />}
        </div>
      )}

      {!isLoading && !error && mode !== 'side-by-side' && canCompare && oldImage && newImage && (
        <div>
          <div
            className={cn(VIEWPORT_CLASS, viewportCursorClass, 'touch-none select-none')}
            data-testid={`image-overlay-${mode}`}
            onDoubleClick={handleDoubleClick}
            onPointerCancel={handlePointerEnd}
            onPointerDown={handlePointerDown}
            onPointerMove={handlePointerMove}
            onPointerUp={handlePointerEnd}
            ref={setOverlayViewport}
            style={CHECKERBOARD_STYLE}
          >
            {mode === 'swipe' && (
              <>
                <span className="bg-background/85 text-foreground absolute top-2 left-2 z-20 rounded px-1.5 py-0.5 text-[10px] font-semibold uppercase shadow-sm">
                  Before
                </span>
                <span className="bg-background/85 text-foreground absolute top-2 right-2 z-20 rounded px-1.5 py-0.5 text-[10px] font-semibold uppercase shadow-sm">
                  After
                </span>
              </>
            )}
            <div className="flex h-full w-full items-center justify-center overflow-hidden p-4">
              <div
                className="relative flex max-h-full max-w-full items-center justify-center"
                style={{
                  ...transformStyle,
                  ...(mode === 'difference' ? DIFFERENCE_WRAPPER_STYLE : undefined),
                }}
              >
                <img
                  alt={`Before version of ${path}`}
                  className="block max-h-full max-w-full object-contain select-none"
                  data-testid="image-old"
                  draggable={false}
                  onError={handleImageError}
                  onLoad={(event) => handleImageLoad('old', event)}
                  ref={oldImageRef}
                  src={oldImage.url}
                />
                <img
                  alt={`After version of ${path}`}
                  className="absolute inset-0 h-full w-full object-contain select-none"
                  data-testid="image-new"
                  draggable={false}
                  onError={handleImageError}
                  onLoad={(event) => handleImageLoad('new', event)}
                  ref={newImageRef}
                  src={newImage.url}
                  style={overlayImageStyle(mode, sliderPosition, onionOpacity)}
                />
              </div>
            </div>

            {mode === 'swipe' && (
              <div className="pointer-events-none absolute inset-0 z-10">
                <div
                  className="bg-background pointer-events-none absolute top-0 bottom-0 w-0.5 -translate-x-1/2 shadow-[0_0_0_1px_rgba(0,0,0,0.35)]"
                  style={{ left: `${sliderPosition}%` }}
                />
                <button
                  aria-label="Swipe position"
                  aria-valuemax={100}
                  aria-valuemin={0}
                  aria-valuenow={Math.round(sliderPosition)}
                  className="bg-background text-foreground border-border pointer-events-auto absolute top-1/2 flex h-9 w-6 -translate-x-1/2 -translate-y-1/2 cursor-ew-resize items-center justify-center rounded-full border shadow-md"
                  data-testid="image-swipe-handle"
                  onKeyDown={handleSliderKeyDown}
                  onPointerCancel={handleSliderPointerEnd}
                  onPointerDown={handleSliderPointerDown}
                  onPointerMove={handleSliderPointerMove}
                  onPointerUp={handleSliderPointerEnd}
                  role="slider"
                  style={{ left: `${sliderPosition}%` }}
                  type="button"
                >
                  <GripVertical className="h-3.5 w-3.5" />
                </button>
              </div>
            )}
          </div>

          {mode === 'onion' && (
            <div
              className="bg-background border-border/40 flex items-center gap-2 border-t px-3 py-2 text-xs"
              data-testid="image-onion-controls"
            >
              <span className="text-muted-foreground">After opacity</span>
              <input
                aria-label="Onion skin opacity"
                className="accent-primary h-1.5 min-w-0 flex-1 cursor-pointer"
                max={100}
                min={0}
                onChange={(event) => setOnionOpacity(Number(event.target.value))}
                type="range"
                value={onionOpacity}
              />
              <span
                className="text-foreground w-10 text-right font-mono tabular-nums"
                data-testid="image-onion-opacity"
              >
                {onionOpacity}%
              </span>
            </div>
          )}
        </div>
      )}
    </div>
  )
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  const units = ['KB', 'MB', 'GB']
  let value = bytes / 1024
  let unitIndex = 0
  while (value >= 1024 && unitIndex < units.length - 1) {
    value /= 1024
    unitIndex += 1
  }
  return `${value.toFixed(1)} ${units[unitIndex]}`
}

function formatDimensionComparison(
  oldDimensions: ImageDimensions | undefined,
  newDimensions: ImageDimensions | undefined,
): null | string {
  const format = (value: ImageDimensions) => `${value.width} × ${value.height} px`
  if (oldDimensions && newDimensions) {
    return `${format(oldDimensions)} → ${format(newDimensions)}`
  }
  if (newDimensions) return format(newDimensions)
  if (oldDimensions) return format(oldDimensions)
  return null
}

function formatSizeComparison(oldSize: number | undefined, newSize: number | undefined) {
  if (oldSize === undefined && newSize === undefined) return null
  if (oldSize !== undefined && newSize !== undefined) {
    const base = formatBytes(oldSize)
    const next = formatBytes(newSize)
    if (oldSize === 0) return `${base} → ${next}`
    const delta = ((newSize - oldSize) / oldSize) * 100
    const sign = delta > 0 ? '+' : ''
    return `${base} → ${next} (${sign}${delta.toFixed(1)}%)`
  }
  return oldSize !== undefined ? formatBytes(oldSize) : formatBytes(newSize!)
}

function overlayImageStyle(
  mode: Exclude<ImageComparisonMode, 'side-by-side'>,
  sliderPosition: number,
  onionOpacity: number,
): CSSProperties {
  if (mode === 'swipe') {
    return { clipPath: `inset(0 0 0 ${sliderPosition}%)` }
  }
  if (mode === 'onion') {
    return { opacity: onionOpacity / 100 }
  }
  return { mixBlendMode: 'difference' }
}

function PaneLabel({ side }: { side: ImageSide }) {
  return (
    <span className="bg-background/85 text-foreground absolute top-2 left-2 z-10 rounded px-1.5 py-0.5 text-[10px] font-semibold uppercase shadow-sm">
      {side === 'old' ? 'Before' : 'After'}
    </span>
  )
}

function PanePlaceholder({ side }: { side: ImageSide }) {
  return (
    <div
      className={cn(
        'border-border/40 relative min-w-0',
        side === 'old' && 'border-b md:border-r md:border-b-0',
      )}
      data-testid={`image-placeholder-${side}`}
    >
      <PaneLabel side={side} />
      <div
        className={cn(VIEWPORT_CLASS, 'flex items-center justify-center')}
        style={CHECKERBOARD_STYLE}
      >
        <Loader2 className="text-muted-foreground h-3.5 w-3.5 animate-spin" />
      </div>
    </div>
  )
}
