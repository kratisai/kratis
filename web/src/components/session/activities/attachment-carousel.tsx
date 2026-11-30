import { ExternalLink, FileText, Maximize2 } from 'lucide-react'

import type { ActivityAttachment } from '@/types/execution-activity-types'

import {
  Carousel,
  CarouselContent,
  CarouselItem,
  CarouselNext,
  CarouselPrevious,
} from '@/components/ui/carousel'
import { cn } from '@/lib/utils'

/** Revealed on hover or keyboard focus, hidden again when Embla marks the end reached (D5). */
const HOVER_CHEVRON =
  'h-6 w-6 border-0 bg-background/80 opacity-0 shadow-sm transition-opacity ' +
  'group-hover/strip:opacity-100 focus-visible:opacity-100 disabled:opacity-0'

interface AttachmentGroupProps {
  items: ActivityAttachment[]
  onOpen: (index: number) => void
}

/** A filmstrip of same-kind images; any member count works because the strip scrolls. */
export function AttachmentImageStrip({ items, onOpen }: AttachmentGroupProps) {
  return (
    <Carousel
      aria-label="Published images"
      className="group/strip w-full"
      opts={{ align: 'start', containScroll: 'trimSnaps' }}
    >
      <CarouselContent className="-ml-2">
        {items.map((item, index) => {
          const title = attachmentTitle(item)
          return (
            <CarouselItem className="w-36 basis-auto pl-2" key={item.id}>
              <button
                aria-label={`Open image ${index + 1}: ${title}`}
                className="border-border hover:border-primary/50 group relative block w-36 cursor-pointer overflow-hidden rounded border text-left"
                onClick={() => onOpen(index)}
                type="button"
              >
                {item.viewUrl ? (
                  <img
                    alt={title}
                    className="h-24 w-36 object-cover"
                    loading="lazy"
                    src={item.viewUrl}
                  />
                ) : null}
                <span className="bg-background/80 text-muted-foreground absolute top-1 right-1 rounded p-1 opacity-0 shadow-sm transition-opacity group-hover:opacity-100">
                  <Maximize2 className="h-3 w-3" />
                </span>
              </button>
            </CarouselItem>
          )
        })}
      </CarouselContent>
      <CarouselPrevious
        aria-label="Previous image"
        className={cn(HOVER_CHEVRON, 'left-0')}
        variant="ghost"
      />
      <CarouselNext
        aria-label="Next image"
        className={cn(HOVER_CHEVRON, 'right-0')}
        variant="ghost"
      />
    </Carousel>
  )
}

/** Same-kind markdown files as compact rows that open the shared markdown dialog. */
export function AttachmentMarkdownList({ items, onOpen }: AttachmentGroupProps) {
  return (
    <ul className="divide-border/50 divide-y">
      {items.map((item, index) => {
        const title = attachmentTitle(item)
        return (
          <li key={item.id}>
            <button
              aria-label={`Open file ${index + 1}: ${title}`}
              className="hover:bg-muted/50 flex w-full min-w-0 items-center gap-1.5 rounded py-1 text-left"
              onClick={() => onOpen(index)}
              type="button"
            >
              <FileText className="h-3 w-3 shrink-0 text-amber-600 dark:text-amber-400" />
              <span className="min-w-0 flex-1 truncate">{title}</span>
              <ExternalLink className="text-muted-foreground h-3 w-3 shrink-0" />
            </button>
          </li>
        )
      })}
    </ul>
  )
}

export function attachmentTitle(attachment: ActivityAttachment): string {
  return attachment.title ?? 'Untitled attachment'
}
