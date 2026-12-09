import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import type {
  Activity,
  CommandExecutionActivity,
  ThinkingActivity,
} from '@/types/execution-activity-types'

import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { useActivityStore } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'
import { useExecutionStore } from '@/store/execution-store'
import { useWebSocketStore } from '@/store/websocket-store'
import '@/index.css'

const EXECUTION_ID = 'exec-e2e-activity-log'
const USER = { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' }

type SentMessage = { id?: number; method?: string; params?: unknown }

class MockWebSocket {
  static readonly CLOSED = 3
  static readonly CLOSING = 2
  static readonly CONNECTING = 0
  static instances: MockWebSocket[] = []

  static readonly OPEN = 1

  readonly CLOSED = MockWebSocket.CLOSED
  readonly CLOSING = MockWebSocket.CLOSING
  readonly CONNECTING = MockWebSocket.CONNECTING
  onclose: ((event: CloseEvent) => void) | null = null

  onerror: ((event: Event) => void) | null = null
  onmessage: ((event: MessageEvent<string>) => void) | null = null
  onopen: ((event: Event) => void) | null = null
  readonly OPEN = MockWebSocket.OPEN
  readyState = MockWebSocket.CONNECTING
  readonly sent: SentMessage[] = []
  constructor() {
    MockWebSocket.instances.push(this)
  }

  close = () => {
    this.readyState = MockWebSocket.CLOSED
    this.onclose?.({ code: 1000 } as CloseEvent)
  }

  open() {
    this.readyState = MockWebSocket.OPEN
    this.onopen?.(new Event('open'))
  }

  receive(message: unknown) {
    this.onmessage?.({ data: JSON.stringify(message) } as MessageEvent<string>)
  }

  resetSent() {
    this.sent.length = 0
  }

  send(payload: string) {
    try {
      this.sent.push(JSON.parse(payload) as SentMessage)
    } catch {
      this.sent.push({ method: 'unparseable', params: payload })
    }
  }
}

window.WebSocket = MockWebSocket as unknown as typeof WebSocket

const queryClient = new QueryClient()

function appendActivities(count: number, prefix: string) {
  const existing = useActivityStore.getState().activitiesByExecution[EXECUTION_ID] as
    | Activity[]
    | undefined
  const start = existing?.length ?? 0
  const results = Array.from({ length: count }, (_, offset) => ({
    actionId: `${prefix}-${start + offset}`,
    activityType: 'THINKING' as const,
    createdAt: new Date(Date.UTC(2026, 9, 20, 18, 5, 0, start + offset)).toISOString(),
    description: `${prefix} ${start + offset}`,
    executionId: EXECUTION_ID,
    status: 'completed' as const,
    type: 'execution_activity' as const,
  }))
  useActivityStore.getState().handleActivityEvents(results)
}

function appendHitlPrompt() {
  useActivityStore.getState().handleActivityEvents([
    {
      actionId: 'hitl-e2e',
      activityType: 'ELICITATION',
      createdAt: new Date(Date.UTC(2026, 9, 20, 18, 10, 0)).toISOString(),
      description: 'Choose a deployment target',
      detail: {
        hitl: {
          form: { properties: { target: { type: 'string' } }, type: 'object' },
          kind: 'question',
          message: 'Choose a deployment target',
          state: 'awaiting_human',
        },
      },
      executionId: EXECUTION_ID,
      status: 'pending',
      type: 'execution_activity',
    },
  ])
}

function authResult(userId = USER.id) {
  return {
    id: 1,
    jsonrpc: '2.0',
    result: { status: 'authenticated', type: 'auth', userId },
  }
}

function commandActivity(index: number, output: string): CommandExecutionActivity {
  const createdAt = new Date(Date.UTC(2026, 9, 20, 18, 0, 0, index)).toISOString()
  return {
    actionId: `command-${index}`,
    approvalRequired: false,
    collapsed: true,
    command: `pnpm test -- --runInBand case-${index}`,
    detail: { output },
    executionId: EXECUTION_ID,
    id: `command-${index}`,
    startedAt: createdAt,
    state: 'completed',
    type: 'command_execution',
  }
}

async function flushReact() {
  await new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()))
  })
}

function latestMockWebSocket(): MockWebSocket {
  const ws = MockWebSocket.instances.at(-1)
  if (!ws) {
    throw new Error('expected a WebSocket instance')
  }
  return ws
}

function seedActivities(count: number): Activity[] {
  const activities: Activity[] = Array.from({ length: count }, (_, index) => thinkingActivity(index))
  activities.push(commandActivity(count, 'SECRET_OUTPUT'))
  useActivityStore.setState({ activitiesByExecution: { [EXECUTION_ID]: activities } })
  return activities
}

async function simulateInPlaceTokenRefresh() {
  useAuthStore.getState().login(USER, 'token-1', 'refresh-1', 3600)
  useAuthStore.getState().setCurrentTeamId('team-e2e')
  useExecutionStore.setState({ subscriberCounts: { [EXECUTION_ID]: 1 } })

  useWebSocketStore.getState().connect()
  const ws = latestMockWebSocket()
  ws.open()
  ws.receive(authResult())
  await flushReact()

  const activity = thinkingActivity(9999)
  useActivityStore.setState({ activitiesByExecution: { [EXECUTION_ID]: [activity] } })
  ws.resetSent()

  useAuthStore.getState().updateTokens('token-2', 'refresh-2', 3600)
  ws.receive(authResult())
  await flushReact()

  return {
    activities:
      (
        useActivityStore.getState().activitiesByExecution[EXECUTION_ID] as Activity[] | undefined
      )?.length ?? 0,
    methods: ws.sent.map((message) => message.method ?? 'unknown'),
  }
}

function thinkingActivity(index: number): ThinkingActivity {
  const createdAt = new Date(Date.UTC(2026, 9, 20, 17, 32, 12, index)).toISOString()
  return {
    collapsed: true,
    executionId: EXECUTION_ID,
    id: `thinking-${index}`,
    startedAt: createdAt,
    state: 'completed',
    thought: `Replay thought ${index}`,
    type: 'thinking',
  }
}

declare global {
  interface Window {
    __activityLogE2E: {
      appendActivities: (count: number, prefix: string) => Promise<void>;
      appendHitlPrompt: () => Promise<void>;
      flush: () => Promise<void>;
      seed: (count: number) => Promise<void>;
      simulateInPlaceTokenRefresh: () => Promise<{ activities: number; methods: string[] }>;
    };
  }
}

window.__activityLogE2E = {
  appendActivities: async (count, prefix) => {
    appendActivities(count, prefix)
    await flushReact()
  },
  appendHitlPrompt: async () => {
    appendHitlPrompt()
    await flushReact()
  },
  flush: flushReact,
  seed: async (count) => {
    seedActivities(count)
    await flushReact()
  },
  simulateInPlaceTokenRefresh,
}

const isMobileViewport = window.matchMedia('(max-width: 767px)').matches
const scrollContainerStyle = isMobileViewport
  ? { minHeight: '100vh' }
  : { height: '640px', overflowY: 'auto' as const }

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <main className="bg-background text-foreground min-h-screen p-4" id="activity-scroll" style={scrollContainerStyle}>
        <ExecutionActivityLog executionId={EXECUTION_ID} />
      </main>
    </QueryClientProvider>
  </StrictMode>,
)
