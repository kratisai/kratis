import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

import type { DiffSummaryFileDto } from '@/types/diff-types'

import { DiffImageViewer } from '@/components/session/diff/diff-image-viewer'
import * as diffApi from '@/lib/diff-api'

const OLD_SIZE = 46285
const NEW_SIZE = 39014

let objectUrlCounter = 0
let createObjectURLMock: ReturnType<typeof vi.fn>
let revokeObjectURLMock: ReturnType<typeof vi.fn>

function loadImage(image: Element, width: number, height: number) {
  Object.defineProperty(image, 'naturalWidth', { configurable: true, value: width })
  Object.defineProperty(image, 'naturalHeight', { configurable: true, value: height })
  fireEvent.load(image)
}

function makeFile(overrides: Partial<DiffSummaryFileDto> = {}): DiffSummaryFileDto {
  return {
    additions: 0,
    deletions: 0,
    isCollapsedByDefault: false,
    isImage: true,
    mimeType: 'image/png',
    newImageSha: 'new-image-sha',
    oldImageSha: 'old-image-sha',
    path: 'assets/logo.png',
    status: 'MODIFIED',
    ...overrides,
  }
}

function mockRect(element: Element, width: number, left = 0) {
  Object.defineProperty(element, 'getBoundingClientRect', {
    configurable: true,
    value: () => ({
      bottom: 300,
      height: 300,
      left,
      right: left + width,
      toJSON: () => ({}),
      top: 0,
      width,
      x: left,
      y: 0,
    }),
  })
}

async function renderLoadedModified() {
  const result = renderViewer()
  expect(screen.getByTestId('image-loader')).toBeInTheDocument()

  const oldImage = await screen.findByTestId('image-old')
  const newImage = await screen.findByTestId('image-new')
  loadImage(oldImage, 800, 600)
  loadImage(newImage, 1024, 768)
  return { ...result, newImage, oldImage }
}

function renderViewer(file: DiffSummaryFileDto = makeFile()) {
  return render(<DiffImageViewer chatId="chat-1" executionId="exec-1" file={file} />)
}

function setElementDimensions(element: Element, width: number, height: number) {
  Object.defineProperty(element, 'clientWidth', { configurable: true, value: width })
  Object.defineProperty(element, 'clientHeight', { configurable: true, value: height })
}

describe('DiffImageViewer', () => {
  beforeEach(() => {
    objectUrlCounter = 0
    vi.spyOn(diffApi, 'fetchDiffImage').mockImplementation(
      async (_chatId, _executionId, _path, side) =>
        new Blob([new Uint8Array(side === 'old' ? OLD_SIZE : NEW_SIZE)], { type: 'image/png' }),
    )
    createObjectURLMock = vi.fn(() => `blob:image-${objectUrlCounter++}`)
    revokeObjectURLMock = vi.fn()
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      value: createObjectURLMock,
    })
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      value: revokeObjectURLMock,
    })
  })

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('loads both revisions for a modified image and renders side-by-side metadata', async () => {
    const { unmount } = await renderLoadedModified()

    expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'old',
      'old-image-sha',
    )
    expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'new',
      'new-image-sha',
    )
    expect(screen.getByTestId('image-status-badge')).toHaveTextContent('Modified')
    expect(screen.getByTestId('image-dimensions-badge')).toHaveTextContent(
      '800 × 600 px → 1024 × 768 px',
    )
    expect(screen.getByTestId('image-size-badge')).toHaveTextContent('45.2 KB → 38.1 KB (-15.7%)')
    expect(screen.getByAltText('Before version of assets/logo.png')).toBeInTheDocument()
    expect(screen.getByAltText('After version of assets/logo.png')).toBeInTheDocument()
    expect(screen.getByTestId('image-viewport-old')).toHaveStyle({
      backgroundImage: expect.stringContaining('linear-gradient'),
    })
    expect(screen.getByTestId('image-side-by-side')).toHaveClass('md:grid-cols-2')
    expect(screen.getByTestId('image-viewport-new')).toBeInTheDocument()
    expect(createObjectURLMock).toHaveBeenCalledTimes(2)
    expect(createObjectURLMock.mock.calls[0][0]).toBeInstanceOf(Blob)

    unmount()
    expect(revokeObjectURLMock).toHaveBeenCalledTimes(2)
  })

  it('renders only the after pane for an added image and disables comparison modes', async () => {
    renderViewer(makeFile({ status: 'ADDED' }))

    const newImage = await screen.findByTestId('image-new')
    expect(screen.getByTestId('image-status-badge')).toHaveTextContent('Added')
    expect(diffApi.fetchDiffImage).toHaveBeenCalledTimes(1)
    expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'new',
      'new-image-sha',
    )
    expect(screen.queryByTestId('image-old')).not.toBeInTheDocument()
    expect(screen.queryByTestId('image-viewport-old')).not.toBeInTheDocument()

    loadImage(newImage, 320, 200)
    await waitFor(() => {
      expect(screen.getByTestId('image-dimensions-badge')).toHaveTextContent('320 × 200 px')
    })
    expect(screen.getByTestId('image-size-badge')).toHaveTextContent('38.1 KB')
    expect(screen.getByTestId('image-mode-side-by-side')).not.toBeDisabled()
    expect(screen.getByTestId('image-mode-swipe')).toBeDisabled()
    expect(screen.getByTestId('image-mode-onion')).toBeDisabled()
    expect(screen.getByTestId('image-mode-difference')).toBeDisabled()
  })

  it('renders only the before pane for a deleted image', async () => {
    renderViewer(makeFile({ status: 'DELETED' }))

    const oldImage = await screen.findByTestId('image-old')
    expect(screen.getByTestId('image-status-badge')).toHaveTextContent('Deleted')
    expect(diffApi.fetchDiffImage).toHaveBeenCalledTimes(1)
    expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'old',
      'old-image-sha',
    )
    expect(screen.queryByTestId('image-new')).not.toBeInTheDocument()
    expect(screen.getByTestId('image-side-by-side')).not.toHaveClass('md:grid-cols-2')

    loadImage(oldImage, 640, 480)
    await waitFor(() => {
      expect(screen.getByTestId('image-dimensions-badge')).toHaveTextContent('640 × 480 px')
    })
    expect(screen.getByTestId('image-size-badge')).toHaveTextContent('45.2 KB')
  })

  it('shows an error when an image request fails', async () => {
    vi.spyOn(diffApi, 'fetchDiffImage').mockRejectedValue(new Error('network down'))
    renderViewer()

    expect(await screen.findByRole('alert')).toHaveTextContent('Failed to load image diff.')
    expect(screen.queryByTestId('image-loader')).not.toBeInTheDocument()
  })

  it('shows an error when a loaded image fails to decode', async () => {
    const { newImage } = await renderLoadedModified()

    fireEvent.error(newImage)

    expect(await screen.findByRole('alert')).toHaveTextContent('Failed to decode image.')
    expect(screen.queryByTestId('image-old')).not.toBeInTheDocument()
    expect(screen.queryByTestId('image-new')).not.toBeInTheDocument()
  })

  it('switches to swipe mode and updates the split with pointer and keyboard input', async () => {
    await renderLoadedModified()

    fireEvent.click(screen.getByRole('tab', { name: 'Swipe' }))
    expect(screen.getByTestId('image-overlay-swipe')).toBeInTheDocument()
    expect(screen.getByTestId('image-new')).toHaveStyle({ clipPath: 'inset(0 0 0 50%)' })

    const handle = screen.getByRole('slider', { name: 'Swipe position' })
    expect(handle).toHaveAttribute('aria-valuenow', '50')
    const stage = screen.getByTestId('image-overlay-swipe')

    // No-op pointer moves before a drag and before the stage has a measurable rect.
    fireEvent.pointerMove(handle, { clientX: 40, pointerId: 1 })
    fireEvent.pointerUp(handle, { pointerId: 1 })
    fireEvent.pointerDown(handle, { button: 0, clientX: 40, pointerId: 1 })
    expect(handle).toHaveAttribute('aria-valuenow', '50')

    mockRect(stage, 200)
    fireEvent.pointerDown(handle, { button: 0, clientX: 50, pointerId: 1 })
    expect(handle).toHaveAttribute('aria-valuenow', '25')
    fireEvent.pointerMove(handle, { clientX: 150, pointerId: 1 })
    expect(handle).toHaveAttribute('aria-valuenow', '75')
    expect(screen.getByTestId('image-new')).toHaveStyle({ clipPath: 'inset(0 0 0 75%)' })
    fireEvent.pointerUp(handle, { pointerId: 1 })
    fireEvent.pointerMove(handle, { clientX: 10, pointerId: 1 })
    expect(handle).toHaveAttribute('aria-valuenow', '75')

    fireEvent.pointerDown(handle, { button: 2, clientX: 10, pointerId: 2 })
    expect(handle).toHaveAttribute('aria-valuenow', '75')

    fireEvent.keyDown(handle, { key: 'ArrowRight' })
    expect(handle).toHaveAttribute('aria-valuenow', '76')
    fireEvent.keyDown(handle, { key: 'ArrowUp', shiftKey: true })
    expect(handle).toHaveAttribute('aria-valuenow', '86')
    fireEvent.keyDown(handle, { key: 'ArrowLeft' })
    expect(handle).toHaveAttribute('aria-valuenow', '85')
    fireEvent.keyDown(handle, { key: 'ArrowDown', shiftKey: true })
    expect(handle).toHaveAttribute('aria-valuenow', '75')
    fireEvent.keyDown(handle, { key: 'Home' })
    expect(handle).toHaveAttribute('aria-valuenow', '0')
    fireEvent.keyDown(handle, { key: 'End' })
    expect(handle).toHaveAttribute('aria-valuenow', '100')
    fireEvent.keyDown(handle, { key: 'Escape' })
    expect(handle).toHaveAttribute('aria-valuenow', '100')

    // Zoomed views pan instead of dragging the split bar.
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    mockRect(stage, 200)
    fireEvent.pointerDown(handle, { button: 0, clientX: 20, pointerId: 3 })
    expect(handle).toHaveAttribute('aria-valuenow', '100')
  })

  it('overlays images in onion skin mode with adjustable opacity', async () => {
    await renderLoadedModified()

    fireEvent.click(screen.getByRole('tab', { name: 'Onion Skin' }))
    expect(screen.getByTestId('image-overlay-onion')).toBeInTheDocument()
    expect(screen.getByTestId('image-new')).toHaveStyle({ opacity: '0.5' })
    expect(screen.getByTestId('image-onion-opacity')).toHaveTextContent('50%')

    const range = screen.getByRole('slider', { name: 'Onion skin opacity' })
    fireEvent.change(range, { target: { value: '25' } })
    expect(screen.getByTestId('image-onion-opacity')).toHaveTextContent('25%')
    expect(screen.getByTestId('image-new')).toHaveStyle({ opacity: '0.25' })
  })

  it('composites images with difference blending in difference mode', async () => {
    await renderLoadedModified()

    fireEvent.click(screen.getByRole('tab', { name: 'Difference' }))
    expect(screen.getByTestId('image-overlay-difference')).toBeInTheDocument()
    const after = screen.getByTestId('image-new')
    expect(after).toHaveStyle({ mixBlendMode: 'difference' })
    expect(after.parentElement).toHaveStyle({ backgroundColor: '#000' })
  })

  it('synchronizes zoom and pan across both side-by-side panes', async () => {
    const { newImage, oldImage } = await renderLoadedModified()
    const oldViewport = screen.getByTestId('image-viewport-old')
    const newViewport = screen.getByTestId('image-viewport-new')
    setElementDimensions(oldViewport, 800, 600)
    setElementDimensions(newViewport, 800, 600)
    setElementDimensions(oldImage, 800, 600)
    setElementDimensions(newImage, 800, 600)

    const zoomIn = screen.getByRole('button', { name: 'Zoom in' })
    const zoomOut = screen.getByRole('button', { name: 'Zoom out' })
    expect(zoomOut).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Fit to container' })).toBeDisabled()
    expect(screen.getByRole('button', { name: 'Zoom to 100% (1:1)' })).toBeDisabled()

    fireEvent.click(zoomIn)
    fireEvent.click(zoomIn)
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('200%')
    expect(oldImage).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(2)' })
    expect(newImage).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(2)' })

    fireEvent.pointerDown(oldViewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    expect(oldViewport).toHaveClass('cursor-grabbing')
    fireEvent.pointerMove(newViewport, { clientX: 150, clientY: 130, pointerId: 1 })
    expect(oldImage).toHaveStyle({ transform: 'translate3d(50px, 30px, 0) scale(2)' })
    expect(newImage).toHaveStyle({ transform: 'translate3d(50px, 30px, 0) scale(2)' })
    fireEvent.pointerUp(newViewport, { pointerId: 1 })
    expect(oldViewport).toHaveClass('cursor-grab')

    fireEvent.wheel(newViewport, { deltaY: -100 })
    const syncedTransform = oldImage.style.transform
    expect(newImage.style.transform).toBe(syncedTransform)
    expect(syncedTransform).not.toContain('scale(2)')

    fireEvent.doubleClick(oldViewport)
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
    fireEvent.doubleClick(newViewport)
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('200%')

    fireEvent.click(screen.getByRole('button', { name: 'Zoom to 100% (1:1)' }))
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
    expect(oldImage).toHaveStyle({ transform: 'translate3d(0px, 0px, 0) scale(1)' })

    for (let step = 0; step < 12; step += 1) fireEvent.click(zoomIn)
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('500%')
    expect(zoomIn).toBeDisabled()
    fireEvent.click(screen.getByRole('button', { name: 'Fit to container' }))
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
    fireEvent.click(zoomIn)
    fireEvent.click(zoomOut)
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
  })

  it('resets zoom and reloads when the viewed file changes', async () => {
    const { rerender } = await renderLoadedModified()
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('150%')

    rerender(
      <DiffImageViewer
        chatId="chat-1"
        executionId="exec-1"
        file={makeFile({ mimeType: 'image/svg+xml', path: 'assets/icon.svg' })}
      />,
    )

    await waitFor(() => {
      expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
        'chat-1',
        'exec-1',
        'assets/icon.svg',
        'old',
        'old-image-sha',
      )
    })
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
  })

  it('reloads only the side whose sha changed without revoking the unchanged image', async () => {
    const { rerender } = await renderLoadedModified()
    const oldSrc = screen.getByTestId('image-old').getAttribute('src')
    expect(oldSrc).toBeTruthy()
    let resolveReload!: (blob: Blob) => void
    vi.mocked(diffApi.fetchDiffImage).mockImplementation(
      (_chatId, _executionId, _path, side, version) => {
        if (side === 'new' && version === 'new-image-sha-2') {
          return new Promise<Blob>((resolve) => {
            resolveReload = resolve
          })
        }
        return Promise.resolve(
          new Blob([new Uint8Array(side === 'old' ? OLD_SIZE : NEW_SIZE)], {
            type: 'image/png',
          }),
        )
      },
    )

    rerender(
      <DiffImageViewer
        chatId="chat-1"
        executionId="exec-1"
        file={makeFile({ newImageSha: 'new-image-sha-2' })}
      />,
    )

    expect(await screen.findByTestId('image-placeholder-new')).toBeInTheDocument()
    expect(screen.getByTestId('image-side-by-side')).toHaveClass('md:grid-cols-2')
    expect(screen.getByTestId('image-old')).toHaveAttribute('src', oldSrc)
    await waitFor(() => {
      expect(diffApi.fetchDiffImage).toHaveBeenCalledWith(
        'chat-1',
        'exec-1',
        'assets/logo.png',
        'new',
        'new-image-sha-2',
      )
    })
    const oldCalls = vi
      .mocked(diffApi.fetchDiffImage)
      .mock.calls.filter((call) => call[3] === 'old')
    expect(oldCalls).toHaveLength(1)
    expect(revokeObjectURLMock).not.toHaveBeenCalledWith(oldSrc)

    resolveReload(new Blob([new Uint8Array(NEW_SIZE)], { type: 'image/png' }))
    await waitFor(() => {
      expect(screen.getByTestId('image-new')).toHaveAttribute('src', 'blob:image-2')
    })
  })

  it('resets zoom when the same path receives a new content sha', async () => {
    const { rerender } = await renderLoadedModified()
    fireEvent.click(screen.getByRole('button', { name: 'Zoom in' }))
    expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('150%')

    rerender(
      <DiffImageViewer
        chatId="chat-1"
        executionId="exec-1"
        file={makeFile({ newImageSha: 'new-image-sha-2' })}
      />,
    )

    await waitFor(() => {
      expect(screen.getByTestId('image-zoom-badge')).toHaveTextContent('100%')
    })
  })

  it('keeps pan clamped once both side-by-side images are loaded', async () => {
    let resolveOld!: (blob: Blob) => void
    let resolveNew!: (blob: Blob) => void
    vi.spyOn(diffApi, 'fetchDiffImage').mockImplementation(
      (_chatId, _executionId, _path, side) =>
        new Promise<Blob>((resolve) => {
          if (side === 'old') resolveOld = resolve
          else resolveNew = resolve
        }),
    )
    renderViewer()
    await waitFor(() => {
      expect(resolveOld).toBeDefined()
      expect(resolveNew).toBeDefined()
    })

    resolveNew(new Blob([new Uint8Array(NEW_SIZE)], { type: 'image/png' }))
    resolveOld(new Blob([new Uint8Array(OLD_SIZE)], { type: 'image/png' }))
    const oldImage = await screen.findByTestId('image-old')
    const newImage = await screen.findByTestId('image-new')
    loadImage(oldImage, 800, 600)
    loadImage(newImage, 1024, 768)

    const oldViewport = screen.getByTestId('image-viewport-old')
    const newViewport = screen.getByTestId('image-viewport-new')
    setElementDimensions(oldViewport, 800, 600)
    setElementDimensions(newViewport, 800, 600)
    setElementDimensions(oldImage, 800, 600)
    setElementDimensions(newImage, 800, 600)

    const zoomIn = screen.getByRole('button', { name: 'Zoom in' })
    fireEvent.click(zoomIn)
    fireEvent.click(zoomIn)
    fireEvent.pointerDown(oldViewport, { button: 0, clientX: 100, clientY: 100, pointerId: 1 })
    fireEvent.pointerMove(newViewport, { clientX: 2000, clientY: 2000, pointerId: 1 })
    expect(oldImage).toHaveStyle({ transform: 'translate3d(400px, 300px, 0) scale(2)' })
    expect(newImage).toHaveStyle({ transform: 'translate3d(400px, 300px, 0) scale(2)' })
  })

  it('tolerates zero-byte and byte-sized images when computing the size badge', async () => {
    vi.spyOn(diffApi, 'fetchDiffImage').mockImplementation(
      async (_chatId, _executionId, _path, side) =>
        new Blob([new Uint8Array(side === 'old' ? 0 : 512)], { type: 'image/png' }),
    )
    await renderLoadedModified()

    expect(screen.getByTestId('image-size-badge')).toHaveTextContent('0 B → 512 B')
  })
})
