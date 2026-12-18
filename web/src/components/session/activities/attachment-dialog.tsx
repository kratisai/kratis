import { ChevronLeft, ChevronRight, RotateCcw, ZoomIn, ZoomOut } from 'lucide-react'
import { type KeyboardEvent, useEffect, useState } from 'react'

import type { ActivityAttachment } from '@/types/execution-activity-types'

import { MarkdownMessage } from '@/components/chat/markdown-message'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog'
import { MAX_ZOOM, MIN_ZOOM, useImageZoom } from '@/hooks/use-image-zoom'
import { cn } from '@/lib/utils'

export interface AttachmentDialogProps {
  index: number
  items: ActivityAttachment[]
  onIndexChange: (index: number) => void
  onOpenChange: (open: boolean) => void
  open: boolean
}

/**
 * One dialog for a lone attachment and for every member of a group, so paging
 * controls appear only when there is something to page through.
 */
export function AttachmentDialog({
  index,
  items,
  onIndexChange,
  onOpenChange,
  open,
}: AttachmentDialogProps) {
  const current = items[index]
  const isImage = current.kind === 'image'
  const [markdownBody, setMarkdownBody] = useState<null | string>(null)
  const viewUrl = current.viewUrl
  const hasPaging = items.length > 1
  const title = current.title ?? 'Attachment'

  const {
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
    zoomPercent,
  } = useImageZoom({ enabled: isImage && open && Boolean(viewUrl) })

  useEffect(() => {
    resetView()
  }, [index, open, resetView])

  useEffect(() => {
    if (!open || isImage || !viewUrl) return
    let cancelled = false
    setMarkdownBody(null)
    fetch(viewUrl)
      .then((response) => (response.ok ? response.text() : null))
      .then((text) => {
        if (!cancelled) setMarkdownBody(text)
      })
      .catch(() => {
        if (!cancelled) setMarkdownBody(null)
      })
    return () => {
      cancelled = true
    }
  }, [open, isImage, viewUrl])

  const goTo = (next: number) => {
    if (next < 0 || next >= items.length) return
    onIndexChange(next)
  }

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const hasCommandModifier = event.ctrlKey || event.metaKey || event.altKey
    if (isImage && !hasCommandModifier) {
      switch (event.key) {
        case '0':
          event.preventDefault()
          resetView()
          return
        case '+':
        case '=':
          event.preventDefault()
          zoomIn()
          return
        case '-':
        case '_':
          event.preventDefault()
          zoomOut()
          return
      }
    }

    const hasNavigationModifier = hasCommandModifier || event.shiftKey
    if (isImage && zoom > MIN_ZOOM && !hasNavigationModifier) return
    switch (event.key) {
      case 'ArrowLeft':
        event.preventDefault()
        goTo(index - 1)
        break
      case 'ArrowRight':
        event.preventDefault()
        goTo(index + 1)
        break
      case 'End':
        event.preventDefault()
        goTo(items.length - 1)
        break
      case 'Home':
        event.preventDefault()
        goTo(0)
        break
    }
  }

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      {isImage ? (
        <DialogContent
          className="flex h-[95dvh] max-h-[95dvh] w-[95vw] max-w-[95vw] flex-col gap-2 overflow-hidden p-4 sm:max-w-[95vw]"
          onKeyDown={onKeyDown}
        >
          <DialogHeader className="flex shrink-0 flex-row items-center justify-between gap-2 pr-8 text-left">
            <DialogTitle className="min-w-0 truncate">{title}</DialogTitle>
            {viewUrl ? (
              <ZoomToolbar
                atDefault={atDefault}
                onReset={resetView}
                onZoomIn={zoomIn}
                onZoomOut={zoomOut}
                percent={zoomPercent}
                zoom={zoom}
              />
            ) : null}
          </DialogHeader>
          <div
            className={cn(
              'group/stage relative flex min-h-0 flex-1 touch-none overflow-hidden rounded bg-black/40',
              zoom <= MIN_ZOOM ? 'cursor-zoom-in' : isDragging ? 'cursor-grabbing' : 'cursor-grab',
            )}
            data-testid="attachment-viewport"
            onDoubleClick={handleDoubleClick}
            onPointerCancel={handlePointerEnd}
            onPointerDown={handlePointerDown}
            onPointerMove={handlePointerMove}
            onPointerUp={handlePointerEnd}
            ref={setViewportElement}
          >
            {viewUrl ? (
              <img
                alt={title}
                className="m-auto block max-h-full max-w-full rounded object-contain select-none"
                draggable={false}
                ref={imageRef}
                src={viewUrl}
                style={{
                  transform: `translate3d(${pan.x}px, ${pan.y}px, 0) scale(${zoom})`,
                }}
              />
            ) : null}
            {hasPaging ? (
              <>
                <DialogChevron
                  disabled={index === 0}
                  label="Previous image"
                  onClick={() => goTo(index - 1)}
                  side="left"
                />
                <DialogChevron
                  disabled={index === items.length - 1}
                  label="Next image"
                  onClick={() => goTo(index + 1)}
                  side="right"
                />
              </>
            ) : null}
          </div>
          <p aria-live="polite" className="text-muted-foreground text-center text-xs">
            {hasPaging ? `Image ${index + 1} of ${items.length}` : null}
            <span className="block">
              {zoom > MIN_ZOOM ? 'Drag to pan · Double-click to reset' : 'Double-click to zoom'}
            </span>
          </p>
        </DialogContent>
      ) : (
        <DialogContent className="sm:max-w-2xl" onKeyDown={onKeyDown}>
          <DialogHeader>
            <DialogTitle>{title}</DialogTitle>
          </DialogHeader>
          {markdownBody ? (
            <div className="text-foreground max-h-[70vh] overflow-y-auto text-sm">
              <MarkdownMessage content={markdownBody} />
            </div>
          ) : (
            <p className="text-muted-foreground">Could not load attachment content.</p>
          )}
        </DialogContent>
      )}
    </Dialog>
  )
}

function DialogChevron({
  disabled,
  label,
  onClick,
  side,
}: {
  disabled: boolean
  label: string
  onClick: () => void
  side: 'left' | 'right'
}) {
  const Icon = side === 'left' ? ChevronLeft : ChevronRight
  return (
    <Button
      aria-label={label}
      className={cn(
        'bg-background/70 hover:bg-background absolute top-1/2 h-8 w-8 -translate-y-1/2 rounded-full border-0 shadow-sm transition-opacity',
        'opacity-0 group-hover/stage:opacity-100 focus-visible:opacity-100 disabled:opacity-0',
        side === 'left' ? 'left-2' : 'right-2',
      )}
      disabled={disabled}
      onClick={onClick}
      size="icon"
      type="button"
      variant="ghost"
    >
      <Icon className="h-4 w-4" />
    </Button>
  )
}

function ZoomToolbar({
  atDefault,
  onReset,
  onZoomIn,
  onZoomOut,
  percent,
  zoom,
}: {
  atDefault: boolean
  onReset: () => void
  onZoomIn: () => void
  onZoomOut: () => void
  percent: number
  zoom: number
}) {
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
        onClick={onZoomOut}
        size="icon"
        type="button"
        variant="ghost"
      >
        <ZoomOut className="h-3.5 w-3.5" />
      </Button>
      <button
        aria-label={`Zoom level ${percent}%, click to reset`}
        className="text-foreground hover:bg-muted min-w-12 rounded px-1.5 py-1 text-xs font-medium tabular-nums"
        onClick={onReset}
        title="Reset zoom"
        type="button"
      >
        <span aria-live="polite">{percent}%</span>
      </button>
      <Button
        aria-label="Zoom in"
        className="h-7 w-7"
        disabled={zoom >= MAX_ZOOM}
        onClick={onZoomIn}
        size="icon"
        type="button"
        variant="ghost"
      >
        <ZoomIn className="h-3.5 w-3.5" />
      </Button>
      <Button
        aria-label="Reset zoom"
        className="h-7 w-7"
        disabled={atDefault}
        onClick={onReset}
        size="icon"
        type="button"
        variant="ghost"
      >
        <RotateCcw className="h-3.5 w-3.5" />
      </Button>
    </div>
  )
}
