import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { DiffFileCard } from '@/components/session/diff/diff-file-card'
import { useResumeEnvironment } from '@/hooks/use-environments'
import * as diffApi from '@/lib/diff-api'
import { useDiffReviewStore } from '@/store/diff-review-store'

const resumeMutateMock = vi.fn()

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

describe('DiffFileCard', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    Object.defineProperty(URL, 'createObjectURL', {
      configurable: true,
      value: vi.fn(() => 'blob:mock-image'),
    })
    Object.defineProperty(URL, 'revokeObjectURL', {
      configurable: true,
      value: vi.fn(),
    })
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isError: false,
      isPending: false,
      mutate: resumeMutateMock,
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    })
    useDiffReviewStore.setState({
      collapsedFiles: {},
      draftComments: {},
    })
  })

  it('renders file header with addition/deletion stats', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 12,
            deletions: 3,
            isCollapsedByDefault: false,
            path: 'src/config.ts',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    expect(screen.getByText('config.ts')).toBeInTheDocument()
    expect(screen.getByText('src')).toBeInTheDocument()
    expect(screen.getByText('+12')).toBeInTheDocument()
    expect(screen.getByText('-3')).toBeInTheDocument()
  })

  it('keeps the file header sticky while the body scrolls', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 12,
            deletions: 3,
            isCollapsedByDefault: false,
            path: 'src/config.ts',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    const header = screen.getByText('config.ts').closest('[class*="sticky"]')
    // Offset below the sticky mobile app header, but pinned to the desktop diff scroller.
    expect(header).toHaveClass('sticky', 'top-14', 'md:top-0', 'z-10')
  })

  it('toggles collapse on header click', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 5,
            deletions: 0,
            isCollapsedByDefault: true,
            path: 'src/new-file.ts',
            status: 'ADDED',
          }}
        />
      </QueryClientProvider>,
    )

    const header = screen.getByText('new-file.ts')
    // Initially collapsed -> clicking expands it
    fireEvent.click(header)
    expect(useDiffReviewStore.getState().collapsedFiles['src/new-file.ts']).toBe(false)

    // Clicking again collapses it
    fireEvent.click(header)
    expect(useDiffReviewStore.getState().collapsedFiles['src/new-file.ts']).toBe(true)
  })

  it('fetches and displays file diff when expanded', async () => {
    useDiffReviewStore.setState({
      collapsedFiles: { 'src/index.ts': false },
    })

    vi.spyOn(diffApi, 'fetchFileDiff').mockResolvedValue({
      additions: 2,
      deletions: 1,
      patch: `@@ -1,2 +1,3 @@\n-old\n+new\n+added`,
      path: 'src/index.ts',
      totalLines: 3,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 2,
            deletions: 1,
            isCollapsedByDefault: true,
            path: 'src/index.ts',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    const viewer = await screen.findByTestId('diff-hunk-viewer')
    expect(viewer).toBeInTheDocument()
    expect(screen.getByText('index.ts')).toBeInTheDocument()
  })

  it('shows the bottom expander even when totalLines is diff churn', async () => {
    useDiffReviewStore.setState({
      collapsedFiles: { 'src/deep.ts': false },
    })

    vi.spyOn(diffApi, 'fetchFileDiff').mockResolvedValue({
      additions: 2,
      deletions: 2,
      patch: `@@ -10,4 +10,4 @@ function first()
 const a = 1;
-const b = 2;
+const b = 3;
 const c = 4;
 const d = 5;
@@ -300,4 +300,4 @@ function second()
 const x = 1;
-const y = 2;
+const y = 3;
 const q = 4;
 const r = 5;
`,
      path: 'src/deep.ts',
      totalLines: 4,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 2,
            deletions: 2,
            isCollapsedByDefault: true,
            path: 'src/deep.ts',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    await screen.findByTestId('diff-hunk-viewer')
    expect(await screen.findByTestId('diff-expand-bottom')).toBeInTheDocument()
  })

  it('wakes a sleeping environment when expanding a collapsed file', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="SLEEPING"
          executionId="exec-1"
          file={{
            additions: 5,
            deletions: 0,
            isCollapsedByDefault: true,
            path: 'src/asleep.ts',
            status: 'ADDED',
          }}
        />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByText('asleep.ts'))
    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
    expect(useDiffReviewStore.getState().collapsedFiles['src/asleep.ts']).toBe(false)

    // Collapsing is passive and must not trigger another wake.
    fireEvent.click(screen.getByText('asleep.ts'))
    expect(resumeMutateMock).toHaveBeenCalledTimes(1)
  })

  it('does not wake when expanding a file while the environment is awake', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="CONNECTED"
          executionId="exec-1"
          file={{
            additions: 5,
            deletions: 0,
            isCollapsedByDefault: true,
            path: 'src/awake.ts',
            status: 'ADDED',
          }}
        />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByText('awake.ts'))
    expect(resumeMutateMock).not.toHaveBeenCalled()
  })

  it('renders image files with DiffImageViewer instead of fetching a text patch', async () => {
    useDiffReviewStore.setState({
      collapsedFiles: { 'assets/logo.png': false },
    })
    const fetchFileDiffSpy = vi.spyOn(diffApi, 'fetchFileDiff')
    const fetchDiffImageSpy = vi
      .spyOn(diffApi, 'fetchDiffImage')
      .mockResolvedValue(new Blob(['png'], { type: 'image/png' }))

    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 0,
            deletions: 0,
            isCollapsedByDefault: false,
            isImage: true,
            mimeType: 'image/png',
            newImageSha: 'new-logo-sha',
            oldImageSha: 'old-logo-sha',
            path: 'assets/logo.png',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    expect(await screen.findByTestId('diff-image-viewer')).toBeInTheDocument()
    expect(fetchFileDiffSpy).not.toHaveBeenCalled()
    expect(fetchDiffImageSpy).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'old',
      'old-logo-sha',
    )
    expect(fetchDiffImageSpy).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'assets/logo.png',
      'new',
      'new-logo-sha',
    )
  })

  it('detects image files by extension when the summary omits isImage', async () => {
    useDiffReviewStore.setState({
      collapsedFiles: { 'img/photo.webp': false },
    })
    vi.spyOn(diffApi, 'fetchFileDiff')
    const fetchDiffImageSpy = vi
      .spyOn(diffApi, 'fetchDiffImage')
      .mockResolvedValue(new Blob(['webp'], { type: 'image/webp' }))

    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 0,
            deletions: 0,
            isCollapsedByDefault: false,
            newImageSha: 'new-photo-sha',
            path: 'img/photo.webp',
            status: 'ADDED',
          }}
        />
      </QueryClientProvider>,
    )

    expect(await screen.findByTestId('diff-image-viewer')).toBeInTheDocument()
    expect(fetchDiffImageSpy).toHaveBeenCalledTimes(1)
    expect(fetchDiffImageSpy).toHaveBeenCalledWith(
      'chat-1',
      'exec-1',
      'img/photo.webp',
      'new',
      'new-photo-sha',
    )
  })

  it('toggles SVG cards between visual and source diff without collapsing', async () => {
    useDiffReviewStore.setState({
      collapsedFiles: { 'assets/vector.svg': false },
    })
    vi.spyOn(diffApi, 'fetchDiffImage').mockResolvedValue(
      new Blob(['<svg></svg>'], { type: 'image/svg+xml' }),
    )
    const fetchFileDiffSpy = vi.spyOn(diffApi, 'fetchFileDiff').mockResolvedValue({
      additions: 1,
      deletions: 1,
      patch: '@@ -1,1 +1,1 @@\n-<svg/>\n+<svg></svg>',
      path: 'assets/vector.svg',
      totalLines: 2,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <DiffFileCard
          chatId="chat-1"
          executionId="exec-1"
          file={{
            additions: 1,
            deletions: 1,
            isCollapsedByDefault: false,
            isImage: true,
            mimeType: 'image/svg+xml',
            path: 'assets/vector.svg',
            status: 'MODIFIED',
          }}
        />
      </QueryClientProvider>,
    )

    expect(await screen.findByTestId('diff-image-viewer')).toBeInTheDocument()
    expect(screen.getByTestId('svg-view-visual')).toHaveAttribute('aria-pressed', 'true')
    expect(screen.getByTestId('svg-view-source')).toHaveAttribute('aria-pressed', 'false')
    expect(fetchFileDiffSpy).not.toHaveBeenCalled()

    fireEvent.click(screen.getByTestId('svg-view-source'))
    expect(await screen.findByTestId('diff-hunk-viewer')).toBeInTheDocument()
    expect(fetchFileDiffSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'assets/vector.svg')
    expect(useDiffReviewStore.getState().collapsedFiles['assets/vector.svg']).toBe(false)

    fireEvent.click(screen.getByTestId('svg-view-visual'))
    expect(await screen.findByTestId('diff-image-viewer')).toBeInTheDocument()
    expect(screen.queryByTestId('diff-hunk-viewer')).not.toBeInTheDocument()
    expect(useDiffReviewStore.getState().collapsedFiles['assets/vector.svg']).toBe(false)
  })
})
