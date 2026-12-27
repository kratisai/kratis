import { afterEach, beforeEach, describe, expect, it } from 'vitest'

import type { RepositoryDto } from '@/types/auth-types'

import { useActivityStore } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'
import { useChatStore } from '@/store/chat-store'
import { useDraftStore } from '@/store/draft-store'
import { useExecutionStore } from '@/store/execution-store'
import { useUIStore } from '@/store/ui-store'
import { useWebSocketStore } from '@/store/websocket-store'

import {
  mockListChatExecutions,
  mockListChats,
  mockListRepositories,
  mockListTeams,
  setupFetchMock,
} from '../support/test-fetch-mocks'
import {
  renderIntegration,
  screen,
  setAuthenticated,
  setUnauthenticated,
  waitFor,
} from '../support/test-render'
import {
  type MockWebSocket,
  setupConnected,
  triggerMockPermissionRequired,
} from '../support/test-websocket'

const TEAM_ID = 'team-1'
const CHAT_ONE = 'chat-1'
const CHAT_TWO = 'chat-2'
const EXEC_A = 'exec-a'
const EXEC_B = 'exec-b'

const repositories: RepositoryDto[] = [
  {
    branch: 'main',
    createdAt: '2024-01-01T00:00:00Z',
    id: 'repo-1',
    ingestionStatus: 'SUCCESS',
    lastIngestedAt: '2024-01-02T00:00:00Z',
    name: 'payments-service',
    repositoryType: 'GENERIC',
    teamId: TEAM_ID,
    updatedAt: '2024-01-01T00:00:00Z',
    url: 'https://github.com/example/payments-service.git',
  },
]

function execution(id: string) {
  return {
    chatId: CHAT_ONE,
    completedAt: null,
    environmentId: `env-${id}`,
    environmentStatus: 'CONNECTED',
    exitCode: null,
    harness: 'OPENCODE',
    id,
    startedAt: '2026-01-01T00:00:00Z',
    status: 'RUNNING',
  }
}

async function renderDesignStage(chatId = CHAT_ONE) {
  const result = renderIntegration([`/chats/${chatId}`])
  await screen.findByTestId('design-stage-view')
  const ws = setupConnected()
  const input = await screen.findByPlaceholderText(/Type a message/i)
  await waitFor(() => {
    expect(input).not.toBeDisabled()
  })
  return { ...result, input, ws }
}

async function renderExecutionStage(executionId = EXEC_A) {
  const result = renderIntegration([`/chats/${CHAT_ONE}/executions/${executionId}`])
  await screen.findByTestId('execution-stage-view')
  const ws: MockWebSocket = setupConnected()
  return { ...result, ws }
}

function setupBaseMocks(chats = [{ id: CHAT_ONE, title: 'Topic One' }]) {
  mockListTeams([
    {
      createdAt: '2024-01-01T00:00:00Z',
      id: TEAM_ID,
      isDefault: true,
      name: 'Test Team',
      role: 'owner',
      tavilyApiKeyConfigured: false,
    },
  ])
  mockListChats(chats)
}

function setupExecutions(executions = [execution(EXEC_A), execution(EXEC_B)]) {
  mockListChatExecutions(executions)
}

describe('Draft retention flow', () => {
  setupFetchMock()

  beforeEach(() => {
    setUnauthenticated()
    useDraftStore.setState({ drafts: {} })
    useActivityStore.setState({ activitiesByExecution: {}, latestTransientActivity: {} })
    useChatStore.getState().clearChats()
    useExecutionStore.setState({
      logs: {},
      subscriberCounts: {},
      terminalFullscreen: false,
      terminalOpen: false,
    })
    useUIStore.setState({
      selectedModelName: 'gpt-4',
      selectedProviderId: 'provider-1',
      sidebarOpen: true,
    })
  })

  afterEach(() => {
    useWebSocketStore.getState().disconnect()
    useAuthStore.getState().logout()
  })

  it('keeps the design-stage chat draft across an execution-stage round trip', async () => {
    setupBaseMocks()
    setupExecutions()
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { input, user } = await renderDesignStage()
    await user.type(input, 'Draft design prompt')

    await screen.findByTestId(`stage-card-run-${EXEC_A}`)
    await user.click(screen.getByTestId(`stage-card-run-${EXEC_A}-activity`))
    await screen.findByTestId('execution-stage-view')

    await user.click(screen.getByTestId('stage-card-design'))
    await screen.findByTestId('design-stage-view')

    expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('Draft design prompt')
  })

  it('keeps steering drafts separate between executions and shows B idle', async () => {
    setupBaseMocks()
    setupExecutions()
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { user } = await renderExecutionStage(EXEC_A)
    const idleBar = await screen.findByText(/Tap to steer agent or provide feedback/i)
    await user.click(idleBar)
    await user.type(await screen.findByLabelText('Steering guidance input'), 'Focus on run A')

    await screen.findByTestId(`stage-card-run-${EXEC_B}-activity`)
    await user.click(screen.getByTestId(`stage-card-run-${EXEC_B}-activity`))

    await waitFor(() => {
      expect(screen.getByText(/Tap to steer agent or provide feedback/i)).toBeInTheDocument()
    })
    expect(screen.queryByLabelText('Steering guidance input')).not.toBeInTheDocument()

    await user.click(screen.getByTestId(`stage-card-run-${EXEC_A}-activity`))
    expect(await screen.findByLabelText('Steering guidance input')).toHaveValue('Focus on run A')
  })

  it('restores a steering draft in the expanded box without another click', async () => {
    setupBaseMocks()
    setupExecutions()
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { user } = await renderExecutionStage(EXEC_A)
    await user.click(await screen.findByText(/Tap to steer agent or provide feedback/i))
    await user.type(await screen.findByLabelText('Steering guidance input'), 'Restore me expanded')

    await screen.findByTestId(`stage-card-run-${EXEC_B}-activity`)
    await user.click(screen.getByTestId(`stage-card-run-${EXEC_B}-activity`))
    await screen.findByText(/Tap to steer agent or provide feedback/i)

    await user.click(screen.getByTestId(`stage-card-run-${EXEC_A}-activity`))

    const restored = await screen.findByLabelText('Steering guidance input')
    expect(restored).toHaveValue('Restore me expanded')
    expect(screen.queryByText(/Tap to steer agent or provide feedback/i)).not.toBeInTheDocument()
  })

  it('empties the design composer after sending a message', async () => {
    setupBaseMocks()
    setupExecutions()
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { input, user, ws } = await renderDesignStage()
    await user.type(input, 'Send this message')
    await user.keyboard('{Enter}')

    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('')
    })
    const chatSend = ws.send.mock.calls
      .map(([payload]) => JSON.parse(payload as string) as { method: string })
      .find((request) => request.method === 'chat.send')
    expect(chatSend).toBeDefined()
  })

  it('keeps a separate chat draft for each topic', async () => {
    setupBaseMocks([
      { id: CHAT_ONE, title: 'Topic One' },
      { id: CHAT_TWO, title: 'Topic Two' },
    ])
    setupExecutions([])
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { input, queryClient, user } = await renderDesignStage(CHAT_ONE)
    queryClient.setQueryData(['chats', TEAM_ID, 'mine', 'active'], [
      { id: CHAT_ONE, title: 'Topic One' },
      { id: CHAT_TWO, title: 'Topic Two' },
    ])
    await user.type(input, 'Draft for topic one')

    await user.click(await screen.findByRole('link', { name: 'Topic Two' }))
    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('')
    })
    await user.type(screen.getByPlaceholderText(/Type a message/i), 'Draft for topic two')

    await user.click(screen.getByRole('link', { name: 'Topic One' }))
    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('Draft for topic one')
    })

    await user.click(screen.getByRole('link', { name: 'Topic Two' }))
    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('Draft for topic two')
    })
  })

  it('keeps a HITL feedback draft across a stage switch', async () => {
    setupBaseMocks()
    setupExecutions([execution(EXEC_A)])
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { user, ws } = await renderExecutionStage(EXEC_A)
    triggerMockPermissionRequired(ws, EXEC_A, 'npm install')
    await screen.findByText('Permission request required')

    await user.click(screen.getByRole('button', { name: 'Message to agent' }))
    await user.type(screen.getByLabelText('Message to agent'), 'Please use pnpm')

    await user.click(screen.getByTestId('stage-card-design'))
    await screen.findByTestId('design-stage-view')
    expect(screen.queryByText('Permission request required')).not.toBeInTheDocument()

    await user.click(screen.getByTestId(`stage-card-run-${EXEC_A}-activity`))
    await screen.findByTestId('execution-stage-view')
    await waitFor(() => {
      expect(screen.queryByText('Permission request required')).not.toBeInTheDocument()
    })

    triggerMockPermissionRequired(ws, EXEC_A, 'npm install')
    await screen.findByText('Permission request required')
    await user.click(screen.getByRole('button', { name: 'Message to agent' }))

    expect(screen.getByLabelText('Message to agent')).toHaveValue('Please use pnpm')
  })

  it('clears the design composer draft when signing out', async () => {
    setupBaseMocks()
    setupExecutions([])
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { input, user } = await renderDesignStage()
    await user.type(input, 'Draft before sign out')

    const teamTrigger = screen.getByText('Test Team').closest('button')
    expect(teamTrigger).not.toBeNull()
    await user.click(teamTrigger!)
    await user.click(await screen.findByRole('menuitem', { name: 'Sign Out' }))

    await waitFor(() => {
      expect(screen.getByPlaceholderText(/Type a message/i)).toHaveValue('')
    })
  })

  it('keeps the Ask Kratis template and fluent slot values across a view round trip', async () => {
    setupBaseMocks([])
    mockListRepositories(repositories)
    setAuthenticated({ teamId: TEAM_ID, userId: 'user-1' })

    const { user } = renderIntegration(['/ask'])
    setupConnected()
    await screen.findByText('What can I help you build today?')

    await user.click(screen.getByText('Plan & Grill'))
    await screen.findByText('Plan a feature in')

    await user.click(await screen.findByRole('button', { name: /select repository/i }))
    await user.click(await screen.findByText('payments-service'))
    await user.type(
      screen.getByPlaceholderText('describe the feature...'),
      'OAuth2 authentication flow',
    )

    await user.click(screen.getByRole('link', { name: 'Repos' }))
    await screen.findByRole('heading', { name: 'Repositories' })

    await user.click(screen.getByRole('link', { name: 'Ask Kratis' }))
    await screen.findByText('What can I help you build today?')

    expect(screen.getByText('Plan a feature in')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /payments-service/i })).toBeInTheDocument()
    expect(screen.getByPlaceholderText('describe the feature...')).toHaveValue(
      'OAuth2 authentication flow',
    )
  })
})
