import { beforeEach, describe, expect, it, vi } from 'vitest'

import { PrCiStatus } from '@/components/topic/pr-ci-status'
import { useChatExecutions, useInvestigateCiFailure } from '@/hooks/use-executions'

import { renderWithProviders, screen } from '../../support/test-render'

const mutate = vi.fn()

vi.mock('@/hooks/use-executions', () => ({
  useChatExecutions: vi.fn(),
  useInvestigateCiFailure: vi.fn(),
}))

function execution(latestPullRequest: Record<string, unknown>) {
  return {
    data: [{ id: 'exec-1', latestPullRequest }],
  }
}

describe('PrCiStatus', () => {
  beforeEach(() => {
    mutate.mockReset()
    vi.mocked(useInvestigateCiFailure).mockReturnValue({
      isPending: false,
      mutate,
    } as unknown as ReturnType<typeof useInvestigateCiFailure>)
  })

  it('shows the PR number and failed check state', () => {
    vi.mocked(useChatExecutions).mockReturnValue(
      execution({
        prChecksState: 'FAILED',
        prNumber: 42,
        prStatus: 'OPEN',
        prUrl: 'https://github.com/acme/repo/pull/42',
      }) as unknown as ReturnType<typeof useChatExecutions>,
    )

    renderWithProviders(<PrCiStatus chatId="chat-1" executionId="exec-1" />)

    expect(screen.getByText('PR #42 · CI failed')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Investigate CI failure' })).toBeEnabled()
  })

  it('disables investigation while checks are pending', () => {
    vi.mocked(useChatExecutions).mockReturnValue(
      execution({ prChecksState: 'PENDING', prNumber: 42 }) as unknown as ReturnType<
        typeof useChatExecutions
      >,
    )

    renderWithProviders(<PrCiStatus chatId="chat-1" executionId="exec-1" />)

    expect(screen.getByText('PR #42 · CI running')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Investigate CI failure' })).toBeDisabled()
  })

  it('does not render without a published pull request', () => {
    vi.mocked(useChatExecutions).mockReturnValue(
      execution({ prChecksState: 'NONE' }) as unknown as ReturnType<typeof useChatExecutions>,
    )

    renderWithProviders(<PrCiStatus chatId="chat-1" executionId="exec-1" />)

    expect(screen.queryByTestId('pr-ci-status')).not.toBeInTheDocument()
  })

  it('hides when the pull request is merged or closed or execution is completed', () => {
    vi.mocked(useChatExecutions).mockReturnValue(
      execution({ prChecksState: 'FAILED', prNumber: 42, prStatus: 'MERGED' }) as unknown as ReturnType<
        typeof useChatExecutions
      >,
    )
    const { rerender } = renderWithProviders(<PrCiStatus chatId="chat-1" executionId="exec-1" />)
    expect(screen.queryByTestId('pr-ci-status')).not.toBeInTheDocument()

    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          id: 'exec-1',
          latestPullRequest: { prChecksState: 'FAILED', prNumber: 42, prStatus: 'OPEN' },
          status: 'COMPLETED',
        },
      ],
    } as unknown as ReturnType<typeof useChatExecutions>)
    rerender(<PrCiStatus chatId="chat-1" executionId="exec-1" />)
    expect(screen.queryByTestId('pr-ci-status')).not.toBeInTheDocument()
  })

  it('shows wake copy when sleeping and disables while running', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          environmentStatus: 'SLEEPING',
          id: 'exec-1',
          latestPullRequest: { prChecksState: 'FAILED', prNumber: 42, prStatus: 'OPEN' },
          status: 'IDLE',
        },
      ],
    } as unknown as ReturnType<typeof useChatExecutions>)
    const { rerender } = renderWithProviders(<PrCiStatus chatId="chat-1" executionId="exec-1" />)
    expect(screen.getByRole('button', { name: 'Investigate CI failure' })).toHaveTextContent(
      'Wake & investigate',
    )

    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          environmentStatus: 'CONNECTED',
          id: 'exec-1',
          latestPullRequest: { prChecksState: 'FAILED', prNumber: 42, prStatus: 'OPEN' },
          status: 'RUNNING',
        },
      ],
    } as unknown as ReturnType<typeof useChatExecutions>)
    rerender(<PrCiStatus chatId="chat-1" executionId="exec-1" />)
    expect(screen.getByRole('button', { name: 'Investigate CI failure' })).toBeDisabled()
  })
})
