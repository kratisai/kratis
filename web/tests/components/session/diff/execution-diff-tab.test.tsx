import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { ExecutionDiffTab } from '@/components/session/diff/execution-diff-tab'
import { useResumeEnvironment } from '@/hooks/use-environments'
import * as diffApi from '@/lib/diff-api'
import { useDiffReviewStore } from '@/store/diff-review-store'

const resumeMutateMock = vi.fn()

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

describe('ExecutionDiffTab', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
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

  it('renders loading state while diff summary is fetching', () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockReturnValue(new Promise(() => {}))

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(screen.getByText(/Inspecting workspace changes.../i)).toBeInTheDocument()
  })

  it('renders empty state when there are 0 changed files', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [],
      headCommit: 'commit-b',
      totalAdditions: 0,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(await screen.findByText(/No file changes in working tree yet/i)).toBeInTheDocument()
  })

  it('hides the toolbar Publish button for a dead environment', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [],
      headCommit: 'commit-b',
      totalAdditions: 0,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab
          chatId="chat-1"
          environmentStatus="TERMINATED"
          executionId="exec-1"
          executionStatus="COMPLETED"
        />
      </QueryClientProvider>,
    )

    expect(await screen.findByText(/No file changes in working tree yet/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /publish changes/i })).not.toBeInTheDocument()
  })

  it('hides the toolbar Publish button while a turn is still running', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [],
      headCommit: 'commit-b',
      totalAdditions: 0,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab
          chatId="chat-1"
          environmentStatus="CONNECTED"
          executionId="exec-1"
          executionStatus="RUNNING"
        />
      </QueryClientProvider>,
    )

    expect(await screen.findByText(/No file changes in working tree yet/i)).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /publish changes/i })).not.toBeInTheDocument()
  })

  it('shows the toolbar Publish button for a settled change set on a live environment', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [],
      headCommit: 'commit-b',
      totalAdditions: 0,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab
          chatId="chat-1"
          environmentStatus="CONNECTED"
          executionId="exec-1"
          executionStatus="COMPLETED"
        />
      </QueryClientProvider>,
    )

    const publishBtn = await screen.findByRole('button', { name: /publish changes/i })
    expect(publishBtn).toHaveClass('bg-primary')
  })

  it('renders file summary headers and expands/collapses all files', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [
        {
          additions: 10,
          deletions: 2,
          isCollapsedByDefault: false,
          path: 'src/A.ts',
          status: 'MODIFIED',
        },
        {
          additions: 5,
          deletions: 0,
          isCollapsedByDefault: false,
          path: 'src/B.ts',
          status: 'ADDED',
        },
      ],
      headCommit: 'commit-b',
      totalAdditions: 15,
      totalDeletions: 2,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(await screen.findByText(/2 files/i)).toBeInTheDocument()
    expect(screen.getByText('+15')).toBeInTheDocument()
    expect(screen.getByText('A.ts')).toBeInTheDocument()
    expect(screen.getByText('B.ts')).toBeInTheDocument()

    const collapseAllBtn = screen.getByRole('button', { name: /Collapse All/i })
    fireEvent.click(collapseAllBtn)

    expect(useDiffReviewStore.getState().collapsedFiles['src/A.ts']).toBe(true)
    expect(useDiffReviewStore.getState().collapsedFiles['src/B.ts']).toBe(true)

    const expandAllBtn = screen.getByRole('button', { name: /Expand All/i })
    fireEvent.click(expandAllBtn)

    expect(useDiffReviewStore.getState().collapsedFiles['src/A.ts']).toBe(false)
    expect(useDiffReviewStore.getState().collapsedFiles['src/B.ts']).toBe(false)
  })

  it('does not clip sticky file headers in the file list container', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [
        {
          additions: 1,
          deletions: 0,
          isCollapsedByDefault: true,
          path: 'src/widget.ts',
          status: 'MODIFIED',
        },
      ],
      headCommit: 'commit-b',
      totalAdditions: 1,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    await screen.findByText('widget.ts')
    const fileList = screen.getByTestId('diff-file-src/widget.ts').parentElement
    expect(fileList).not.toHaveClass('overflow-hidden')
  })

  it('sorts files alphabetically regardless of input order', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [
        {
          additions: 1,
          deletions: 0,
          isCollapsedByDefault: false,
          path: 'src/zebra.ts',
          status: 'ADDED',
        },
        {
          additions: 2,
          deletions: 0,
          isCollapsedByDefault: false,
          path: 'src/alpha.ts',
          status: 'ADDED',
        },
        {
          additions: 3,
          deletions: 0,
          isCollapsedByDefault: false,
          path: 'src/middle.ts',
          status: 'ADDED',
        },
      ],
      headCommit: 'commit-b',
      totalAdditions: 6,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(await screen.findByText(/3 files/i)).toBeInTheDocument()

    const renderedFiles = screen
      .getAllByTestId(/^diff-file-/)
      .map((el) => el.getAttribute('data-testid'))

    expect(renderedFiles).toEqual([
      'diff-file-src/alpha.ts',
      'diff-file-src/middle.ts',
      'diff-file-src/zebra.ts',
    ])
  })

  it('wakes a sleeping environment when refreshing the diff or expanding all files', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [
        {
          additions: 1,
          deletions: 0,
          isCollapsedByDefault: true,
          path: 'src/A.ts',
          status: 'MODIFIED',
        },
      ],
      headCommit: 'commit-b',
      totalAdditions: 1,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="SLEEPING"
          executionId="exec-1"
          executionStatus="COMPLETED"
        />
      </QueryClientProvider>,
    )

    await screen.findByText('A.ts')
    fireEvent.click(screen.getByRole('button', { name: /refresh diff/i }))
    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')

    resumeMutateMock.mockClear()
    fireEvent.click(screen.getByRole('button', { name: /expand all/i }))
    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
    expect(useDiffReviewStore.getState().collapsedFiles['src/A.ts']).toBe(false)
  })

  it('does not wake a connected environment when expanding all files', async () => {
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-a',
      files: [
        {
          additions: 1,
          deletions: 0,
          isCollapsedByDefault: true,
          path: 'src/B.ts',
          status: 'MODIFIED',
        },
      ],
      headCommit: 'commit-b',
      totalAdditions: 1,
      totalDeletions: 0,
    })

    render(
      <QueryClientProvider client={queryClient}>
        <ExecutionDiffTab
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="CONNECTED"
          executionId="exec-1"
          executionStatus="COMPLETED"
        />
      </QueryClientProvider>,
    )

    await screen.findByText('B.ts')
    fireEvent.click(screen.getByRole('button', { name: /expand all/i }))
    fireEvent.click(screen.getByRole('button', { name: /refresh diff/i }))
    expect(resumeMutateMock).not.toHaveBeenCalled()
  })
})
