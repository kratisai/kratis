import { fireEvent } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import type { PublishCapabilities } from '@/types/diff-types'

import { PublishModal } from '@/components/session/diff/publish-modal'

import {
  jsonResponse,
  mockPublishCapabilities,
  mockPublishPr,
  mockRebaseAndRetest,
  mockRebaseExecution,
  setupFetchMock,
} from '../support/test-fetch-mocks'
import { renderWithProviders, screen, setAuthenticated, waitFor } from '../support/test-render'

const CHAT_ID = 'chat-1'
const EXECUTION_ID = 'exec-1'

function fetchCallsMatching(fragment: string) {
  return vi
    .mocked(globalThis.fetch)
    .mock.calls.filter(([input]) => String(input).includes(fragment))
}

function makeCapabilities(overrides: Partial<PublishCapabilities> = {}): PublishCapabilities {
  return {
    canCreateRepository: false,
    canEscalateToAgent: true,
    changeSet: {
      additions: 20,
      deletions: 5,
      digest: 'cs-digest',
      files: [{ additions: 20, deletions: 5, path: 'src/App.tsx', status: 'MODIFIED' }],
    },
    commitCount: 1,
    defaultBaseBranch: 'main',
    digest: 'digest-1',
    hasUncommittedChanges: false,
    incomingCommits: 3,
    newRepo: false,
    rebaseConflictPaths: [],
    rebaseVerdict: 'NOT_NEEDED',
    repositoryType: 'GITHUB',
    stats: {
      additions: 20,
      commitsAhead: 1,
      deletions: 5,
      formattedSummary: '1 commit (+20, -5 lines)',
      hasChanges: true,
      stagedFiles: 0,
      unstagedFiles: 0,
    },
    suggestedBody: 'Summary of changes.',
    suggestedTitle: 'feat: new feature',
    supportsPullRequests: true,
    target: { branchName: 'kratis/feature-exec-1', kind: 'OPEN_PR' },
    visibilityOptions: [],
    ...overrides,
  }
}

function renderModal(onOpenChange = vi.fn()) {
  renderWithProviders(
    <PublishModal
      chatId={CHAT_ID}
      executionId={EXECUTION_ID}
      onOpenChange={onOpenChange}
      open={true}
    />,
  )
  return onOpenChange
}

describe('Publish rebase gate flow', () => {
  setupFetchMock()

  beforeEach(() => {
    setAuthenticated()
  })

  it('offers only the agent means with the conflicting path for an AGENT verdict', async () => {
    mockPublishCapabilities(
      CHAT_ID,
      EXECUTION_ID,
      makeCapabilities({
        canEscalateToAgent: true,
        rebaseConflictPaths: ['src/App.tsx'],
        rebaseVerdict: 'AGENT',
      }),
    )
    mockRebaseAndRetest(CHAT_ID, EXECUTION_ID)

    renderModal()

    expect(await screen.findByText(/src\/App\.tsx/)).toBeInTheDocument()
    expect(
      screen.getByRole('button', { name: /ask the agent to rebase and retest/i }),
    ).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /rebase onto main/i })).not.toBeInTheDocument()
    expect(screen.queryByLabelText(/branch name/i)).not.toBeInTheDocument()

    fireEvent.click(screen.getByRole('button', { name: /ask the agent to rebase and retest/i }))

    await waitFor(() => {
      expect(fetchCallsMatching('/rebase-and-retest')).toHaveLength(1)
    })
    expect(await screen.findByText(/rebase & retest dispatched to the agent/i)).toBeInTheDocument()
  })

  it('shows the mechanical gate before the form and only advances after rebase succeeds', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, [
      makeCapabilities({ rebaseVerdict: 'MECHANICAL' }),
      makeCapabilities({ incomingCommits: 0, rebaseVerdict: 'NOT_NEEDED' }),
    ])
    mockRebaseExecution(CHAT_ID, EXECUTION_ID, makeCapabilities({ rebaseVerdict: 'NOT_NEEDED' }))

    renderModal()

    const rebaseButtons = await screen.findAllByRole('button', { name: /rebase onto main/i })
    expect(rebaseButtons).toHaveLength(1)
    expect(screen.queryByLabelText(/branch name/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /create pull request/i })).not.toBeInTheDocument()

    fireEvent.click(rebaseButtons[0])

    expect(await screen.findByLabelText(/branch name/i)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /create pull request/i })).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /rebase onto main/i })).not.toBeInTheDocument()
  })

  it('re-gates to the agent after a mechanical REBASE_CONFLICT and needs a second authorisation', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, [
      makeCapabilities({ rebaseVerdict: 'MECHANICAL' }),
      makeCapabilities({ rebaseConflictPaths: ['src/App.tsx'], rebaseVerdict: 'AGENT' }),
    ])
    mockRebaseExecution(
      CHAT_ID,
      EXECUTION_ID,
      jsonResponse({ errors: { errorCode: 'REBASE_CONFLICT' }, message: 'Rebase conflict' }, 409),
    )
    mockRebaseAndRetest(CHAT_ID, EXECUTION_ID)

    renderModal()

    fireEvent.click(await screen.findByRole('button', { name: /rebase onto main/i }))

    expect(
      await screen.findByRole('button', { name: /ask the agent to rebase and retest/i }),
    ).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /rebase onto main/i })).not.toBeInTheDocument()
    expect(screen.getByText(/mechanical rebase is no longer possible/i)).toBeInTheDocument()
    expect(screen.getByText(/src\/App\.tsx/)).toBeInTheDocument()
    expect(fetchCallsMatching('/rebase-and-retest')).toHaveLength(0)

    fireEvent.click(screen.getByRole('button', { name: /ask the agent to rebase and retest/i }))

    await waitFor(() => {
      expect(fetchCallsMatching('/rebase-and-retest')).toHaveLength(1)
    })
  })

  it('does not offer the agent when the mechanical rebase fails with PLAN_CHANGED', async () => {
    mockPublishCapabilities(
      CHAT_ID,
      EXECUTION_ID,
      makeCapabilities({ rebaseVerdict: 'MECHANICAL' }),
    )
    mockRebaseExecution(
      CHAT_ID,
      EXECUTION_ID,
      jsonResponse(
        { errors: { errorCode: 'PLAN_CHANGED' }, message: 'Publish plan has changed' },
        409,
      ),
    )

    renderModal()

    fireEvent.click(await screen.findByRole('button', { name: /rebase onto main/i }))

    expect(await screen.findByText(/publish plan has changed/i)).toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: /ask the agent to rebase and retest/i }),
    ).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: /rebase onto main/i })).toBeInTheDocument()
  })

  it('shows the reason and no agent action when canEscalateToAgent is false', async () => {
    mockPublishCapabilities(
      CHAT_ID,
      EXECUTION_ID,
      makeCapabilities({
        canEscalateToAgent: false,
        rebaseConflictPaths: ['src/App.tsx'],
        rebaseVerdict: 'AGENT',
      }),
    )

    const onOpenChange = renderModal()

    expect(await screen.findByText(/agent cannot rebase a finished execution/i)).toBeInTheDocument()
    expect(
      screen.queryByRole('button', { name: /ask the agent to rebase and retest/i }),
    ).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /rebase onto main/i })).not.toBeInTheDocument()

    const closeButtons = screen.getAllByRole('button', { name: /close/i })
    fireEvent.click(closeButtons[closeButtons.length - 1])
    expect(onOpenChange).toHaveBeenCalledWith(false)
  })

  it('shows only the published outcome when the post-publish refetch reports no changes', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, [
      makeCapabilities(),
      makeCapabilities({
        changeSet: { additions: 0, deletions: 0, digest: 'cs-empty', files: [] },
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
      }),
    ])
    mockPublishPr(CHAT_ID, EXECUTION_ID, {
      baseBranch: 'main',
      headBranch: 'kratis/feature-exec-1',
      prNumber: 42,
      prUrl: 'https://github.com/org/repo/pull/42',
    })

    renderModal()

    fireEvent.click(await screen.findByRole('button', { name: /create pull request/i }))

    expect(await screen.findByText(/pull request created successfully/i)).toBeInTheDocument()
    await waitFor(() => {
      expect(fetchCallsMatching('/publish-capabilities')).toHaveLength(2)
    })
    expect(screen.getByText(/pull request created successfully/i)).toBeInTheDocument()
    expect(screen.queryByText(/there are no changes to publish/i)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /create pull request/i })).not.toBeInTheDocument()
  })

  it('keeps the published outcome when the post-publish refetch fails', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, [
      makeCapabilities(),
      jsonResponse({ message: 'Workspace unavailable' }, 503),
    ])
    mockPublishPr(CHAT_ID, EXECUTION_ID, {
      baseBranch: 'main',
      headBranch: 'kratis/feature-exec-1',
      prNumber: 42,
      prUrl: 'https://github.com/org/repo/pull/42',
    })

    renderModal()

    fireEvent.click(await screen.findByRole('button', { name: /create pull request/i }))

    expect(await screen.findByText(/pull request created successfully/i)).toBeInTheDocument()
    await waitFor(() => {
      expect(fetchCallsMatching('/publish-capabilities')).toHaveLength(2)
    })
    expect(screen.getByText(/pull request created successfully/i)).toBeInTheDocument()
    expect(screen.queryByText(/unable to load publish details/i)).not.toBeInTheDocument()
  })

  it('re-gates after a REBASE_REQUIRED publish error and keeps the typed title after rebase', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, [
      makeCapabilities({ digest: 'digest-same', suggestedTitle: 'feat: new feature' }),
      makeCapabilities({
        digest: 'digest-same',
        rebaseVerdict: 'MECHANICAL',
        suggestedTitle: 'Server title during gate',
      }),
      makeCapabilities({
        digest: 'digest-same',
        incomingCommits: 0,
        rebaseVerdict: 'NOT_NEEDED',
        suggestedTitle: 'Server title after rebase',
      }),
    ])
    mockPublishPr(
      CHAT_ID,
      EXECUTION_ID,
      jsonResponse(
        { errors: { errorCode: 'REBASE_REQUIRED' }, message: 'Rebase required before publish' },
        409,
      ),
    )
    mockRebaseExecution(
      CHAT_ID,
      EXECUTION_ID,
      makeCapabilities({ digest: 'digest-same', rebaseVerdict: 'NOT_NEEDED' }),
    )

    renderModal()

    const titleInput = await screen.findByLabelText(/pull request title/i)
    fireEvent.change(titleInput, { target: { value: 'My custom title' } })
    fireEvent.click(screen.getByRole('button', { name: /create pull request/i }))

    fireEvent.click(await screen.findByRole('button', { name: /rebase onto main/i }))

    const restoredTitle = await screen.findByLabelText(/pull request title/i)
    expect(restoredTitle).toHaveValue('My custom title')
    expect(screen.queryByText(/rebase required before publish/i)).not.toBeInTheDocument()
  })

  it('shows the queued message when rebase-and-retest cannot wake the environment', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, makeCapabilities({ rebaseVerdict: 'AGENT' }))
    mockRebaseAndRetest(CHAT_ID, EXECUTION_ID, jsonResponse({ message: 'Wake failed' }, 503))

    renderModal()

    fireEvent.click(
      await screen.findByRole('button', { name: /ask the agent to rebase and retest/i }),
    )

    expect(
      await screen.findByText(
        'The environment could not be woken; the prompt is queued and will run when it resumes.',
      ),
    ).toBeInTheDocument()
  })

  it('shows the unavailable reason when rebase-and-retest returns 409', async () => {
    mockPublishCapabilities(CHAT_ID, EXECUTION_ID, makeCapabilities({ rebaseVerdict: 'AGENT' }))
    mockRebaseAndRetest(
      CHAT_ID,
      EXECUTION_ID,
      jsonResponse({ message: 'This execution cannot be steered' }, 409),
    )

    renderModal()

    fireEvent.click(
      await screen.findByRole('button', { name: /ask the agent to rebase and retest/i }),
    )

    expect(await screen.findByText(/this execution cannot be steered/i)).toBeInTheDocument()
  })
})
