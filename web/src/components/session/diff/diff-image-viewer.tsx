import { AlertCircle, GripVertical, Loader2, Maximize, X, ZoomIn, ZoomOut } from 'lucide-react'
import {
  type CSSProperties,
  type KeyboardEvent as ReactKeyboardEvent,
  type MouseEvent as ReactMouseEvent,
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
import { MAX_ZOOM, MIN_ZOOM, type PanOffset, useImageZoom } from '@/hooks/use-image-zoom'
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

/** Delay before a plain click activates the fullscreen panel, so double-click-to-zoom still wins. */
const CLICK_ACTIVATE_DELAY = 250
/** Matches the symmetric `p-4` padding on the overlay content container. */
const STAGE_PADDING_PX = 16
const INLINE_VIEWPORT_CLASS = 'relative h-80 w-full overflow-hidden sm:h-96'
const FULLSCREEN_VIEWPORT_CLASS = 'relative min-h-0 w-full flex-1 overflow-hidden'

interface ImageDimensions {
  height: number
  width: number
}

type ImageRefCallback = (node: HTMLImageElement | null) => void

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

interface StageInteractions {
  onClick: (event: ReactMouseEvent<HTMLDivElement>) => void
  onDoubleClick: (event: ReactMouseEvent<HTMLDivElement>) => void
  onPointerCancel: (event: ReactPointerEvent<HTMLDivElement>) => void
  onPointerDown: (event: ReactPointerEvent<HTMLDivElement>) => void
  onPointerMove: (event: ReactPointerEvent<HTMLDivElement>) => void
  onPointerUp: (event: ReactPointerEvent<HTMLDivElement>) => void
}

type ViewportRefCallback = (node: HTMLDivElement | null) => void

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

function useStageClickActivation(
  onSingleClick: (() => void) | undefined,
  zoom: number,
  onDoubleClick: (event: ReactMouseEvent<HTMLDivElement>) => void,
): Pick<StageInteractions, 'onClick' | 'onDoubleClick'> {
  const timerRef = useRef<null | number>(null)
  const onSingleClickRef = useRef(onSingleClick)
  const zoomRef = useRef(zoom)
  onSingleClickRef.current = onSingleClick
  zoomRef.current = zoom
  const clearPendingTimer = useCallback(() => {
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current)
      timerRef.current = null
    }
  }, [])
  useEffect(() => {
    if (!onSingleClick || zoom > MIN_ZOOM) {
      clearPendingTimer()
    }
  }, [clearPendingTimer, onSingleClick, zoom])
  useEffect(() => clearPendingTimer, [clearPendingTimer])
  const onClick = useCallback(
    (event: ReactMouseEvent<HTMLDivElement>) => {
      if (!onSingleClick || zoom > MIN_ZOOM) return
      if (event.target instanceof Element && event.target.closest('button')) return
      if (timerRef.current !== null) return
      timerRef.current = window.setTimeout(() => {
        timerRef.current = null
        if (!onSingleClickRef.current || zoomRef.current > MIN_ZOOM) return
        onSingleClickRef.current()
      }, CLICK_ACTIVATE_DELAY)
    },
    [onSingleClick, zoom],
  )
  const handleDoubleClick = useCallback(
    (event: ReactMouseEvent<HTMLDivElement>) => {
      clearPendingTimer()
      onDoubleClick(event)
    },
    [clearPendingTimer, onDoubleClick],
  )
  return { onClick, onDoubleClick: handleDoubleClick }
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

interface StageBaseProps {
  cursorClass: string
  dimensions: Partial<Record<ImageSide, ImageDimensions>>
  interactions: StageInteractions
  needsNew: boolean
  needsOld: boolean
  newImage: LoadedImage | null
  newImageRef: ImageRefCallback
  newSideLoading: boolean
  newViewportRef: ViewportRefCallback
  oldImage: LoadedImage | null
  oldImageRef: ImageRefCallback
  oldSideLoading: boolean
  oldViewportRef: ViewportRefCallback
  onImageError: () => void
  onImageLoad: (side: ImageSide, event: SyntheticEvent<HTMLImageElement>) => void
  onionOpacity: number
  onOnionOpacityChange: (value: number) => void
  onSliderPositionChange: (value: number) => void
  pan: PanOffset
  path: string
  sliderPosition: number
  transformStyle: CSSProperties
  viewportClassName: string
  zoom: number
}

interface ViewportImageProps {
  alt: string
  className?: string
  imageRef: ImageRefCallback
  onError: () => void
  onLoad: (event: SyntheticEvent<HTMLImageElement>) => void
  src: string
  style?: CSSProperties
  testId: string
}

export function DiffImageViewer({ chatId, executionId, file }: DiffImageViewerProps) {
  const { newImageSha, oldImageSha, path, status } = file
  const needsOld = status !== 'ADDED'
  const needsNew = status !== 'DELETED'
  const canCompare = needsOld && needsNew

  const [mode, setMode] = useState<ImageComparisonMode>('side-by-side')
  const [sliderPosition, setSliderPosition] = useState(50)
  const [onionOpacity, setOnionOpacity] = useState(50)
  const [isFullscreen, setIsFullscreen] = useState(false)
  const oldSide = useDiffImageSide(chatId, executionId, path, 'old', oldImageSha, needsOld)
  const newSide = useDiffImageSide(chatId, executionId, path, 'new', newImageSha, needsNew)
  const oldImage = oldSide.image
  const newImage = newSide.image
  const [dimensions, setDimensions] = useState<Partial<Record<ImageSide, ImageDimensions>>>({})
  const [decodeError, setDecodeError] = useState<null | string>(null)
  const error = oldSide.error ?? newSide.error ?? decodeError

  const zoomApi = useImageZoom({ enabled: Boolean(oldImage || newImage) })
  const {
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
  } = zoomApi

  const oldViewportRef = useMemo(() => createViewportRef(), [createViewportRef])
  const newViewportRef = useMemo(() => createViewportRef(), [createViewportRef])
  const oldImageRef = useMemo(() => createImageRef(), [createImageRef])
  const newImageRef = useMemo(() => createImageRef(), [createImageRef])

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

  const closeLightbox = useCallback(() => {
    resetView()
    setIsFullscreen(false)
  }, [resetView])

  useEffect(() => {
    if (!isFullscreen) return
    const previousOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    const onKeyDown = (event: globalThis.KeyboardEvent) => {
      if (event.key === 'Escape') closeLightbox()
    }
    window.addEventListener('keydown', onKeyDown)
    return () => {
      document.body.style.overflow = previousOverflow
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [closeLightbox, isFullscreen])

  const isInitialLoading = !error && !oldImage && !newImage && (oldSide.loading || newSide.loading)
  const isOverlayLoading =
    !error &&
    mode !== 'side-by-side' &&
    canCompare &&
    (!oldImage || !newImage) &&
    (oldSide.loading || newSide.loading)
  const isLoading = isInitialLoading || isOverlayLoading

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

  const openLightbox = useCallback(() => {
    resetView()
    setIsFullscreen(true)
  }, [resetView])

  const zoomFromFit = useCallback(() => {
    zoomIn()
  }, [zoomIn])

  const inlineActivation = useStageClickActivation(
    isFullscreen ? undefined : openLightbox,
    zoom,
    handleDoubleClick,
  )
  const lightboxActivation = useStageClickActivation(
    isFullscreen ? zoomFromFit : undefined,
    zoom,
    handleDoubleClick,
  )

  const cursorClass = viewportCursorClass(zoom, isDragging)

  const inlineInteractions: StageInteractions = {
    onClick: inlineActivation.onClick,
    onDoubleClick: inlineActivation.onDoubleClick,
    onPointerCancel: handlePointerEnd,
    onPointerDown: handlePointerDown,
    onPointerMove: handlePointerMove,
    onPointerUp: handlePointerEnd,
  }
  const lightboxInteractions: StageInteractions = {
    onClick: lightboxActivation.onClick,
    onDoubleClick: lightboxActivation.onDoubleClick,
    onPointerCancel: handlePointerEnd,
    onPointerDown: handlePointerDown,
    onPointerMove: handlePointerMove,
    onPointerUp: handlePointerEnd,
  }

  const transformStyle: CSSProperties = {
    transform: `translate3d(${pan.x}px, ${pan.y}px, 0) scale(${zoom})`,
    transformOrigin: 'center center',
  }

  const stageProps: StageBaseProps = {
    cursorClass,
    dimensions,
    interactions: inlineInteractions,
    needsNew,
    needsOld,
    newImage,
    newImageRef,
    newSideLoading: newSide.loading,
    newViewportRef,
    oldImage,
    oldImageRef,
    oldSideLoading: oldSide.loading,
    oldViewportRef,
    onImageError: handleImageError,
    onImageLoad: handleImageLoad,
    onionOpacity,
    onOnionOpacityChange: setOnionOpacity,
    onSliderPositionChange: setSliderPosition,
    pan,
    path,
    sliderPosition,
    transformStyle,
    viewportClassName: INLINE_VIEWPORT_CLASS,
    zoom,
  }

  const dimensionText = formatDimensionComparison(dimensions.old, dimensions.new)
  const sizeText = formatSizeComparison(oldImage?.size, newImage?.size)
  const activeModeLabel = MODES.find((candidate) => candidate.id === mode)?.label ?? ''

  return (
    <div data-testid="diff-image-viewer">
      <div inert={isFullscreen}>
        <div className="border-border/40 flex flex-wrap items-center justify-between gap-2 border-b px-3 py-2">
          <ModeTabs canCompare={canCompare} mode={mode} onModeChange={setMode} />
          <ZoomControls zoomApi={zoomApi} />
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

      {!isFullscreen && !isLoading && !error && (
        <>
          <ImageDiffStage {...stageProps} mode={mode} />
          {mode === 'onion' && canCompare && oldImage && newImage && (
            <OnionControls onOpacityChange={setOnionOpacity} opacity={onionOpacity} />
          )}
        </>
      )}

      {isFullscreen && !error && (
        <ImageLightbox
          {...stageProps}
          canCompare={canCompare}
          interactions={lightboxInteractions}
          mode={mode}
          onClose={closeLightbox}
          onModeChange={setMode}
          zoomApi={zoomApi}
        />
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

function ImageDiffStage(props: StageBaseProps & { mode: ImageComparisonMode }) {
  const { mode, newImage, oldImage, ...rest } = props
  if (mode === 'side-by-side' || !oldImage || !newImage) {
    return <SideBySideView {...rest} newImage={newImage} oldImage={oldImage} />
  }
  return <OverlayStage {...rest} mode={mode} newImage={newImage} oldImage={oldImage} />
}

function ImageLightbox({
  canCompare,
  interactions,
  mode,
  onClose,
  onModeChange,
  zoomApi,
  ...stageProps
}: StageBaseProps & {
  canCompare: boolean
  interactions: StageInteractions
  mode: ImageComparisonMode
  onClose: () => void
  onModeChange: (mode: ImageComparisonMode) => void
  zoomApi: ReturnType<typeof useImageZoom>
}) {
  return (
    <div
      aria-label={`Fullscreen image diff for ${stageProps.path}`}
      aria-modal="true"
      className="bg-background/95 fixed inset-0 z-50 flex flex-col backdrop-blur-sm"
      data-testid="image-lightbox"
      role="dialog"
    >
      <div className="border-border/40 flex flex-wrap items-center justify-between gap-2 border-b px-3 py-2">
        <ModeTabs
          canCompare={canCompare}
          idPrefix="lightbox-"
          mode={mode}
          onModeChange={onModeChange}
        />
        <div className="flex items-center gap-1">
          <ZoomControls badgeTestId="lightbox-image-zoom-badge" zoomApi={zoomApi} />
          <Button
            aria-label="Close fullscreen view"
            data-testid="image-lightbox-close"
            onClick={onClose}
            size="icon"
            type="button"
            variant="ghost"
          >
            <X className="h-4 w-4" />
          </Button>
        </div>
      </div>
      <ImageDiffStage
        {...stageProps}
        interactions={interactions}
        mode={mode}
        viewportClassName={FULLSCREEN_VIEWPORT_CLASS}
      />
      {mode === 'onion' && canCompare && stageProps.oldImage && stageProps.newImage && (
        <OnionControls
          onOpacityChange={stageProps.onOnionOpacityChange}
          opacity={stageProps.onionOpacity}
        />
      )}
    </div>
  )
}

function ModeTabs({
  canCompare,
  idPrefix = '',
  mode,
  onModeChange,
}: {
  canCompare: boolean
  idPrefix?: string
  mode: ImageComparisonMode
  onModeChange: (mode: ImageComparisonMode) => void
}) {
  return (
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
            data-testid={`${idPrefix}image-mode-${candidate.id}`}
            disabled={disabled}
            key={candidate.id}
            onClick={() => onModeChange(candidate.id)}
            role="tab"
            title={disabled ? 'Comparison modes require both before and after images' : undefined}
            type="button"
          >
            {candidate.label}
          </button>
        )
      })}
    </div>
  )
}

function OnionControls({
  onOpacityChange,
  opacity,
}: {
  onOpacityChange: (value: number) => void
  opacity: number
}) {
  return (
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
        onChange={(event) => onOpacityChange(Number(event.target.value))}
        type="range"
        value={opacity}
      />
      <span
        className="text-foreground w-10 text-right font-mono tabular-nums"
        data-testid="image-onion-opacity"
      >
        {opacity}%
      </span>
    </div>
  )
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

/**
 * Overlay stage for swipe/onion/difference modes. The stage box is measured with
 * a ResizeObserver and the comparison wrapper is sized explicitly to the fitted
 * "before" image: percentage max-heights cannot resolve against the auto-height
 * flex wrapper, which previously let the before image overflow horizontally
 * scaled while the after image letterboxed inside it.
 */
function OverlayStage({
  cursorClass,
  dimensions,
  interactions,
  mode,
  newImage,
  newImageRef,
  newViewportRef,
  oldImage,
  oldImageRef,
  onImageError,
  onImageLoad,
  onionOpacity,
  onSliderPositionChange,
  pan,
  path,
  sliderPosition,
  transformStyle,
  viewportClassName,
  zoom,
}: StageBaseProps & {
  mode: Exclude<ImageComparisonMode, 'side-by-side'>
  newImage: LoadedImage
  oldImage: LoadedImage
}) {
  const sliderDragRef = useRef(false)
  const wrapperRef = useRef<HTMLDivElement | null>(null)
  const [contentNode, setContentNode] = useState<HTMLDivElement | null>(null)
  const [contentSize, setContentSize] = useState({ height: 0, width: 0 })

  useEffect(() => {
    if (!contentNode || typeof ResizeObserver === 'undefined') return undefined
    const observer = new ResizeObserver((entries) => {
      const entry = entries.at(0)
      if (entry && entry.contentRect.width > 0 && entry.contentRect.height > 0) {
        setContentSize({ height: entry.contentRect.height, width: entry.contentRect.width })
      }
    })
    observer.observe(contentNode)
    return () => observer.disconnect()
  }, [contentNode])

  const fittedBox = useMemo(() => {
    const oldDimensions = dimensions.old
    if (!oldDimensions) return null
    if (contentSize.width <= 0 || contentSize.height <= 0) return null
    const scale = Math.min(
      contentSize.width / oldDimensions.width,
      contentSize.height / oldDimensions.height,
      1,
    )
    return {
      height: Math.max(1, Math.floor(oldDimensions.height * scale)),
      width: Math.max(1, Math.floor(oldDimensions.width * scale)),
    }
  }, [contentSize.height, contentSize.width, dimensions.old])

  const swipeGeometry = useMemo(() => {
    if (!fittedBox || contentSize.width <= 0 || contentSize.height <= 0) return null
    const stageW = contentSize.width + STAGE_PADDING_PX * 2
    const stageH = contentSize.height + STAGE_PADDING_PX * 2
    const scaledW = fittedBox.width * zoom
    const scaledH = fittedBox.height * zoom
    const imgLeft = stageW / 2 + pan.x - scaledW / 2
    const imgTop = stageH / 2 + pan.y - scaledH / 2

    const visibleLeft = Math.max(0, imgLeft)
    const visibleRight = Math.min(stageW, imgLeft + scaledW)
    const visibleTop = Math.max(0, imgTop)
    const visibleBottom = Math.min(stageH, imgTop + scaledH)

    const desiredX = imgLeft + (sliderPosition / 100) * scaledW
    const seamX = Math.min(visibleRight, Math.max(visibleLeft, desiredX))
    const effectivePercent = scaledW > 0 ? ((seamX - imgLeft) / scaledW) * 100 : sliderPosition

    return {
      effectivePercent,
      lineHeight: Math.max(0, visibleBottom - visibleTop),
      lineTop: visibleTop,
      seamX,
    }
  }, [contentSize.height, contentSize.width, fittedBox, pan.x, pan.y, sliderPosition, zoom])

  const effectiveSliderPosition = swipeGeometry?.effectivePercent ?? sliderPosition

  const updateSliderFromClientX = (clientX: number) => {
    const rect = wrapperRef.current?.getBoundingClientRect()
    if (!rect || rect.width <= 0) return
    const percent = ((clientX - rect.left) / rect.width) * 100
    onSliderPositionChange(Math.min(100, Math.max(0, percent)))
  }

  const handleSliderPointerDown = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (event.button !== 0) return
    event.preventDefault()
    event.stopPropagation()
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

  const handleSliderKeyDown = (event: ReactKeyboardEvent<HTMLButtonElement>) => {
    const step = event.shiftKey ? 10 : 1
    switch (event.key) {
      case 'ArrowDown':
      case 'ArrowLeft':
        event.preventDefault()
        onSliderPositionChange(Math.max(0, effectiveSliderPosition - step))
        break
      case 'ArrowRight':
      case 'ArrowUp':
        event.preventDefault()
        onSliderPositionChange(Math.min(100, effectiveSliderPosition + step))
        break
      case 'End':
        event.preventDefault()
        onSliderPositionChange(100)
        break
      case 'Home':
        event.preventDefault()
        onSliderPositionChange(0)
        break
    }
  }

  return (
    <div
      className={cn(viewportClassName, cursorClass, 'touch-none select-none')}
      data-testid={`image-overlay-${mode}`}
      onClick={interactions.onClick}
      onDoubleClick={interactions.onDoubleClick}
      onPointerCancel={interactions.onPointerCancel}
      onPointerDown={interactions.onPointerDown}
      onPointerMove={interactions.onPointerMove}
      onPointerUp={interactions.onPointerUp}
      ref={newViewportRef}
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
      <div
        className="flex h-full w-full items-center justify-center overflow-hidden p-4"
        ref={setContentNode}
      >
        <div
          className={cn(
            'relative flex items-center justify-center',
            fittedBox === null && 'max-h-full max-w-full',
          )}
          data-testid="image-overlay-stage"
          ref={wrapperRef}
          style={{
            height: fittedBox?.height,
            width: fittedBox?.width,
            ...transformStyle,
            ...(mode === 'difference' ? DIFFERENCE_WRAPPER_STYLE : undefined),
          }}
        >
          <ViewportImage
            alt={`Before version of ${path}`}
            imageRef={oldImageRef}
            onError={onImageError}
            onLoad={(event) => onImageLoad('old', event)}
            src={oldImage.url}
            testId="image-old"
          />
          <ViewportImage
            alt={`After version of ${path}`}
            className="absolute inset-0 h-full w-full object-contain"
            imageRef={newImageRef}
            onError={onImageError}
            onLoad={(event) => onImageLoad('new', event)}
            src={newImage.url}
            style={overlayImageStyle(mode, effectiveSliderPosition, onionOpacity)}
            testId="image-new"
          />
        </div>
      </div>

      {mode === 'swipe' && (
        <div className="pointer-events-none absolute inset-0 z-20">
          <div
            className="bg-background pointer-events-none absolute w-0.5 -translate-x-1/2 shadow-[0_0_0_1px_rgba(0,0,0,0.35)]"
            data-testid="image-swipe-divider"
            style={{
              height: swipeGeometry ? `${swipeGeometry.lineHeight}px` : '100%',
              left: swipeGeometry ? `${swipeGeometry.seamX}px` : `${sliderPosition}%`,
              top: swipeGeometry ? `${swipeGeometry.lineTop}px` : 0,
            }}
          />
          <button
            aria-label="Swipe position"
            aria-valuemax={100}
            aria-valuemin={0}
            aria-valuenow={Math.round(effectiveSliderPosition)}
            className="bg-background text-foreground border-border pointer-events-auto absolute top-1/2 flex h-9 w-6 -translate-x-1/2 -translate-y-1/2 cursor-ew-resize items-center justify-center rounded-full border shadow-md"
            data-testid="image-swipe-handle"
            onKeyDown={handleSliderKeyDown}
            onPointerCancel={handleSliderPointerEnd}
            onPointerDown={handleSliderPointerDown}
            onPointerMove={handleSliderPointerMove}
            onPointerUp={handleSliderPointerEnd}
            role="slider"
            style={{
              left: swipeGeometry ? `${swipeGeometry.seamX}px` : `${sliderPosition}%`,
            }}
            type="button"
          >
            <GripVertical className="h-3.5 w-3.5" />
          </button>
        </div>
      )}
    </div>
  )
}

function PaneLabel({ side }: { side: ImageSide }) {
  return (
    <span className="bg-background/85 text-foreground absolute top-2 left-2 z-10 rounded px-1.5 py-0.5 text-[10px] font-semibold uppercase shadow-sm">
      {side === 'old' ? 'Before' : 'After'}
    </span>
  )
}

function PanePlaceholder({
  side,
  viewportClassName,
}: {
  side: ImageSide
  viewportClassName: string
}) {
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
        className={cn(viewportClassName, 'flex items-center justify-center')}
        style={CHECKERBOARD_STYLE}
      >
        <Loader2 className="text-muted-foreground h-3.5 w-3.5 animate-spin" />
      </div>
    </div>
  )
}

function SideBySideView({
  cursorClass,
  interactions,
  needsNew,
  needsOld,
  newImage,
  newImageRef,
  newSideLoading,
  newViewportRef,
  oldImage,
  oldImageRef,
  oldSideLoading,
  oldViewportRef,
  onImageError,
  onImageLoad,
  path,
  transformStyle,
  viewportClassName,
}: StageBaseProps) {
  const showOldPane = Boolean(oldImage) || (needsOld && oldSideLoading)
  const showNewPane = Boolean(newImage) || (needsNew && newSideLoading)
  const isFullscreen = viewportClassName === FULLSCREEN_VIEWPORT_CLASS

  return (
    <div
      className={cn(
        'grid grid-cols-1',
        showOldPane && showNewPane && 'md:grid-cols-2',
        isFullscreen && 'min-h-0 flex-1',
        isFullscreen && showOldPane && showNewPane && 'grid-rows-2 md:grid-rows-1',
      )}
      data-testid="image-side-by-side"
    >
      {oldImage && (
        <div
          className={cn(
            'border-border/40 relative min-w-0 border-b md:border-r md:border-b-0',
            isFullscreen && 'flex min-h-0 flex-col',
          )}
        >
          <PaneLabel side="old" />
          <div
            className={cn(viewportClassName, cursorClass, 'touch-none select-none')}
            data-testid="image-viewport-old"
            onClick={interactions.onClick}
            onDoubleClick={interactions.onDoubleClick}
            onPointerCancel={interactions.onPointerCancel}
            onPointerDown={interactions.onPointerDown}
            onPointerMove={interactions.onPointerMove}
            onPointerUp={interactions.onPointerUp}
            ref={oldViewportRef}
            style={CHECKERBOARD_STYLE}
          >
            <div className="flex h-full w-full items-center justify-center overflow-hidden p-4">
              <ViewportImage
                alt={`Before version of ${path}`}
                imageRef={oldImageRef}
                onError={onImageError}
                onLoad={(event) => onImageLoad('old', event)}
                src={oldImage.url}
                style={transformStyle}
                testId="image-old"
              />
            </div>
          </div>
        </div>
      )}
      {!oldImage && needsOld && oldSideLoading && (
        <PanePlaceholder side="old" viewportClassName={viewportClassName} />
      )}
      {newImage && (
        <div
          className={cn(
            'border-border/40 relative min-w-0',
            isFullscreen && 'flex min-h-0 flex-col',
          )}
        >
          <PaneLabel side="new" />
          <div
            className={cn(viewportClassName, cursorClass, 'touch-none select-none')}
            data-testid="image-viewport-new"
            onClick={interactions.onClick}
            onDoubleClick={interactions.onDoubleClick}
            onPointerCancel={interactions.onPointerCancel}
            onPointerDown={interactions.onPointerDown}
            onPointerMove={interactions.onPointerMove}
            onPointerUp={interactions.onPointerUp}
            ref={newViewportRef}
            style={CHECKERBOARD_STYLE}
          >
            <div className="flex h-full w-full items-center justify-center overflow-hidden p-4">
              <ViewportImage
                alt={`After version of ${path}`}
                imageRef={newImageRef}
                onError={onImageError}
                onLoad={(event) => onImageLoad('new', event)}
                src={newImage.url}
                style={transformStyle}
                testId="image-new"
              />
            </div>
          </div>
        </div>
      )}
      {!newImage && needsNew && newSideLoading && (
        <PanePlaceholder side="new" viewportClassName={viewportClassName} />
      )}
    </div>
  )
}

function viewportCursorClass(zoom: number, isDragging: boolean): string {
  return zoom > MIN_ZOOM ? (isDragging ? 'cursor-grabbing' : 'cursor-grab') : 'cursor-zoom-in'
}

function ViewportImage({
  alt,
  className = 'max-h-full max-w-full object-contain',
  imageRef,
  onError,
  onLoad,
  src,
  style,
  testId,
}: ViewportImageProps) {
  return (
    <img
      alt={alt}
      className={cn('block select-none', className)}
      data-testid={testId}
      draggable={false}
      onError={onError}
      onLoad={onLoad}
      ref={imageRef}
      src={src}
      style={style}
    />
  )
}

function ZoomControls({
  badgeTestId = 'image-zoom-badge',
  zoomApi,
}: {
  badgeTestId?: string
  zoomApi: ReturnType<typeof useImageZoom>
}) {
  const { atDefault, resetView, zoom, zoomIn, zoomOut, zoomPercent } = zoomApi
  return (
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
        data-testid={badgeTestId}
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
  )
}
