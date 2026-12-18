import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { toast } from 'sonner'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { ExecutionStageView } from '@/components/topic/execution-stage-view'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { useChatExecutions, useHaltExecution } from '@/hooks/use-executions'
import * as diffApi from '@/lib/diff-api'
import * as execApi from '@/lib/execution-api'
import { downloadPatchFile } from '@/lib/publish-api'
import { useActivityStore } from '@/store/activity-store'
import { useDiffReviewStore } from '@/store/diff-review-store'
import { useExecutionStore } from '@/store/execution-store'

let mockSearch: { tab?: string } = { tab: undefined }
const resumeMutateMock = vi.fn()
const haltMutateMock = vi.fn()
const chatSteeringState = vi.hoisted(() => ({ autoSteerCiFailures: false }))

vi.mock('@tanstack/react-router', () => ({
  useSearch: () => mockSearch,
}))

vi.mock('@/hooks/use-chats', async (importOriginal) => {
  const actual = await importOriginal<typeof import('@/hooks/use-chats')>()
  return {
    ...actual,
    useChatCiSteering: () => chatSteeringState.autoSteerCiFailures,
  }
})

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

vi.mock('@/components/session/execution-activity-log', () => ({
  ExecutionActivityLog: () => <div data-testid="activity-log-mock">Mock Activity Log</div>,
}))

vi.mock('@/components/session/diff/execution-diff-tab', () => ({
  ExecutionDiffTab: () => <div data-testid="diff-tab-mock">Mock Diff Tab</div>,
}))

vi.mock('@/hooks/use-executions', () => ({
  useChatExecutions: vi.fn(() => ({
    data: [],
    refetch: vi.fn(),
  })),
  useHaltExecution: vi.fn(() => ({ isPending: false, mutate: vi.fn() })),
  useInvestigateCiFailure: vi.fn(() => ({ isPending: false, mutate: vi.fn() })),
}))

vi.mock('@/lib/activity-log-export', () => ({
  downloadActivityLog: vi.fn(),
}))

vi.mock('@/lib/publish-api', () => ({
  downloadPatchFile: vi.fn(),
}))

vi.mock('sonner', () => ({
  toast: {
    error: vi.fn(),
    success: vi.fn(),
  },
}))

function completedExecution(): execApi.SandboxExecutionDto {
  return {
    chatId: 'session-1',
    completedAt: '2026-01-02T00:00:00.000Z',
    environmentId: 'env-1',
    exitCode: 0,
    harness: 'OPENCODE',
    id: 'exec-1',
    startedAt: '2026-01-01T00:00:00.000Z',
    status: 'COMPLETED',
  }
}

describe('ExecutionStageView', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    mockSearch = { tab: undefined }
    chatSteeringState.autoSteerCiFailures = false
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 1024 })
    Object.defineProperty(window, 'innerHeight', { configurable: true, value: 768 })
    Object.defineProperty(window, 'scrollY', { configurable: true, value: 0 })
    Object.defineProperty(document.documentElement, 'scrollHeight', {
      configurable: true,
      value: 1000,
    })
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    })
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isPending: false,
      mutate: resumeMutateMock,
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    vi.mocked(useHaltExecution).mockReturnValue({
      isPending: false,
      mutate: haltMutateMock,
    } as unknown as ReturnType<typeof useHaltExecution>)
    useActivityStore.setState({ activitiesByExecution: {}, latestTransientActivity: {} })
    useExecutionStore.setState({
      logs: {},
      subscriberCounts: {},
      terminalFullscreen: false,
      terminalHeight: 256,
      terminalOpen: false,
    })
    vi.spyOn(diffApi, 'fetchDiffSummary').mockResolvedValue({
      baseCommit: 'commit-base',
      files: [
        {
          additions: 10,
          deletions: 2,
          isCollapsedByDefault: false,
          path: 'src/app.ts',
          status: 'MODIFIED',
        },
      ],
      headCommit: 'commit-head',
      totalAdditions: 10,
      totalDeletions: 2,
    })
  })

  function renderView(chatId = 'session-1', executionId = 'exec-1') {
    return render(
      <QueryClientProvider client={queryClient}>
        <ExecutionStageView chatId={chatId} executionId={executionId} />
      </QueryClientProvider>,
    )
  }

  it('renders activity log by default with steering bar', async () => {
    renderView()

    expect(await screen.findByTestId('activity-log-mock')).toBeInTheDocument()
    expect(screen.getByTestId('steering-bar')).toBeInTheDocument()
  })

  it('renders the diff tab when the changes sub-tab is selected in the URL', async () => {
    mockSearch = { tab: 'changes' }
    useDiffReviewStore.setState({ diffViewMode: 'split' })

    renderView()

    const diffTab = await screen.findByTestId('diff-tab-mock')
    expect(diffTab).toBeInTheDocument()
    expect(screen.queryByTestId('activity-log-mock')).not.toBeInTheDocument()

    // The changes branch is width-constrained at every flex level so wide diff
    // tables scroll internally instead of stretching the page (or the file cards)
    const diffPane = diffTab.parentElement
    expect(diffPane).not.toBeNull()
    expect(diffPane).toHaveClass('min-w-0')
    expect(diffPane?.parentElement).toHaveClass('min-w-0')
  })

  it('does not duplicate the status indicator in the actions row', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [{ ...completedExecution(), completedAt: null, status: 'RUNNING' }],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    // Status is shown on the stage-nav run card; the actions row must not repeat it
    expect(screen.queryByText('Active')).not.toBeInTheDocument()
  })

  it('does not duplicate the harness badge in the actions row', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [{ ...completedExecution(), harness: 'CLAUDE_CODE' }],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    // Harness is shown on the stage-nav run card; the actions row must not repeat it
    expect(screen.queryByText('Claude Code')).not.toBeInTheDocument()
  })

  it('shows the usage summary (cost and tokens) in the actions row', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          totalSpend: 0.42,
          totalTokens: 1234,
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.getByTestId('execution-usage-summary')).toBeInTheDocument()
    expect(screen.getByText('Tokens:')).toBeInTheDocument()
  })

  it('clears stale activities and subscribes on mount', async () => {
    const clearSpy = vi.spyOn(useActivityStore.getState(), 'clearActivities')
    const subscribeSpy = vi.spyOn(useExecutionStore.getState(), 'subscribeExecution')

    renderView()

    await waitFor(() => {
      expect(subscribeSpy).toHaveBeenCalledWith('exec-1')
    })
    expect(clearSpy).toHaveBeenCalledWith('exec-1')
    expect(useExecutionStore.getState().subscriberCounts['exec-1']).toBe(1)
    clearSpy.mockRestore()
    subscribeSpy.mockRestore()
  })

  it('subscribes once even when the execution refetches', async () => {
    const subscribeSpy = vi.spyOn(useExecutionStore.getState(), 'subscribeExecution')

    const { rerender } = renderView()
    await waitFor(() => {
      expect(subscribeSpy).toHaveBeenCalledTimes(1)
    })

    rerender(
      <QueryClientProvider client={queryClient}>
        <ExecutionStageView chatId="session-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(subscribeSpy).toHaveBeenCalledTimes(1)
    subscribeSpy.mockRestore()
  })

  it('unsubscribes when the view unmounts', async () => {
    const unsubscribeSpy = vi.spyOn(useExecutionStore.getState(), 'unsubscribeExecution')

    const { unmount } = renderView()
    await waitFor(() => {
      expect(useExecutionStore.getState().subscriberCounts['exec-1']).toBe(1)
    })

    unmount()

    expect(unsubscribeSpy).toHaveBeenCalledWith('exec-1')
    expect(useExecutionStore.getState().subscriberCounts['exec-1']).toBeUndefined()
    unsubscribeSpy.mockRestore()
  })

  it('toggles the terminal from the options menu when an execution is running', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [{ ...completedExecution(), completedAt: null, status: 'RUNNING' }],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)
    useExecutionStore.setState({ terminalOpen: false })

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /show terminal/i }))
    expect(useExecutionStore.getState().terminalOpen).toBe(true)

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /hide terminal/i }))
    expect(useExecutionStore.getState().terminalOpen).toBe(false)
  })

  it('halts the execution via the execution halt API from the options menu', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [{ ...completedExecution(), completedAt: null, status: 'RUNNING' }],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)
    useExecutionStore.setState({ terminalOpen: false })

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /halt/i }))

    expect(haltMutateMock).toHaveBeenCalledWith({ chatId: 'session-1', executionId: 'exec-1' })
    expect(useExecutionStore.getState().logs['exec-1']).toBeUndefined()
  })

  it('hides terminal and halt options when there is no execution', async () => {
    const user = userEvent.setup()

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.getByRole('menuitem', { name: /export activity log/i })).toBeInTheDocument()
    expect(screen.queryByRole('menuitem', { name: /show terminal/i })).toBeNull()
    expect(screen.queryByRole('menuitem', { name: /halt/i })).toBeNull()
  })

  it('allows content to flow into the mobile document and keeps the desktop bounded layout', () => {
    renderView()

    const root = screen.getByTestId('execution-stage-view')
    expect(root).toHaveClass('flex-col', 'min-w-0', 'md:h-full', 'md:overflow-hidden')
    expect(root).not.toHaveClass('overflow-hidden')
    expect(root).not.toHaveClass('h-full')

    const bar = screen.getByTestId('steering-bar')
    expect(bar).toHaveClass('relative', 'w-full')
    expect(bar).not.toHaveClass('fixed')
    expect(bar).not.toHaveClass('absolute')
    expect(bar).not.toHaveClass('md:absolute')

    const drawer = screen.getByTestId('bottom-drawer')
    expect(drawer).toHaveClass('shrink-0')
    expect(drawer).toContainElement(bar)

    const activityPane = screen.getByTestId('activity-log-mock').parentElement?.parentElement
    expect(activityPane).not.toHaveClass('pb-20')
  })

  it('auto-hides and restores the bottom drawer as its scroll pane moves', () => {
    renderView()

    const activityPane = screen.getByTestId('activity-log-mock').parentElement?.parentElement
    if (!activityPane) throw new Error('activity pane not found')
    Object.defineProperty(activityPane, 'clientHeight', { configurable: true, value: 300 })
    Object.defineProperty(activityPane, 'scrollHeight', { configurable: true, value: 1000 })

    activityPane.scrollTop = 100
    fireEvent.scroll(activityPane)

    expect(screen.getByTestId('bottom-drawer')).toHaveClass('grid-rows-[0fr]')
    expect(screen.getByTestId('bottom-drawer')).toHaveAttribute('aria-hidden', 'true')

    activityPane.scrollTop = 50
    fireEvent.scroll(activityPane)

    expect(screen.getByTestId('bottom-drawer')).toHaveClass('grid-rows-[1fr]')
    expect(screen.getByTestId('bottom-drawer')).toHaveAttribute('aria-hidden', 'false')
  })

  it('auto-hides and restores the bottom drawer as the document scrolls on mobile', () => {
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: 375 })
    renderView()

    Object.defineProperty(window, 'scrollY', { configurable: true, value: 100 })
    fireEvent(window, new Event('scroll'))

    expect(screen.getByTestId('bottom-drawer')).toHaveClass('grid-rows-[0fr]')

    Object.defineProperty(window, 'scrollY', { configurable: true, value: 50 })
    fireEvent(window, new Event('scroll'))

    expect(screen.getByTestId('bottom-drawer')).toHaveClass('grid-rows-[1fr]')
  })

  it('keeps the bottom drawer visible while the steering textarea is focused', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentStatus: 'CONNECTED',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByText(/Tap to steer agent/i))
    await waitFor(() => {
      expect(document.activeElement).toBe(screen.getByLabelText('Steering guidance input'))
    })

    const activityPane = screen.getByTestId('activity-log-mock').parentElement?.parentElement
    if (!activityPane) throw new Error('activity pane not found')
    Object.defineProperty(activityPane, 'clientHeight', { configurable: true, value: 300 })
    Object.defineProperty(activityPane, 'scrollHeight', { configurable: true, value: 1000 })

    activityPane.scrollTop = 100
    fireEvent.scroll(activityPane)

    expect(screen.getByTestId('bottom-drawer')).toHaveClass('grid-rows-[1fr]')
  })

  it('renders transient status attached to the steering bar in the bottom drawer', () => {
    renderView()

    act(() => {
      useActivityStore.setState({
        latestTransientActivity: {
          'exec-1': {
            actionId: 'transition-SLEEP-1',
            collapsed: true,
            description: 'OpenCode has gone to sleep',
            endedAt: '2026-01-01T00:00:00.000Z',
            executionId: 'exec-1',
            id: 'activity-1',
            startedAt: '2026-01-01T00:00:00.000Z',
            state: 'completed',
            type: 'sleep',
          },
        },
      })
    })

    const drawer = screen.getByTestId('bottom-drawer')
    expect(drawer).toContainElement(screen.getByTestId('transient-activity-status'))
    expect(drawer).toContainElement(screen.getByTestId('steering-bar'))
    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      'Agent is sleeping',
    )
  })

  it('shows waiting for CI completion when auto CI is on with pending checks', () => {
    chatSteeringState.autoSteerCiFailures = true
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentStatus: 'CONNECTED',
          harness: 'OPENCODE',
          latestPullRequest: {
            prChecksState: 'PENDING',
            prNumber: 42,
            prStatus: 'OPEN',
          },
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(
      /waiting for CI completion/,
    )
  })

  it('hides waiting for CI completion when auto CI is off', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentStatus: 'CONNECTED',
          harness: 'OPENCODE',
          latestPullRequest: {
            prChecksState: 'PENDING',
            prNumber: 42,
            prStatus: 'OPEN',
          },
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.queryByTestId('transient-activity-status-label')).not.toBeInTheDocument()
  })

  it('does not render a sleeping banner or manual resume action when asleep', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.queryByTestId('execution-sleeping-banner')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.queryByRole('menuitem', { name: /resume environment/i })).toBeNull()
    expect(resumeMutateMock).not.toHaveBeenCalled()
  })

  it('keeps passive actions passive while the environment is asleep', async () => {
    const user = userEvent.setup()
    vi.mocked(downloadPatchFile).mockResolvedValue(undefined)
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /export activity log/i }))
    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /download diff/i }))

    await waitFor(() => {
      expect(vi.mocked(downloadPatchFile)).toHaveBeenCalledWith('session-1', 'exec-1')
    })
    expect(resumeMutateMock).not.toHaveBeenCalled()
  })

  it('wakes the environment when opening the terminal drawer', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /show terminal/i }))

    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
    expect(useExecutionStore.getState().terminalOpen).toBe(true)
  })

  it('shows immediate waking feedback when steering wakes a sleeping environment', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          harness: 'OPENCODE',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByText(/Tap to steer agent/i))
    const textarea = await screen.findByLabelText('Steering guidance input')
    await user.type(textarea, 'Continue')

    expect(resumeMutateMock).toHaveBeenCalledTimes(1)
    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(/is waking/i)
  })

  it('can wake a different execution after switching executions while one wake is pending', async () => {
    const user = userEvent.setup()
    const execA = {
      ...completedExecution(),
      completedAt: null,
      environmentId: 'env-a',
      environmentStatus: 'SLEEPING' as const,
      id: 'exec-a',
      status: 'IDLE' as const,
    }
    const execB = {
      ...completedExecution(),
      completedAt: null,
      environmentId: 'env-b',
      environmentStatus: 'SLEEPING' as const,
      id: 'exec-b',
      status: 'IDLE' as const,
    }
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [execA, execB],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    const { rerender } = render(
      <QueryClientProvider client={queryClient}>
        <ExecutionStageView chatId="session-1" executionId="exec-a" />
      </QueryClientProvider>,
    )

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /show terminal/i }))
    expect(resumeMutateMock).toHaveBeenCalledWith('env-a')

    rerender(
      <QueryClientProvider client={queryClient}>
        <ExecutionStageView chatId="session-1" executionId="exec-b" />
      </QueryClientProvider>,
    )

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /hide terminal/i }))
    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /show terminal/i }))

    expect(resumeMutateMock).toHaveBeenCalledWith('env-b')
  })

  it('shows immediate waking feedback when opening the terminal wakes a sleeping environment', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          harness: 'OPENCODE',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /show terminal/i }))

    expect(resumeMutateMock).toHaveBeenCalledTimes(1)
    expect(screen.getByTestId('transient-activity-status-label')).toHaveTextContent(/is waking/i)
  })

  it('does not show the sleeping banner when the environment is awake', () => {
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [{ ...completedExecution(), environmentStatus: 'CONNECTED' }],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.queryByTestId('execution-sleeping-banner')).not.toBeInTheDocument()
  })

  it('offers the terminal while the environment is asleep and the run is active', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentId: 'env-1',
          environmentStatus: 'SLEEPING',
          status: 'IDLE',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.getByRole('menuitem', { name: /show terminal/i })).toBeInTheDocument()
    expect(screen.queryByRole('menuitem', { name: /resume environment/i })).toBeNull()
  })

  it('does not offer the terminal for a resumed execution that is not live', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentStatus: 'CONNECTED',
          status: 'COMPLETED',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.queryByRole('menuitem', { name: /show terminal/i })).toBeNull()
    expect(screen.queryByRole('menuitem', { name: /resume environment/i })).toBeNull()
    // The environment is still live, so the run can be halted even though it is not live itself.
    expect(screen.getByRole('menuitem', { name: /halt/i })).toBeInTheDocument()
  })

  it('keeps steering available but hides terminal and halt while the environment is connecting', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          completedAt: null,
          environmentStatus: 'PENDING_CONNECT',
          status: 'RUNNING',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.getByTestId('steering-bar')).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.queryByRole('menuitem', { name: /show terminal/i })).toBeNull()
    expect(screen.queryByRole('menuitem', { name: /halt/i })).toBeNull()
  })

  it('hides terminal, halt and steering when the environment is terminated', async () => {
    const user = userEvent.setup()
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          environmentStatus: 'TERMINATED',
          status: 'RUNNING',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    expect(screen.queryByTestId('steering-bar')).not.toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    expect(screen.queryByRole('menuitem', { name: /show terminal/i })).toBeNull()
    expect(screen.queryByRole('menuitem', { name: /halt/i })).toBeNull()
  })

  it('offers the diff download even when the environment is terminated', async () => {
    const user = userEvent.setup()
    const downloadSpy = vi.mocked(downloadPatchFile).mockResolvedValue(undefined)
    vi.mocked(useChatExecutions).mockReturnValue({
      data: [
        {
          ...completedExecution(),
          environmentStatus: 'TERMINATED',
        },
      ],
      refetch: vi.fn(),
    } as unknown as ReturnType<typeof useChatExecutions>)

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /download diff/i }))

    expect(downloadSpy).toHaveBeenCalledWith('session-1', 'exec-1')
    await waitFor(() => {
      expect(vi.mocked(toast.success)).toHaveBeenCalledWith('Diff downloaded')
    })
  })

  it('shows an error toast when the diff download fails', async () => {
    const user = userEvent.setup()
    vi.mocked(downloadPatchFile).mockRejectedValue(new Error('gone'))

    renderView()

    await user.click(screen.getByRole('button', { name: /activity log options/i }))
    await user.click(screen.getByRole('menuitem', { name: /download diff/i }))

    await waitFor(() => {
      expect(vi.mocked(toast.error)).toHaveBeenCalledWith('Failed to download diff')
    })
  })
})
