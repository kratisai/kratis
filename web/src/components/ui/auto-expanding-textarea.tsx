import * as React from 'react'

import { cn } from '@/lib/utils'

const MIN_HEIGHT = 36
const MOBILE_MAX_HEIGHT = 120
const DESKTOP_MAX_HEIGHT = 160
const MOBILE_QUERY = '(max-width: 639px)'

function currentMaxHeight(): number {
  if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') {
    return DESKTOP_MAX_HEIGHT
  }
  return window.matchMedia(MOBILE_QUERY).matches ? MOBILE_MAX_HEIGHT : DESKTOP_MAX_HEIGHT
}

function AutoExpandingTextarea({
  className,
  onChange,
  onKeyDown,
  value,
  ...props
}: React.ComponentProps<'textarea'>) {
  const textareaRef = React.useRef<HTMLTextAreaElement>(null)

  const resize = React.useCallback((element?: HTMLTextAreaElement | null) => {
    const textarea = element ?? textareaRef.current
    if (!textarea) return
    const maxHeight = currentMaxHeight()
    textarea.style.height = 'auto'
    const contentHeight = textarea.scrollHeight
    const nextHeight = Math.min(Math.max(contentHeight, MIN_HEIGHT), maxHeight)
    textarea.style.height = `${nextHeight}px`
    textarea.style.maxHeight = `${maxHeight}px`
    textarea.style.overflowY = contentHeight > maxHeight ? 'auto' : 'hidden'
  }, [])

  React.useLayoutEffect(() => {
    resize()
  }, [resize, value])

  const handleChange = (event: React.ChangeEvent<HTMLTextAreaElement>) => {
    onChange?.(event)
    resize(event.currentTarget)
  }

  React.useEffect(() => {
    if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return
    const query = window.matchMedia(MOBILE_QUERY)
    const handleResize = () => resize()
    query.addEventListener?.('change', handleResize)
    window.addEventListener('resize', handleResize)
    return () => {
      query.removeEventListener?.('change', handleResize)
      window.removeEventListener('resize', handleResize)
    }
  }, [resize])

  const handleKeyDown = (event: React.KeyboardEvent<HTMLTextAreaElement>) => {
    onKeyDown?.(event)
    if (event.defaultPrevented) return
    if (event.key !== 'Enter' || !(event.ctrlKey || event.metaKey)) return

    event.preventDefault()
    const textarea = event.currentTarget
    const start = textarea.selectionStart ?? textarea.value.length
    const end = textarea.selectionEnd ?? start
    const nextValue = `${textarea.value.slice(0, start)}\n${textarea.value.slice(end)}`
    const valueSetter = Object.getOwnPropertyDescriptor(
      HTMLTextAreaElement.prototype,
      'value',
    )?.set
    if (valueSetter) {
      valueSetter.call(textarea, nextValue)
    } else {
      textarea.value = nextValue
    }
    textarea.dispatchEvent(new Event('input', { bubbles: true }))

    const caret = start + 1
    const restoreCaret = () => {
      textarea.setSelectionRange(caret, caret)
      resize(textarea)
    }
    if (typeof requestAnimationFrame === 'function') {
      requestAnimationFrame(restoreCaret)
    } else {
      restoreCaret()
    }
  }

  return (
    <textarea
      ref={textareaRef}
      data-slot="auto-expanding-textarea"
      className={cn(
        'border-input placeholder:text-muted-foreground focus-visible:border-ring focus-visible:ring-ring/50 aria-invalid:ring-destructive/20 dark:aria-invalid:ring-destructive/40 aria-invalid:border-destructive flex min-h-[36px] w-full resize-none rounded-md border bg-transparent px-3 py-1.5 text-base shadow-xs transition-[color,box-shadow] outline-none focus-visible:ring-[3px] disabled:cursor-not-allowed disabled:opacity-50 md:text-sm dark:bg-input/30',
        className,
      )}
      onChange={handleChange}
      onKeyDown={handleKeyDown}
      value={value}
      {...props}
    />
  )
}

export { AutoExpandingTextarea }
