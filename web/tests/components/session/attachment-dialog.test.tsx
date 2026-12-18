import { fireEvent } from '@testing-library/react'
import { useState } from 'react'
import { describe, expect, it, vi } from 'vitest'

import type { ActivityAttachment } from '@/types/execution-activity-types'

import { AttachmentDialog } from '@/components/session/activities/attachment-dialog'

import { addFetchHandler, setupFetchMock } from '../../support/test-fetch-mocks'
import { renderWithProviders, screen, waitFor } from '../../support/test-render'

interface AttachmentDialogHarnessProps {
  initialIndex?: number
  items: ActivityAttachment[]
}

function AttachmentDialogHarness({ initialIndex = 0, items }: AttachmentDialogHarnessProps) {
  const [open, setOpen] = useState(true)
  const [index, setIndex] = useState(initialIndex)

  return (
    <>
      <button onClick={() => setOpen(true)} type="button">
        Open dialog
      </button>
      <AttachmentDialog
        index={index}
        items={items}
        onIndexChange={setIndex}
        onOpenChange={setOpen}
        open={open}
      />
    </>
  )
}

function imageAttachment(id: string, title: string): ActivityAttachment {
  return {
    contentType: 'image/png',
    id,
    kind: 'image',
    title,
    viewUrl: `/attachments/${id}`,
  }
}

function markdownAttachment(id: string, title: string): ActivityAttachment {
  return {
    contentType: 'text/markdown',
    id,
    kind: 'markdown',
    title,
    viewUrl: `/attachments/${id}`,
  }
}

function renderDialog(items: ActivityAttachment[], initialIndex = 0) {
  return renderWithProviders(
    <AttachmentDialogHarness initialIndex={initialIndex} items={items} />,
  )
}

function setElementDimensions(element: Element, width: number, height: number) {
  Object.defineProperty(element, 'clientWidth', { configurable: true, value: width })
  Object.defineProperty(element, 'clientHeight', { configurable: true, value: height })
}

describe('AttachmentDialog', () => {
  setupFetchMock()

  it('renders an image attachment with the zoom toolbar in its default state', () => {
    renderDialog([imageAttachment('img-1', 'Shot 1')])

    const image = screen.getByAltText('Shot 1')
    expect(image).toHaveAttribute('src', '/attachments/img-1')
    expect(screen.getByRole('toolbar', { name: 'Image zoom controls' })).toBeInTheDocument()
    expect(screen.getByText('100%')).toHaveAttribute('aria-live', 'polite')
    expect(screen.getByRole('button', { name: 'Zoom in' })).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Zoom out' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Reset zoom' })).toBeDisabled()
    expect(screen.getByTestId('attachment-viewport')).toHaveClass('cursor-zoom-in')
  })

  it('increases zoom with the zoom in button up to 500%', async () => {
    const { user } = renderDialog([imageAttachment('img-1', 'Shot 1')])
    const zoomIn = screen.getByRole('button', { name: 'Zoom in' })

    await user.click(zoomIn)
    expect(screen.getByText('150%')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Zoom out' })).toBeEnabled()
    expect(screen.getByRole('button', { name: 'Reset zoom' })).toBeEnabled()

    for (let step = 0; step < 7; step += 1) {
      await user.click(zoomIn)
    }

    expect(screen.getByText('500%')).toBeInTheDocument()
    expect(zoomIn).toBeDisabled()
  })

  it('decreases zoom with the zoom out button down to 100%', async () => {
    const { user } = renderDialog([imageAttachment('img-1', 'Shot 1')])
    const zoomOut = screen.getByRole('button', { name: 'Zoom out' })

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByText('200%')).toBeInTheDocument()

    await user.click(zoomOut)
    expect(screen.getByText('150%')).toBeInTheDocument()

    await user.click(zoomOut)
    expect(screen.getByText('100%')).toBeInTheDocument()
    expect(zoomOut).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Reset zoom' })).toBeDisabled()
  })

  it('resets zoom with the reset button and the zoom percentage display', async () => {
    const { user } = renderDialog([imageAttachment('img-1', 'Shot 1')])

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByText('200%')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Reset zoom' }))
    expect(screen.getByText('100%')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByText('150%')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Zoom level 150%, click to reset' }))
    expect(screen.getByText('100%')).toBeInTheDocument()
  })

  it('toggles between fit and 200% on double click', () => {
    renderDialog([imageAttachment('img-1', 'Shot 1')])
    const image = screen.getByAltText('Shot 1')

    fireEvent.doubleClick(image)
    expect(screen.getByText('200%')).toBeInTheDocument()
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(2)' })

    fireEvent.doubleClick(image)
    expect(screen.getByText('100%')).toBeInTheDocument()
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1)' })
  })

  it('supports keyboard shortcuts for zoom in, zoom out, and reset', () => {
    renderDialog([imageAttachment('img-1', 'Shot 1')])
    const dialog = screen.getByRole('dialog')

    fireEvent.keyDown(dialog, { key: '+', shiftKey: true })
    expect(screen.getByText('150%')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { key: '=' })
    expect(screen.getByText('200%')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { key: '-' })
    expect(screen.getByText('150%')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { key: '_', shiftKey: true })
    expect(screen.getByText('100%')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { key: '+' })
    fireEvent.keyDown(dialog, { key: '0' })
    expect(screen.getByText('100%')).toBeInTheDocument()
  })

  it('zooms proportionally with the mouse wheel and prevents page scrolling', () => {
    renderDialog([imageAttachment('img-1', 'Shot 1')])
    const viewport = screen.getByTestId('attachment-viewport')

    const zoomInPrevented = !fireEvent.wheel(viewport, { deltaY: -100 })
    expect(zoomInPrevented).toBe(true)
    expect(screen.getByText('116%')).toBeInTheDocument()

    const zoomOutPrevented = !fireEvent.wheel(viewport, { deltaY: 10_000 })
    expect(zoomOutPrevented).toBe(true)
    expect(screen.getByText('100%')).toBeInTheDocument()
  })

  it('pans the zoomed image by dragging and clamps to the viewport bounds', async () => {
    const { user } = renderDialog([imageAttachment('img-1', 'Shot 1')])
    const viewport = screen.getByTestId('attachment-viewport')
    const image = screen.getByAltText('Shot 1')
    setElementDimensions(viewport, 800, 600)
    setElementDimensions(image, 800, 600)

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    const setPointerCapture = vi.spyOn(viewport, 'setPointerCapture')

    expect(viewport).toHaveClass('cursor-grab')
    fireEvent.pointerDown(viewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    expect(setPointerCapture).toHaveBeenCalledWith(1)
    expect(viewport).toHaveClass('cursor-grabbing')

    fireEvent.pointerMove(viewport, { clientX: 300, clientY: 150, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(200px, 50px, 0) scale(2)' })

    fireEvent.pointerMove(viewport, { clientX: 1000, clientY: 1000, pointerId: 1 })
    expect(image).toHaveStyle({ transform: 'translate3d(400px, 300px, 0) scale(2)' })

    fireEvent.pointerUp(viewport, { pointerId: 1 })
    expect(viewport).toHaveClass('cursor-grab')

    await user.click(screen.getByRole('button', { name: 'Zoom out' }))
    await user.click(screen.getByRole('button', { name: 'Zoom out' }))
    expect(image).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1)' })
  })

  it('does not toggle zoom when double clicking a pagination control', () => {
    renderDialog([imageAttachment('img-1', 'Shot 1'), imageAttachment('img-2', 'Shot 2')])

    fireEvent.doubleClick(screen.getByRole('button', { name: 'Next image' }))

    expect(screen.getByText('100%')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Reset zoom' })).toBeDisabled()
  })

  it('resets zoom when paging to another image', async () => {
    const { user } = renderDialog([
      imageAttachment('img-1', 'Shot 1'),
      imageAttachment('img-2', 'Shot 2'),
    ])

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByText('200%')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Next image' }))

    expect(await screen.findByText('Shot 2')).toBeInTheDocument()
    expect(screen.getByText('100%')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Zoom out' })).toBeDisabled()
  })

  it('navigates carousel items with arrows only when unzoomed or with a modifier', async () => {
    const { user } = renderDialog([
      imageAttachment('img-1', 'Shot 1'),
      imageAttachment('img-2', 'Shot 2'),
    ])
    const dialog = screen.getByRole('dialog')

    fireEvent.keyDown(dialog, { key: 'ArrowRight' })
    expect(await screen.findByText('Shot 2')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { key: 'ArrowLeft' })
    expect(await screen.findByText('Shot 1')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    fireEvent.keyDown(dialog, { key: 'ArrowRight' })
    expect(screen.getByText('Shot 1')).toBeInTheDocument()

    fireEvent.keyDown(dialog, { altKey: true, key: 'ArrowRight' })
    expect(await screen.findByText('Shot 2')).toBeInTheDocument()
    expect(screen.getByText('100%')).toBeInTheDocument()
  })

  it('resets zoom and pan when the dialog closes', async () => {
    const { user } = renderDialog([imageAttachment('img-1', 'Shot 1')])

    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    await user.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByText('200%')).toBeInTheDocument()

    await user.click(screen.getByRole('button', { name: 'Close' }))
    await waitFor(() => {
      expect(screen.queryByRole('dialog')).not.toBeInTheDocument()
    })

    await user.click(screen.getByRole('button', { name: 'Open dialog' }))
    expect(await screen.findByText('100%')).toBeInTheDocument()
    expect(screen.getByTestId('attachment-viewport')).toHaveClass('cursor-zoom-in')
  })

  it('renders markdown attachments without zoom controls', async () => {
    addFetchHandler((url) => {
      if (url === '/attachments/notes-1') {
        return new Response('# Release notes\n\n- First item', {
          headers: { 'Content-Type': 'text/markdown' },
          status: 200,
        })
      }
      return null
    })

    renderDialog([markdownAttachment('notes-1', 'Release notes')])

    expect(
      await screen.findByRole('heading', { level: 1, name: 'Release notes' }),
    ).toBeInTheDocument()
    expect(screen.getByText('First item')).toBeInTheDocument()
    expect(screen.queryByRole('toolbar', { name: 'Image zoom controls' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Zoom in' })).not.toBeInTheDocument()
  })
})
