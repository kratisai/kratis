import { ChevronLeft, ChevronRight } from 'lucide-react'
import { type KeyboardEvent, useEffect, useState } from 'react'

import type { ActivityAttachment } from '@/types/execution-activity-types'

import { MarkdownMessage } from '@/components/chat/markdown-message'
import { Button } from '@/components/ui/button'
import { Dialog, DialogContent, DialogHeader, DialogTitle } from '@/components/ui/dialog'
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
  const [isMaximized, setIsMaximized] = useState(false)
  const [markdownBody, setMarkdownBody] = useState<null | string>(null)
  const viewUrl = current.viewUrl
  const hasPaging = items.length > 1
  const title = current.title ?? 'Attachment'

  useEffect(() => {
    if (!open) setIsMaximized(false)
  }, [open])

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
          <DialogHeader>
            <DialogTitle className="truncate pr-8 text-left">{title}</DialogTitle>
          </DialogHeader>
          <div className="group/stage relative flex min-h-0 flex-1 overflow-auto rounded bg-black/40">
            {viewUrl ? (
              <button
                aria-label={isMaximized ? 'Fit image to screen' : 'Maximize image'}
                className={cn(
                  'm-auto block rounded focus-visible:ring-2 focus-visible:outline-none',
                  isMaximized ? 'cursor-zoom-out' : 'cursor-zoom-in',
                )}
                onClick={() => setIsMaximized((value) => !value)}
                type="button"
              >
                <img
                  alt={title}
                  className={cn(
                    'rounded object-contain',
                    isMaximized
                      ? 'h-[calc(95dvh-10rem)] w-[calc(95vw-3rem)]'
                      : 'max-h-[calc(95dvh-10rem)] max-w-[calc(95vw-3rem)]',
                  )}
                  data-maximized={isMaximized}
                  src={viewUrl}
                />
              </button>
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
              {isMaximized
                ? 'Click the image to fit it to the screen'
                : 'Click the image to maximize it'}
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
