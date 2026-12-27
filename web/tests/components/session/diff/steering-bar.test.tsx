import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { SteeringBar } from '@/components/session/diff/steering-bar'
import { useResumeEnvironment } from '@/hooks/use-environments'
import * as diffApi from '@/lib/diff-api'
import * as publishApi from '@/lib/publish-api'
import { useDiffReviewStore } from '@/store/diff-review-store'
import { draftKeys, useDraftStore } from '@/store/draft-store'

const resumeMutateMock = vi.fn()

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

describe('SteeringBar', () => {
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
    useDraftStore.setState({ drafts: {} })
    useDiffReviewStore.setState({
      activeCommentBox: null,
      draftComments: {},
    })
  })

  it('renders unfocused idle bar with pending comments count', () => {
    useDiffReviewStore.setState({
      draftComments: {
        'exec-1': [
          { comment: 'Fix test', createdAt: Date.now(), id: 'c1', line: 10, path: 'test.ts' },
          { comment: 'Update docs', createdAt: Date.now(), id: 'c2', line: 20, path: 'docs.md' },
        ],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="RUNNING" />
      </QueryClientProvider>,
    )

    expect(screen.getByText(/2 review comments pending/i)).toBeInTheDocument()

    const bar = screen.getByTestId('steering-bar')
    expect(bar).toHaveClass('relative', 'w-full')
    expect(bar).not.toHaveClass('fixed')
    expect(bar).not.toHaveClass('absolute')
    expect(bar).not.toHaveClass('md:absolute')
  })

  it('switches to focused state on click and dispatches steering with comments', async () => {
    const steerSpy = vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()

    useDiffReviewStore.setState({
      draftComments: {
        'exec-1': [
          { comment: 'Fix null check', createdAt: Date.now(), id: 'c1', line: 12, path: 'app.ts' },
        ],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="RUNNING" />
      </QueryClientProvider>,
    )

    const idleBar = screen.getByText(/1 review comment pending/i)
    fireEvent.click(idleBar)

    const textarea = screen.getByLabelText('Steering guidance input')
    fireEvent.change(textarea, { target: { value: 'Please address these comments' } })

    const sendBtn = screen.getByRole('button', { name: /Send Feedback \(1\)/i })
    fireEvent.click(sendBtn)

    await waitFor(() => {
      expect(steerSpy).toHaveBeenCalledWith('chat-1', 'exec-1', {
        comments: [{ codeSnippet: undefined, comment: 'Fix null check', line: 12, path: 'app.ts' }],
        prompt: 'Please address these comments',
      })
    })
  })

  it('clears orphaned per-comment edit drafts after a successful dispatch', async () => {
    vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()
    useDraftStore.setState({
      drafts: {
        [draftKeys.diffCommentEdit('exec-1', 'c1')]: 'Edited comment text',
        [draftKeys.steering('exec-1')]: 'Please review',
      },
    })
    useDiffReviewStore.setState({
      draftComments: {
        'exec-1': [
          { comment: 'Fix null check', createdAt: Date.now(), id: 'c1', line: 12, path: 'app.ts' },
        ],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="RUNNING" />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByRole('button', { name: /Send Feedback \(1\)/i }))

    await waitFor(() => {
      expect(useDraftStore.getState().drafts).toEqual({})
    })
  })

  it('dispatches steering guidance with Ctrl+Enter', async () => {
    const steerSpy = vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="RUNNING" />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByText(/Tap to steer agent/i))
    const textarea = screen.getByLabelText('Steering guidance input')
    fireEvent.change(textarea, { target: { value: 'Fix the failing check' } })
    fireEvent.keyDown(textarea, { ctrlKey: true, key: 'Enter' })

    await waitFor(() => {
      expect(steerSpy).toHaveBeenCalledWith('chat-1', 'exec-1', {
        comments: [],
        prompt: 'Fix the failing check',
      })
    })
  })

  it('offers a publish shortcut on small screens once the change set is settled', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="COMPLETED" />
      </QueryClientProvider>,
    )

    expect(screen.getAllByRole('button', { name: /publish/i })).not.toHaveLength(0)
    expect(screen.getAllByRole('button', { name: /publish/i })[0]).toHaveClass('hidden', 'md:inline-flex')
  })

  it('hides the publish shortcut while a turn is still running', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="RUNNING" />
      </QueryClientProvider>,
    )

    expect(screen.queryByRole('button', { name: /publish/i })).not.toBeInTheDocument()
  })

  it('opens the publish dialog from the mobile publish shortcut', async () => {
    vi.spyOn(publishApi, 'fetchPublishCapabilities').mockReturnValue(new Promise(() => {}))

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="COMPLETED" />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getAllByRole('button', { name: /publish/i })[0])

    expect(await screen.findByText('Publish Changes')).toBeInTheDocument()
  })

  it('offers publish instead of a dead-end steer box when the execution is COMPLETED', () => {
    const steerSpy = vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" executionStatus="COMPLETED" />
      </QueryClientProvider>,
    )

    expect(screen.getByText(/this execution has finished/i)).toBeInTheDocument()
    expect(screen.queryByText(/Tap to steer agent/i)).not.toBeInTheDocument()
    expect(screen.queryByLabelText('Steering guidance input')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /Send Guidance/i })).not.toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /publish/i })).not.toHaveLength(0)
    expect(steerSpy).not.toHaveBeenCalled()
  })

  it('does not claim the execution finished while the status is still unknown', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar chatId="chat-1" executionId="exec-1" />
      </QueryClientProvider>,
    )

    expect(screen.queryByText(/this execution has finished/i)).not.toBeInTheDocument()
    expect(screen.getByText(/preparing execution/i)).toBeInTheDocument()
    expect(screen.queryByLabelText('Steering guidance input')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /publish/i })).not.toBeInTheDocument()
  })

  it('keeps the steer box for a sleeping environment while the execution can still run', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="SLEEPING"
          executionId="exec-1"
          executionStatus="IDLE"
        />
      </QueryClientProvider>,
    )

    expect(screen.getByText(/Tap to steer agent/i)).toBeInTheDocument()
  })

  it('renders and triggers resume on focus while the environment is asleep', async () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="SLEEPING"
          executionId="exec-1"
          executionStatus="IDLE"
        />
      </QueryClientProvider>,
    )

    expect(screen.getByTestId('steering-bar')).toBeInTheDocument()
    expect(screen.getAllByRole('button', { name: /publish/i }).length).toBeGreaterThan(0)

    fireEvent.click(screen.getByText(/Tap to steer agent/i))
    const textarea = await screen.findByLabelText('Steering guidance input')
    fireEvent.focus(textarea)

    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')
  })

  it('triggers resume once on the first character typed and dispatches the prompt', async () => {
    const steerSpy = vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="SLEEPING"
          executionId="exec-1"
          executionStatus="IDLE"
        />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByText(/Tap to steer agent/i))
    const textarea = await screen.findByLabelText('Steering guidance input')
    fireEvent.change(textarea, { target: { value: 'a' } })
    fireEvent.change(textarea, { target: { value: 'ab' } })

    expect(resumeMutateMock).toHaveBeenCalledTimes(1)
    expect(resumeMutateMock).toHaveBeenCalledWith('env-1')

    fireEvent.click(screen.getByRole('button', { name: /Send Guidance/i }))
    await waitFor(() => {
      expect(steerSpy).toHaveBeenCalledWith('chat-1', 'exec-1', {
        comments: [],
        prompt: 'ab',
      })
    })
  })

  it('allows submitting a prompt while the environment is waking', async () => {
    const steerSpy = vi.spyOn(diffApi, 'steerExecution').mockResolvedValue()

    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="PENDING_CONNECT"
          executionId="exec-1"
          executionStatus="IDLE"
        />
      </QueryClientProvider>,
    )

    fireEvent.click(screen.getByText(/Tap to steer agent/i))
    const textarea = await screen.findByLabelText('Steering guidance input')
    fireEvent.change(textarea, { target: { value: 'Continue' } })
    fireEvent.click(screen.getByRole('button', { name: /Send Guidance/i }))

    await waitFor(() => {
      expect(steerSpy).toHaveBeenCalledWith('chat-1', 'exec-1', {
        comments: [],
        prompt: 'Continue',
      })
    })
    expect(resumeMutateMock).not.toHaveBeenCalled()
  })

  it('renders nothing while the environment is terminated', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <SteeringBar
          chatId="chat-1"
          environmentId="env-1"
          environmentStatus="TERMINATED"
          executionId="exec-1"
          executionStatus="IDLE"
        />
      </QueryClientProvider>,
    )

    expect(screen.queryByTestId('steering-bar')).not.toBeInTheDocument()
  })
})
