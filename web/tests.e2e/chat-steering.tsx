import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import {
  createMemoryHistory,
  createRootRoute,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import type { CompleteResult, MessageResult, TelemetryResult } from '@/types/websocket-types'

import { DesignStageView } from '@/components/topic/design-stage-view'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'
import { type ChatMessage, useChatStore } from '@/store/chat-store'
import { useUIStore } from '@/store/ui-store'
import { useWebSocketStore } from '@/store/websocket-store'
import '@/index.css'

const CHAT_ID = 'chat-steer'
const TEAM_ID = 'team-e2e'
const USER = { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' }
const AFTER_CANCEL_KEY = 'chat-steering-after-cancel'
const ASSISTANT_LIVE_ID = 'assistant-live-2'

interface ChatSteeringE2E {
  emitChunk: (content: string, messageId?: string) => void
  emitComplete: (turnActive: boolean, messageId?: string) => void
  emitMessage: (content: string, messageId: string, role?: 'assistant' | 'user') => void
  emitTelemetry: (thought: string, taskId?: string, toolName?: string) => void
  getState: () => { replayedAfterCancel: boolean; sentRequests: SentRequest[] }
}

interface SentRequest {
  method: string
  params: Record<string, unknown>
}

declare global {
  interface Window {
    __chatSteeringE2E: ChatSteeringE2E
  }
}

function initialMessages(): ChatMessage[] {
  return [
    {
      content: 'Draft the migration plan for the job runner.',
      id: 'user-history-1',
      role: 'user',
      timestamp: new Date('2026-01-01T00:00:00Z'),
    },
    {
      content: 'I reviewed the current schema and outlined the migration steps.',
      id: 'assistant-history-1',
      role: 'assistant',
      timestamp: new Date('2026-01-01T00:01:00Z'),
    },
  ]
}

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false },
  },
})

const sentRequests: SentRequest[] = []
const replayedAfterCancel = window.localStorage.getItem(AFTER_CANCEL_KEY) === 'true'

useAuthStore.getState().login(USER, 'e2e-access-token', 'e2e-refresh-token', 3600)
useAuthStore.getState().setCurrentTeamId(TEAM_ID)
useCanvasStore.setState({ canvases: {}, unreadCanvasDocIds: {} })
useChatStore.setState({
  currentChatId: CHAT_ID,
  messages: { [CHAT_ID]: initialMessages() },
  pendingMessages: {},
  sendingChatIds: new Set(),
})
useUIStore.setState({ selectedModelName: 'gpt-4o', selectedProviderId: 'openai' })
useWebSocketStore.setState({
  error: null,
  isConnected: true,
  isConnecting: false,
  send: (method, params) => {
    sentRequests.push({ method, params: params as Record<string, unknown> })
    if (method === 'chat.cancel') {
      window.localStorage.setItem(AFTER_CANCEL_KEY, 'true')
      useChatStore.getState().handleMessageRetractResult({
        attempt: 1,
        chatId: CHAT_ID,
        messageId: ASSISTANT_LIVE_ID,
        type: 'message_retract',
      })
      useChatStore.getState().handleCompleteResult({
        chatId: CHAT_ID,
        messageCount: 2,
        messageId: ASSISTANT_LIVE_ID,
        turnActive: false,
        type: 'complete',
      })
    }
  },
})

if (replayedAfterCancel) {
  useChatStore.getState().handleCompleteResult({
    chatId: CHAT_ID,
    messageCount: 2,
    turnActive: false,
    type: 'complete',
  })
}

function emitChunk(content: string, messageId = ASSISTANT_LIVE_ID) {
  useChatStore.getState().handleMessageChunkResult({
    attempt: 1,
    chatId: CHAT_ID,
    content,
    messageId,
    role: 'assistant',
    timestamp: new Date().toISOString(),
    type: 'message_chunk',
  })
}

function emitComplete(turnActive: boolean, messageId?: string) {
  const result: CompleteResult = {
    chatId: CHAT_ID,
    messageCount: 2,
    messageId,
    turnActive,
    type: 'complete',
  }
  useChatStore.getState().handleCompleteResult(result)
}

function emitMessage(content: string, messageId: string, role: 'assistant' | 'user' = 'user') {
  const result: MessageResult = {
    chatId: CHAT_ID,
    content,
    messageId,
    role,
    timestamp: new Date().toISOString(),
    type: 'message',
  }
  useChatStore.getState().handleMessageResult(result)
}

function emitTelemetry(thought: string, taskId?: string, toolName?: string) {
  const result: TelemetryResult = {
    attempt: 1,
    chatId: CHAT_ID,
    event: taskId ? { taskId, thought, toolName: toolName ?? 'read_file' } : { text: thought },
    type: 'telemetry',
  }
  useChatStore.getState().handleTelemetryEvent(CHAT_ID, result)
}

window.__chatSteeringE2E = {
  emitChunk,
  emitComplete,
  emitMessage,
  emitTelemetry,
  getState: () => ({ replayedAfterCancel, sentRequests }),
}

function Fixture() {
  return (
    <div className="bg-background text-foreground flex h-screen flex-col">
      <header className="border-border border-b px-6 py-3">
        <p className="text-muted-foreground text-xs font-medium tracking-wide uppercase">
          Planning
        </p>
        <h1 className="text-sm font-semibold">Job runner migration</h1>
      </header>
      <div className="min-h-0 flex-1">
        <DesignStageView chatId={CHAT_ID} />
      </div>
    </div>
  )
}

const rootRoute = createRootRoute()
const indexRoute = createRoute({
  component: Fixture,
  getParentRoute: () => rootRoute,
  path: '/',
})
const routeTree = rootRoute.addChildren([indexRoute])
const router = createRouter({
  history: createMemoryHistory({ initialEntries: ['/'] }),
  routeTree,
})

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <RouterProvider router={router} />
    </QueryClientProvider>
  </StrictMode>,
)
