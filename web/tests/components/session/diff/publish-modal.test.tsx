import type { ComponentProps } from 'react'

import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import type { PublishCapabilities } from '@/types/diff-types'

import { PublishModal, sanitizeBranchName } from '@/components/session/diff/publish-modal'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { ApiError } from '@/lib/auth-api'
import * as publishApi from '@/lib/publish-api'

import { mockPublishCapabilities, setupFetchMock } from '../../../support/test-fetch-mocks'

let queryClient: QueryClient
const resumeMutateMock = vi.fn()

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

vi.mock('@/hooks/use-credentials', () => ({
  useCredentials: vi.fn(() => ({
    data: [
      {
        createdAt: '2024-01-01T00:00:00Z',
        id: 'cred-new',
        name: 'Replacement token',
        type: 'PAT',
      },
    ],
  })),
}))

beforeEach(() => {
  if (typeof Element.prototype.hasPointerCapture !== 'function') {
    Element.prototype.hasPointerCapture = () => false
  }
  if (typeof Element.prototype.scrollIntoView !== 'function') {
    Element.prototype.scrollIntoView = () => {}
  }
})

function makeCapabilities(overrides: Partial<PublishCapabilities> = {}): PublishCapabilities {
  return {
    canCreateRepository: false,
    changeSet: {
      additions: 20,
      deletions: 5,
      digest: 'digest-1',
      files: [{ additions: 20, deletions: 5, path: 'src/App.tsx', status: 'modified' }],
    },
    commitCount: 2,
    defaultBaseBranch: 'main',
    digest: 'digest-total-1',
    hasUncommittedChanges: false,
    incomingCommits: 0,
    newRepo: false,
    repositoryType: 'GITHUB',
    stats: {
      additions: 20,
      commitsAhead: 2,
      deletions: 5,
      formattedSummary: '2 commits (+20, -5 lines)',
      hasChanges: true,
      stagedFiles: 0,
      unstagedFiles: 0,
    },
    status: 'UP_TO_DATE',
    suggestedBody: 'Summary of changes.',
    suggestedTitle: 'feat: new feature',
    supportsPullRequests: true,
    target: {
      branchName: 'kratis/feature-9b3c2a3f',
      kind: 'OPEN_PR',
    },
    visibilityOptions: [],
    ...overrides,
  }
}

function modalTree(props: Partial<ComponentProps<typeof PublishModal>> = {}) {
  return (
    <QueryClientProvider client={queryClient}>
      <PublishModal
        chatId="chat-123"
        executionId="9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07"
        onOpenChange={vi.fn()}
        open={true}
        {...props}
      />
    </QueryClientProvider>
  )
}

function renderModal(props: Partial<ComponentProps<typeof PublishModal>> = {}) {
  return render(modalTree(props))
}

describe('PublishModal', () => {
  setupFetchMock()

  beforeEach(() => {
    vi.restoreAllMocks()
    resumeMutateMock.mockClear()
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isError: false,
      isPending: false,
      mutate: resumeMutateMock,
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    })
  })

  it('renders capabilities loading state initially', () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockReturnValue(new Promise(() => {}))

    renderModal()

    expect(
      screen.getByText(/checking repository status and preparing publish details/i),
    ).toBeInTheDocument()
  })

  it('renders the publish target without an up-to-date banner', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(makeCapabilities())

    renderModal()

    await waitFor(() => {
      expect(screen.getByText(/opens a new pr/i)).toBeInTheDocument()
    })

    expect(screen.queryByText(/up to date with main/i)).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
  })

  it('shows nothing to publish when the target branch already has all changes', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(
      makeCapabilities({
        changeSet: { additions: 0, deletions: 0, digest: 'digest-empty', files: [] },
        commitCount: 0,
        stats: {
          additions: 0,
          commitsAhead: 0,
          deletions: 0,
          formattedSummary: 'There are no changes to publish',
          hasChanges: false,
          stagedFiles: 0,
          unstagedFiles: 0,
        },
        target: { branchName: 'kratis/feature-9b3c2a3f', kind: 'UPDATE_PR', prNumber: 42 },
      }),
    )

    renderModal()

    await waitFor(() => {
      expect(screen.getByText(/there are no changes to publish/i)).toBeInTheDocument()
    })

    expect(screen.queryByRole('button', { name: /update pr/i })).not.toBeInTheDocument()
    expect(screen.queryByText(/updates pr #42/i)).not.toBeInTheDocument()
    expect(screen.queryByLabelText(/branch name/i)).not.toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /close/i }).length).toBeGreaterThan(0)
  })

  it('refetches capabilities after a publish and shows the fresh zero state', async () => {
    const noChanges = makeCapabilities({
      changeSet: { additions: 0, deletions: 0, digest: 'digest-empty', files: [] },
      commitCount: 0,
      stats: {
        additions: 0,
        commitsAhead: 0,
        deletions: 0,
        formattedSummary: 'There are no changes to publish',
        hasChanges: false,
        stagedFiles: 0,
        unstagedFiles: 0,
      },
    })
    vi.spyOn(publishApi, 'fetchPublishCapabilities')
      .mockResolvedValueOnce(makeCapabilities())
      .mockResolvedValueOnce(noChanges)
    vi.spyOn(publishApi, 'publishPullRequest').mockResolvedValue({
      baseBranch: 'main',
      headBranch: 'kratis/feature-9b3c2a3f',
      prNumber: 42,
      prUrl: 'https://github.com/org/repo/pull/42',
    })

    renderModal()

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    })
    fireEvent.click(screen.getByRole('button', { name: /create pull request/i }))

    await waitFor(() => {
      expect(screen.getByText(/pull request created successfully/i)).toBeInTheDocument()
    })

    // Publish success invalidates the capabilities cache; the fresh sandbox answer replaces
    // the stale data in place, without a reopen dance.
    await waitFor(() => {
      expect(screen.getByText(/there are no changes to publish/i)).toBeInTheDocument()
    })
    expect(screen.queryByRole('button', { name: /create pull request/i })).not.toBeInTheDocument()
  })

  it('refetches live capabilities on reopen even within the app-wide staleTime', async () => {
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false, staleTime: 1000 * 60 * 5 } },
    })
    const capabilitiesSpy = vi
      .spyOn(publishApi, 'fetchPublishCapabilities')
      .mockResolvedValueOnce(
        makeCapabilities({
          changeSet: { additions: 0, deletions: 0, digest: 'digest-stale', files: [] },
          incomingCommits: 1,
          status: 'REBASE_REQUIRED',
        }),
      )
      .mockResolvedValueOnce(makeCapabilities({ incomingCommits: 0, status: 'UP_TO_DATE' }))

    const { rerender } = renderModal()
    expect(await screen.findByText(/rebase required/i)).toBeInTheDocument()

    rerender(modalTree({ open: false }))
    rerender(modalTree({ open: true }))

    await waitFor(() => {
      expect(capabilitiesSpy).toHaveBeenCalledTimes(2)
    })
    await waitFor(() => {
      expect(screen.queryByText(/rebase required/i)).not.toBeInTheDocument()
    })
  })

  it('renders rebase required and enables rebase action', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(
      makeCapabilities({
        incomingCommits: 3,
        status: 'REBASE_REQUIRED',
      }),
    )
    const rebaseSpy = vi.spyOn(publishApi, 'rebaseExecution').mockResolvedValue(makeCapabilities())

    renderModal()

    await waitFor(() => {
      expect(
        screen.getByText(/main has 3 new commits\. rebase required before publish\./i),
      ).toBeInTheDocument()
    })

    const rebaseBtns = screen.getAllByRole('button', { name: /rebase onto main/i })
    expect(rebaseBtns.length).toBeGreaterThan(0)

    fireEvent.click(rebaseBtns[0])

    await waitFor(() => {
      expect(rebaseSpy).toHaveBeenCalledWith('chat-123', '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07')
    })
  })

  it('shows a refresh state after rebase and enables publish when the state arrives', async () => {
    let resolveRefresh!: (capabilities: PublishCapabilities) => void
    const refreshed = new Promise<PublishCapabilities>((resolve) => {
      resolveRefresh = resolve
    })
    vi.spyOn(publishApi, 'fetchPublishCapabilities')
      .mockResolvedValueOnce(makeCapabilities({ incomingCommits: 3, status: 'REBASE_REQUIRED' }))
      .mockReturnValueOnce(refreshed)
    vi.spyOn(publishApi, 'rebaseExecution').mockResolvedValue(makeCapabilities())

    renderModal()

    await waitFor(() => {
      expect(screen.getByText(/rebase required before publish/i)).toBeInTheDocument()
    })

    fireEvent.click(screen.getAllByRole('button', { name: /rebase onto main/i })[0])

    await waitFor(() => {
      expect(
        screen.getByText(/rebase complete\. refreshing repository status/i),
      ).toBeInTheDocument()
    })

    expect(screen.queryByText(/rebase required before publish/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /create pull request/i })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: /refreshing status/i })).toBeDisabled()

    await act(async () => {
      resolveRefresh(makeCapabilities())
    })

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    })

    expect(
      screen.queryByText(/rebase complete\. refreshing repository status/i),
    ).not.toBeInTheDocument()
  })

  it('creates pull request when publish button is clicked', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(makeCapabilities())
    const publishSpy = vi.spyOn(publishApi, 'publishPullRequest').mockResolvedValue({
      baseBranch: 'main',
      headBranch: 'kratis/feature-9b3c2a3f',
      prNumber: 42,
      prUrl: 'https://github.com/org/repo/pull/42',
    })

    renderModal()

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    })

    fireEvent.click(screen.getByRole('button', { name: /create pull request/i }))

    await waitFor(() => {
      expect(publishSpy).toHaveBeenCalledWith(
        'chat-123',
        '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07',
        expect.objectContaining({
          branchName: 'kratis/feature-9b3c2a3f',
          digest: 'digest-total-1',
          squash: true,
          title: 'feat: new feature',
        }),
      )
    })
  })

  it('renders update target when target is UPDATE_PR', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(
      makeCapabilities({
        target: {
          branchName: 'kratis/feature-9b3c2a3f',
          kind: 'UPDATE_PR',
          prNumber: 42,
        },
      }),
    )

    renderModal()

    await waitFor(() => {
      expect(screen.getByText(/updates pr #42/i)).toBeInTheDocument()
      expect(screen.getByRole('button', { name: /update pr/i })).toBeInTheDocument()
    })
  })

  it('renders error and handles rebase conflict escalation', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(makeCapabilities())
    vi.spyOn(publishApi, 'publishPullRequest').mockRejectedValue(
      new ApiError('conflict on target branch', 409),
    )
    const rebaseRetestSpy = vi.spyOn(publishApi, 'requestRebaseAndRetest').mockResolvedValue()

    renderModal({ executionStatus: 'IDLE' })

    await waitFor(() => {
      expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    })

    fireEvent.click(screen.getByRole('button', { name: /create pull request/i }))

    await waitFor(() => {
      expect(screen.getByText(/conflict on target branch/i)).toBeInTheDocument()
    })

    const escalateBtn = screen.getByRole('button', { name: /ask agent to rebase & retest/i })
    expect(escalateBtn).toBeInTheDocument()

    fireEvent.click(escalateBtn)

    await waitFor(() => {
      expect(rebaseRetestSpy).toHaveBeenCalledWith(
        'chat-123',
        '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07',
      )
    })
  })

  it('keeps the rebase-and-retest prompt server-owned', () => {
    const source = readFileSync(
      join(process.cwd(), 'src', 'components', 'session', 'diff', 'publish-modal.tsx'),
      'utf8',
    )

    expect(source).not.toContain('conflict with the latest commits')
    expect(source).not.toContain('Rebase your branch onto origin/')
    expect(source).not.toContain('steerExecution')
  })

  it('shows an offline state instead of publish actions when the environment is TERMINATED', async () => {
    const capabilitiesSpy = vi.spyOn(publishApi, 'fetchPublishCapabilities')
    const downloadSpy = vi.spyOn(publishApi, 'downloadPatchFile').mockResolvedValue(undefined)

    renderModal({ environmentId: 'env-1', environmentStatus: 'TERMINATED' })

    expect(await screen.findByText(/publishing needs a running environment/i)).toBeInTheDocument()
    expect(screen.queryByText(/there are no changes to publish/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /create pull request/i })).not.toBeInTheDocument()
    expect(capabilitiesSpy).not.toHaveBeenCalled()
    expect(resumeMutateMock).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: /download diff/i }))
    expect(downloadSpy).toHaveBeenCalledWith('chat-123', '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07')
  })

  it('wakes a sleeping environment on open and shows the waking spinner until connected', async () => {
    const capabilitiesSpy = vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(
      makeCapabilities(),
    )

    const { rerender } = renderModal({
      environmentId: 'env-1',
      environmentStatus: 'SLEEPING',
    })

    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
    expect(
      await screen.findByText(/waking environment to check repository status/i),
    ).toBeInTheDocument()
    expect(screen.queryByText(/publishing needs a running environment/i)).not.toBeInTheDocument()
    expect(capabilitiesSpy).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: /retry wake/i }))
    expect(resumeMutateMock).toHaveBeenCalledTimes(2)

    rerender(modalTree({ environmentId: 'env-1', environmentStatus: 'PENDING_CONNECT' }))
    expect(screen.getByText(/waking environment to check repository status/i)).toBeInTheDocument()
    expect(capabilitiesSpy).not.toHaveBeenCalled()

    rerender(modalTree({ environmentId: 'env-1', environmentStatus: 'CONNECTED' }))
    await waitFor(() => {
      expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    })
    expect(capabilitiesSpy).toHaveBeenCalledTimes(1)
  })

  it('shows an actionable error state when the wake request fails', async () => {
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isError: true,
      isPending: false,
      mutate: resumeMutateMock,
    } as unknown as ReturnType<typeof useResumeEnvironment>)

    renderModal({ environmentId: 'env-1', environmentStatus: 'SLEEPING' })

    expect(await screen.findByText(/could not wake the environment/i)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /retry wake/i })).toBeInTheDocument()
  })

  it('does not wake a connected environment on open', () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(makeCapabilities())

    renderModal({ environmentId: 'env-1', environmentStatus: 'CONNECTED' })

    expect(resumeMutateMock).not.toHaveBeenCalled()
  })

  describe('sanitizeBranchName', () => {
    it('replaces spaces and invalid git ref characters with underscores', () => {
      expect(sanitizeBranchName('feat/my feature branch!')).toBe('feat/my_feature_branch_')
      expect(sanitizeBranchName('feature:test*1?2~[3]^4')).toBe('feature_test_1_2__3__4')
      expect(sanitizeBranchName('valid-branch.name_123/sub')).toBe('valid-branch.name_123/sub')
    })

    it('enforces git sequence-based ref rules (dots, slashes, and .lock components)', () => {
      // consecutive dots
      expect(sanitizeBranchName('feature..branch')).toBe('feature_branch')
      // leading slash, dot, or dash
      expect(sanitizeBranchName('/leading/slash')).toBe('_leading/slash')
      expect(sanitizeBranchName('.leading.dot')).toBe('_leading.dot')
      expect(sanitizeBranchName('-leading-dash')).toBe('_leading-dash')
      // empty components (consecutive slashes)
      expect(sanitizeBranchName('feature//branch')).toBe('feature/branch')
      // component starting with dot
      expect(sanitizeBranchName('feature/.hidden')).toBe('feature/_hidden')
      // trailing slash and dot removed by default
      expect(sanitizeBranchName('feature/branch/')).toBe('feature/branch')
      expect(sanitizeBranchName('feature/branch.')).toBe('feature/branch')
      // trailing or embedded .lock component replaced
      expect(sanitizeBranchName('feature.lock')).toBe('feature_lock')
      expect(sanitizeBranchName('feature.lock/sub')).toBe('feature_lock/sub')
      // allowTrailingSlash retains single trailing slash while typing
      expect(sanitizeBranchName('feature/', true)).toBe('feature/')
    })
  })

  it('sanitizes branch name input in real time when entering spaces and invalid symbols', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(makeCapabilities())

    renderModal()

    const branchInput = await screen.findByLabelText(/branch name/i)
    fireEvent.change(branchInput, { target: { value: 'feature branch with spaces & symbols!' } })

    expect(branchInput).toHaveValue('feature_branch_with_spaces___symbols_')
  })

  it('pre-fills with backend-provided target branch', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockResolvedValue(
      makeCapabilities({
        target: {
          branchName: 'kratis/feature-123',
          kind: 'OPEN_PR',
        },
      }),
    )

    renderModal()

    const branchInput = await screen.findByLabelText(/branch name/i)
    expect(branchInput).toHaveValue('kratis/feature-123')
  })

  it('pre-fills the branch input with the LLM-suggested branch from capabilities', async () => {
    mockPublishCapabilities(
      'chat-123',
      '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07',
      makeCapabilities({
        suggestedBody: '- Implements profile view\n- Runs the full test suite',
        suggestedTitle: 'feat: add user profile',
        target: { branchName: 'feat/add-user-profile', kind: 'OPEN_PR' },
      }),
    )

    renderModal()

    const branchInput = await screen.findByLabelText(/branch name/i)
    expect(branchInput).toHaveValue('feat/add-user-profile')
    expect(screen.getByLabelText(/pull request title/i)).toHaveValue('feat: add user profile')
    expect(screen.getByText(/opens a new pr/i)).toBeInTheDocument()
  })

  it('shows the LLM-suggested branch on the new-PR banner after the previous PR merged', async () => {
    mockPublishCapabilities(
      'chat-123',
      '9b3c2a3f-55b7-47a7-83ac-6b9c592f2a07',
      makeCapabilities({
        previousPrMerged: true,
        suggestedNewBranch: 'feat/after-merge',
        target: { branchName: 'feat/after-merge', kind: 'OPEN_PR_NEW_BRANCH' },
      }),
    )

    renderModal()

    await screen.findByLabelText(/branch name/i)
    expect(screen.getByLabelText(/branch name/i)).toHaveValue('feat/after-merge')
    expect(screen.getByText(/opens a new pr on feat\/after-merge/i)).toBeInTheDocument()
  })
})
