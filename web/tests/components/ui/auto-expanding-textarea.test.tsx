import type * as React from 'react'

import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import { AutoExpandingTextarea } from '@/components/ui/auto-expanding-textarea'

function ControlledTextarea({ initial = 'line' }: { initial?: string }) {
  const [value, setValue] = useState(initial)
  return (
    <AutoExpandingTextarea
      aria-label="Note"
      onChange={(event) => setValue(event.target.value)}
      value={value}
    />
  )
}

describe('AutoExpandingTextarea', () => {
  beforeEach(() => {
    Object.defineProperty(HTMLTextAreaElement.prototype, 'scrollHeight', {
      configurable: true,
      get() {
        const lines = Math.max(1, (this as HTMLTextAreaElement).value.split('\n').length)
        return lines * 36
      },
    })
  })

  afterEach(() => {
    delete (HTMLTextAreaElement.prototype as { scrollHeight?: number }).scrollHeight
    vi.restoreAllMocks()
  })

  it('starts at a single-line height', () => {
    render(<AutoExpandingTextarea aria-label="Note" defaultValue="one line" />)

    const textarea = screen.getByLabelText('Note')
    expect(textarea).toHaveClass('min-h-[36px]')
    expect(textarea.style.height).toBe('36px')
    expect(textarea.style.overflowY).toBe('hidden')
  })

  it('expands when the value spans multiple lines', () => {
    const { rerender } = render(<AutoExpandingTextarea aria-label="Note" value="one line" />)
    const textarea = screen.getByLabelText('Note')
    expect(textarea.style.height).toBe('36px')

    rerender(<AutoExpandingTextarea aria-label="Note" value={'one line\ntwo lines\nthree lines'} />)
    expect(textarea.style.height).toBe('108px')
    expect(textarea.style.overflowY).toBe('hidden')
  })

  it('expands while typing without a value prop', async () => {
    render(<AutoExpandingTextarea aria-label="Note" defaultValue="one line" />)
    const textarea = screen.getByLabelText('Note')
    expect(textarea.style.height).toBe('36px')

    fireEvent.change(textarea, { target: { value: 'one\ntwo\nthree' } })

    expect(textarea.style.height).toBe('108px')
    expect(textarea.style.overflowY).toBe('hidden')
  })

  it('caps the desktop height and enables scrolling beyond it', () => {
    render(<AutoExpandingTextarea aria-label="Note" value={'1\n2\n3\n4\n5\n6'} />)

    const textarea = screen.getByLabelText('Note')
    expect(textarea.style.height).toBe('160px')
    expect(textarea.style.maxHeight).toBe('160px')
    expect(textarea.style.overflowY).toBe('auto')
  })

  it('caps the mobile height at a lower limit', () => {
    vi.spyOn(window, 'matchMedia').mockImplementation(
      (query) =>
        ({
          addEventListener: vi.fn(),
          dispatchEvent: vi.fn(),
          matches: query === '(max-width: 639px)',
          media: query,
          onchange: null,
          removeEventListener: vi.fn(),
        }) as unknown as MediaQueryList,
    )

    render(<AutoExpandingTextarea aria-label="Note" value={'1\n2\n3\n4\n5\n6'} />)

    const textarea = screen.getByLabelText('Note')
    expect(textarea.style.height).toBe('120px')
    expect(textarea.style.maxHeight).toBe('120px')
    expect(textarea.style.overflowY).toBe('auto')
  })

  it('inserts a newline at the cursor for ctrl+return', () => {
    render(<ControlledTextarea initial="line" />)
    const textarea = screen.getByLabelText<HTMLTextAreaElement>('Note')
    textarea.setSelectionRange(2, 2)

    fireEvent.keyDown(textarea, { ctrlKey: true, key: 'Enter' })

    expect(textarea).toHaveValue('li\nne')
  })

  it('delivers a genuine change event for ctrl+return', () => {
    const onChange = vi.fn((event: React.ChangeEvent<HTMLTextAreaElement>) => {
      expect(event.type).toBe('change')
      expect(typeof event.preventDefault).toBe('function')
      expect(typeof event.stopPropagation).toBe('function')
      expect(typeof event.persist).toBe('function')
      event.preventDefault()
      event.stopPropagation()
      event.persist()
    })
    render(<AutoExpandingTextarea aria-label="Note" onChange={onChange} value="line" />)
    const textarea = screen.getByLabelText<HTMLTextAreaElement>('Note')
    textarea.setSelectionRange(2, 2)

    fireEvent.keyDown(textarea, { ctrlKey: true, key: 'Enter' })

    expect(onChange).toHaveBeenCalledTimes(1)
  })

  it('inserts a newline at the cursor for cmd+return', () => {
    render(<ControlledTextarea initial="line" />)
    const textarea = screen.getByLabelText<HTMLTextAreaElement>('Note')
    textarea.setSelectionRange(2, 2)

    fireEvent.keyDown(textarea, { key: 'Enter', metaKey: true })

    expect(textarea).toHaveValue('li\nne')
  })

  it('inserts a newline for plain return', async () => {
    const user = userEvent.setup()
    render(<ControlledTextarea initial="line" />)
    const textarea = screen.getByLabelText<HTMLTextAreaElement>('Note')
    textarea.focus()
    textarea.setSelectionRange(4, 4)

    await user.keyboard('{Enter}')

    expect(textarea).toHaveValue('line\n')
  })
})
