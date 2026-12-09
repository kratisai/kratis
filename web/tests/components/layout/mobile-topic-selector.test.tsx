import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { fireEvent, render, screen } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { MobileTopicSelector } from '@/components/layout/mobile-topic-selector'
import * as executionApi from '@/lib/execution-api'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'

const mockNavigate = vi.fn()
let mockPathname = '/chats/chat-1'
let mockParams = {
  docId: undefined as string | undefined,
  executionId: undefined as string | undefined,
  id: 'chat-1' as string | undefined,
}
let mockSearch = { tab: undefined as string | undefined }

vi.mock('@tanstack/react-router', () => ({
  useNavigate: () => mockNavigate,
  useParams: () => mockParams,
  useRouterState: ({
    select,
  }: { select?: (state: { location: { pathname: string } }) => unknown } = {}) =>
    select
      ? select({ location: { pathname: mockPathname } })
      : { location: { pathname: mockPathname } },
  useSearch: () => mockSearch,
}))

describe('MobileTopicSelector', () => {
  let queryClient: QueryClient

  beforeEach(() => {
    vi.clearAllMocks()
    queryClient = new QueryClient({
      defaultOptions: { queries: { retry: false } },
    })
    mockPathname = '/chats/chat-1'
    mockParams = { docId: undefined, executionId: undefined, id: 'chat-1' }
    mockSearch = { tab: undefined }
    useCanvasStore.setState({
      canvases: {
        'chat-1': [
          {
            canvasType: 'SPEC',
            chatId: 'chat-1',
            content: '# Plan',
            documentId: 'doc-1',
            isNewRepo: false,
            title: 'Plan.md',
            version: 1,
          },
        ],
      },
      unreadCanvasDocIds: {},
    })
    vi.spyOn(executionApi, 'listChatExecutions').mockResolvedValue([
      {
        chatId: 'chat-1',
        harness: 'claude-code',
        id: 'exec-1',
        startedAt: '2026-08-30T10:00:00Z',
        status: 'RUNNING',
      },
    ])
  })

  it('renders nothing when not on a chat route', () => {
    mockParams = { docId: undefined, executionId: undefined, id: undefined }
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.queryByTestId('mobile-topic-selector')).not.toBeInTheDocument()
  })

  it('renders nothing and does not fetch executions when on repository route (/repos/repo-1)', () => {
    mockPathname = '/repos/repo-1'
    mockParams = { docId: undefined, executionId: undefined, id: 'repo-1' }

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.queryByTestId('mobile-topic-selector')).not.toBeInTheDocument()
    expect(executionApi.listChatExecutions).not.toHaveBeenCalled()
  })

  it('renders Design & Plan when on chat root route and opens dropdown', async () => {
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.getByText('Design & Plan')).toBeInTheDocument()

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    expect(await screen.findByText('Chat Conversation')).toBeInTheDocument()
    expect(screen.getByText('Plan.md')).toBeInTheDocument()
    expect(await screen.findByText('Run 1')).toBeInTheDocument()
    expect(screen.getByText('Activity Log')).toBeInTheDocument()
    expect(screen.getByText('Changes')).toBeInTheDocument()
  })

  it('navigates to canvas document when clicked in dropdown', async () => {
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    const docItem = await screen.findByText('Plan.md')
    fireEvent.click(docItem)

    expect(mockNavigate).toHaveBeenCalledWith({
      params: { docId: 'doc-1', id: 'chat-1' },
      to: '/chats/$id/canvas/$docId',
    })
  })

  it('navigates to the bare chat route with an explicit marker', async () => {
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })
    fireEvent.click(await screen.findByText('Chat Conversation'))

    expect(mockNavigate).toHaveBeenCalledWith({
      params: { id: 'chat-1' },
      state: { explicitChat: true },
      to: '/chats/$id',
    })
  })

  it('displays active doc title when docId is in route', () => {
    mockParams = { docId: 'doc-1', executionId: undefined, id: 'chat-1' }

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.getByText('Plan.md')).toBeInTheDocument()
  })

  it('displays Run 1 · Changes when viewing changes tab of execution', async () => {
    mockParams = { docId: undefined, executionId: 'exec-1', id: 'chat-1' }
    mockSearch = { tab: 'changes' }

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(await screen.findByText('Run 1 · Changes')).toBeInTheDocument()
  })

  it('navigates to execution activity log from dropdown', async () => {
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    const logItem = await screen.findByText('Activity Log')
    fireEvent.click(logItem)

    expect(mockNavigate).toHaveBeenCalledWith({
      params: { executionId: 'exec-1', id: 'chat-1' },
      search: {},
      to: '/chats/$id/executions/$executionId',
    })
  })

  it('shows activity pulse indicator on mobile trigger when unread documents exist', () => {
    useCanvasStore.setState({
      unreadCanvasDocIds: {
        'chat-1': ['doc-1'],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.getByTestId('mobile-canvas-pulse-indicator')).toBeInTheDocument()
  })

  it('does not show activity pulse indicator when no unread documents exist', () => {
    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.queryByTestId('mobile-canvas-pulse-indicator')).not.toBeInTheDocument()
  })

  it('displays updated badge for unread document in dropdown and clears on selection', async () => {
    useCanvasStore.setState({
      unreadCanvasDocIds: {
        'chat-1': ['doc-1'],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    expect(await screen.findByTestId('mobile-canvas-unread-badge-doc-1')).toBeInTheDocument()

    const docItem = screen.getByText('Plan.md')
    fireEvent.click(docItem)

    expect(useCanvasStore.getState().unreadCanvasDocIds['chat-1']).toEqual([])
    expect(mockNavigate).toHaveBeenCalledWith({
      params: { docId: 'doc-1', id: 'chat-1' },
      to: '/chats/$id/canvas/$docId',
    })
  })

  it('does not show pulse indicator on trigger when user is viewing that unread canvas document', () => {
    mockParams = { docId: 'doc-1', executionId: undefined, id: 'chat-1' }
    useCanvasStore.setState({
      unreadCanvasDocIds: {
        'chat-1': ['doc-1'],
      },
    })

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    expect(screen.queryByTestId('mobile-canvas-pulse-indicator')).not.toBeInTheDocument()
  })

  it('shows the allow-all permission checkbox in the dropdown', async () => {
    useAuthStore.setState({ currentTeamId: null })

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    const checkbox = await screen.findByRole('menuitemcheckbox', {
      name: /auto approve permission requests/i,
    })
    expect(checkbox).toHaveAttribute('aria-checked', 'false')

    const ciCheckbox = await screen.findByRole('menuitemcheckbox', {
      name: /auto-steer on ci failures/i,
    })
    expect(ciCheckbox).toHaveAttribute('aria-checked', 'false')
  })

  it('shows the sleeping icon for a run whose environment is asleep', async () => {
    vi.mocked(executionApi.listChatExecutions).mockResolvedValue([
      {
        chatId: 'chat-1',
        environmentStatus: 'SLEEPING',
        harness: 'claude-code',
        id: 'exec-1',
        startedAt: '2026-08-30T10:00:00Z',
        status: 'IDLE',
      },
    ])

    render(
      <QueryClientProvider client={queryClient}>
        <MobileTopicSelector />
      </QueryClientProvider>,
    )

    const trigger = screen.getByRole('button', { name: /topic navigation menu/i })
    fireEvent.pointerDown(trigger, { pointerType: 'mouse' })

    expect(await screen.findByTestId('mobile-execution-sleeping-icon')).toBeInTheDocument()
  })
})
