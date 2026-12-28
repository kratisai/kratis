import type { ReactNode } from 'react'

import { cn } from '@/lib/utils'

/**
 * One card shell, four accents. Every hue carries a `dark:` pair because the
 * app switches themes through an explicit `.dark` class, not a media query.
 */
export const ACTIVITY_ACCENTS = {
  image: {
    bar: 'bg-sky-500/70',
    chip: 'border-sky-500/40 bg-sky-500/5 dark:bg-sky-500/10',
    icon: 'text-sky-600 dark:text-sky-400',
  },
  markdown: {
    bar: 'bg-amber-500/70',
    chip: 'border-amber-500/40 bg-amber-500/5 dark:bg-amber-500/10',
    icon: 'text-amber-600 dark:text-amber-400',
  },
  plan: {
    bar: 'bg-cyan-500/70',
    chip: 'border-cyan-500/40 bg-cyan-500/5 dark:bg-cyan-500/10',
    icon: 'text-cyan-600 dark:text-cyan-400',
  },
  preview: {
    bar: 'bg-violet-500/70',
    chip: 'border-violet-500/40 bg-violet-500/5 dark:bg-violet-500/10',
    icon: 'text-violet-600 dark:text-violet-400',
  },
  publish: {
    bar: 'bg-green-500/70',
    chip: 'border-green-500/40 bg-green-500/5 dark:bg-green-500/10',
    icon: 'text-green-500',
  },
  question: {
    bar: 'bg-blue-500',
    chip: 'border-blue-500/40 bg-blue-500/10 dark:bg-blue-500/15',
    icon: 'text-blue-600 dark:text-blue-400',
  },
} as const

export type ActivityAccent = keyof typeof ACTIVITY_ACCENTS

/** Small tinted strip used for counters ("8 images") and the preview URL pill. */
export function AccentChip({
  accent,
  children,
  className,
}: {
  accent: ActivityAccent
  children: ReactNode
  className?: string
}) {
  return (
    <span
      className={cn(
        'border-border/60 text-muted-foreground shrink-0 rounded border px-1.5 py-0.5 text-[11px]',
        ACTIVITY_ACCENTS[accent].chip,
        className,
      )}
    >
      {children}
    </span>
  )
}

/** A 2px rule on the card's leading edge; purely decorative, so it is `aria-hidden`. */
export function AccentRule({ accent }: { accent: ActivityAccent }) {
  return (
    <span
      aria-hidden
      className={cn('absolute inset-y-0 left-0 w-0.5', ACTIVITY_ACCENTS[accent].bar)}
    />
  )
}
