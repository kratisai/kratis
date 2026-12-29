import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ThemeProvider, useTheme } from 'next-themes'
import { type ReactNode, StrictMode, useEffect } from 'react'
import { createRoot } from 'react-dom/client'

import type {
  Activity,
  AttachmentActivity,
  CommandExecutionActivity,
  ElicitationActivity,
  PlanActivity,
  ThinkingActivity,
  ToolExecutionActivity,
} from '@/types/execution-activity-types'

import { ExecutionActivityLog } from '@/components/session/execution-activity-log'
import { useActivityStore } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'
import { useExecutionStore } from '@/store/execution-store'
import { useWebSocketStore } from '@/store/websocket-store'
import '@/index.css'

const EXECUTION_ID = 'exec-e2e-activity-log'
const USER = { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' }

function svgDataUrl(svg: string): string {
  return `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`
}

const E2E_IMAGE_ONE = svgDataUrl(`<svg xmlns="http://www.w3.org/2000/svg" width="960" height="600" viewBox="0 0 960 600">
  <defs>
    <linearGradient id="g1" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0" stop-color="#0f172a"/>
      <stop offset="1" stop-color="#1d4ed8"/>
    </linearGradient>
  </defs>
  <rect width="960" height="600" fill="url(#g1)"/>
  <circle cx="170" cy="150" r="92" fill="#f59e0b" opacity="0.9"/>
  <rect x="320" y="110" width="520" height="360" rx="28" fill="#ffffff" opacity="0.12"/>
  <text x="480" y="315" text-anchor="middle" font-family="sans-serif" font-size="64" font-weight="700" fill="#ffffff">Sandbox shot 1</text>
  <text x="480" y="380" text-anchor="middle" font-family="sans-serif" font-size="28" fill="#e2e8f0">960 x 600 - zoom to inspect</text>
</svg>`)

const E2E_IMAGE_TWO = svgDataUrl(`<svg xmlns="http://www.w3.org/2000/svg" width="960" height="600" viewBox="0 0 960 600">
  <defs>
    <linearGradient id="g2" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0" stop-color="#052e16"/>
      <stop offset="1" stop-color="#059669"/>
    </linearGradient>
  </defs>
  <rect width="960" height="600" fill="url(#g2)"/>
  <rect x="110" y="120" width="180" height="360" rx="24" fill="#fde68a" opacity="0.85"/>
  <circle cx="720" cy="180" r="110" fill="#ffffff" opacity="0.15"/>
  <text x="480" y="315" text-anchor="middle" font-family="sans-serif" font-size="64" font-weight="700" fill="#ffffff">Sandbox shot 2</text>
  <text x="480" y="380" text-anchor="middle" font-family="sans-serif" font-size="28" fill="#d1fae5">Second image in the group</text>
</svg>`)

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

function diffActivity(
  id: string,
  path: string,
  oldText: string,
  newText: string,
  index: number,
): ToolExecutionActivity {
  return {
    actionId: `diff-${id}`,
    collapsed: false,
    detail: { diff: { newText, oldText, path } },
    executionId: EXECUTION_ID,
    id,
    startedAt: new Date(Date.UTC(2026, 9, 20, 18, 2, 0, index)).toISOString(),
    state: 'completed',
    taskId: '',
    thought: '',
    toolName: `Edit ${path}`,
    type: 'tool_execution',
  }
}

async function flushReact() {
  await new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()))
  })
}

function imageActivity(id: string, title: string, viewUrl: string): AttachmentActivity {
  return {
    actionId: `attachment:${id}`,
    attachment: { contentType: 'image/svg+xml', id, kind: 'image', title, viewUrl },
    collapsed: false,
    description: `Published ${title}`,
    executionId: EXECUTION_ID,
    id,
    startedAt: new Date(Date.UTC(2026, 9, 20, 17, 32, 12)).toISOString(),
    state: 'completed',
    type: 'attachment',
  }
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

function seedDiffs() {
  const innerOld = [
    "const alpha = 'one'",
    "const bravo = 'two'",
    "const charlie = 'three'",
    "const delta = 'old value'",
    "const echo = 'five'",
    "const foxtrot = 'six'",
    "const golf = 'seven'",
    "const hotel = 'eight'",
  ].join('\n')
  const innerNew = innerOld.replace("'old value'", "'new value'")
  const words = [
    'alpha',
    'bravo',
    'charlie',
    'delta',
    'echo',
    'foxtrot',
    'golf',
    'hotel',
    'india',
    'juliet',
    'kilo',
    'lima',
    'mike',
    'november',
    'oscar',
    'papa',
    'quebec',
    'romeo',
    'sierra',
    'tango',
    'uniform',
    'victor',
    'whiskey',
    'xray',
    'yankee',
    'zulu',
  ]
  const longOld = words.map((word) => `export const ${word} = '${word} value'`).join('\n')
  const longNew = words
    .map((word) =>
      word === 'whiskey'
        ? `export const ${word} = 'updated ${word} value'`
        : `export const ${word} = '${word} value'`,
    )
    .join('\n')
  useActivityStore.setState({
    activitiesByExecution: {
      [EXECUTION_ID]: [
        diffActivity('inner-snippet', 'src/inner-snippet.ts', innerOld, innerNew, 0),
        diffActivity('long-snippet', 'src/long-snippet.ts', longOld, longNew, 1),
      ],
    },
  })
}

function seedImages() {
  useActivityStore.setState({
    activitiesByExecution: {
      [EXECUTION_ID]: [
        imageActivity('e2e-shot-1', 'E2E screenshot 1', E2E_IMAGE_ONE),
        imageActivity('e2e-shot-2', 'E2E screenshot 2', E2E_IMAGE_TWO),
      ],
    },
  })
}

const DEPLOY_QUESTION = {
  description: 'Where should this release go?',
  id: 'target',
  options: [
    {
      description: 'Staging environment',
      id: 'staging',
      kind: 'decision' as const,
      label: 'Deploy to staging',
    },
    {
      description: 'Production environment',
      id: 'prod',
      kind: 'decision' as const,
      label: 'Deploy to production',
    },
  ],
  title: 'Deployment target',
}

const NOTIFY_QUESTION = {
  description: 'Where should the status go?',
  id: 'notify',
  options: [
    { id: 'email', kind: 'decision' as const, label: 'Email status' },
    { id: 'slack', kind: 'decision' as const, label: 'Post to Slack' },
  ],
  required: false,
  title: 'Notify channel',
}

const ROLLBACK_QUESTION = {
  description: 'When should the rollback run?',
  id: 'window',
  options: [
    { id: 'now', kind: 'decision' as const, label: 'Roll back immediately' },
    { id: 'later', kind: 'decision' as const, label: 'Wait for next window' },
  ],
  title: 'Rollback window',
}

const REPLY_QUESTION = {
  description: 'How should the agent respond to the reviewer?',
  id: 'reply',
  options: [{ id: 'post-reply', kind: 'reply' as const, label: 'Post reply' }],
  title: 'Review reply',
}

function elicitationActivity(
  id: string,
  message: string,
  overrides: Partial<ElicitationActivity> = {},
): ElicitationActivity {
  return {
    actionId: id,
    collapsed: false,
    content: { answers: { target: { optionId: 'staging' } } },
    endedAt: new Date(Date.UTC(2026, 9, 20, 18, 5, 0)).toISOString(),
    executionId: EXECUTION_ID,
    id,
    message,
    questions: [DEPLOY_QUESTION],
    resolvedBy: { displayName: 'Ada Lovelace', kind: 'user' },
    response: 'answered',
    startedAt: new Date(Date.UTC(2026, 9, 20, 18, 0, 0)).toISOString(),
    state: 'completed',
    type: 'elicitation',
    ...overrides,
  }
}

function seedQuestionPending() {
  const pending: ElicitationActivity = {
    actionId: 'question-pending-e2e',
    collapsed: false,
    executionId: EXECUTION_ID,
    id: 'question-pending-e2e',
    message: 'Choose a deployment target',
    questions: [DEPLOY_QUESTION],
    startedAt: new Date(Date.UTC(2026, 9, 20, 18, 0, 0)).toISOString(),
    state: 'active',
    type: 'elicitation',
  }
  useActivityStore.setState({ activitiesByExecution: { [EXECUTION_ID]: [pending] } })
}

function seedQuestionStates() {
  const startedAt = new Date(Date.UTC(2026, 9, 20, 18, 0, 0)).toISOString()
  const answeredAt = new Date(Date.UTC(2026, 9, 20, 18, 5, 0)).toISOString()
  const timedOutAt = new Date(Date.UTC(2026, 9, 20, 18, 30, 0)).toISOString()
  const questionActivities: ElicitationActivity[] = [
    elicitationActivity(
      'question-answered',
      'Choose a deployment target',
      {
        content: { answers: { target: { optionId: 'staging' } } },
        endedAt: answeredAt,
        startedAt,
      },
    ),
    elicitationActivity('question-partial', 'Confirm release checks', {
      content: { answers: { target: { optionId: 'staging' } } },
      endedAt: answeredAt,
      questions: [DEPLOY_QUESTION, NOTIFY_QUESTION],
      startedAt,
    }),
    elicitationActivity('question-declined', 'Approve production deploy', {
      content: {},
      endedAt: answeredAt,
      questions: [DEPLOY_QUESTION],
      resolvedBy: { displayName: 'Grace Hopper', kind: 'user' },
      response: 'declined',
      startedAt,
    }),
    elicitationActivity('question-cancelled-user', 'Run database migration', {
      content: {},
      endedAt: answeredAt,
      questions: [DEPLOY_QUESTION],
      resolvedBy: { displayName: 'Grace Hopper', kind: 'user' },
      response: 'cancelled',
      startedAt,
    }),
    elicitationActivity('question-timeout', 'Pick a rollback window', {
      content: {},
      endedAt: timedOutAt,
      questions: [ROLLBACK_QUESTION],
      resolvedBy: { kind: 'timeout' },
      response: 'cancelled',
      startedAt,
    }),
    elicitationActivity('question-cancelled-system', 'Check dependency approval', {
      content: {},
      endedAt: answeredAt,
      questions: [DEPLOY_QUESTION],
      resolvedBy: { kind: 'system' },
      response: 'cancelled',
      startedAt,
    }),
    elicitationActivity('question-form', 'Name the preview environment', {
      content: { environment: 'staging-preview' },
      endedAt: answeredAt,
      form: {
        properties: { environment: { title: 'Environment', type: 'string' } },
        type: 'object',
      },
      questions: undefined,
      startedAt,
    }),
    elicitationActivity('question-suggestion', 'Suggest a workflow improvement', {
      content: { suggestion: 'Cache dependency downloads' },
      endedAt: answeredAt,
      form: {
        properties: { suggestion: { title: 'Suggestion', type: 'string' } },
        type: 'object',
        'x-kratis-suggestion': true,
      },
      questions: undefined,
      startedAt,
    }),
    elicitationActivity('question-reply-failed', 'Reply to review thread', {
      content: {
        answers: {
          reply: {
            optionId: 'post-reply',
            replyError: 'Could not post reply: 403',
            replyPosted: false,
            text: 'The null check is fixed in src/App.tsx.',
          },
        },
      },
      endedAt: answeredAt,
      questions: [REPLY_QUESTION],
      startedAt,
    }),
  ]
  const plan: PlanActivity = {
    actionId: 'plan-e2e',
    collapsed: false,
    executionId: EXECUTION_ID,
    id: 'plan-e2e',
    plan: [
      { content: 'Inspect the activity log', priority: 'high', status: 'in_progress' },
      { content: 'Render resolved questions', priority: 'medium', status: 'pending' },
    ],
    startedAt,
    state: 'active',
    type: 'plan',
  }
  const command: CommandExecutionActivity = {
    actionId: 'command-e2e',
    approvalRequired: false,
    collapsed: true,
    command: 'pnpm test --runInBand activity-log',
    detail: { output: 'Tests passed' },
    executionId: EXECUTION_ID,
    exitCode: 0,
    id: 'command-e2e',
    startedAt,
    state: 'completed',
    type: 'command_execution',
  }
  const fileRead: ToolExecutionActivity = {
    actionId: 'read-e2e',
    collapsed: true,
    detail: {
      kind: 'read',
      locations: [{ path: 'web/src/components/session/execution-activity-log.tsx' }],
    },
    executionId: EXECUTION_ID,
    id: 'read-e2e',
    startedAt,
    state: 'completed',
    taskId: '',
    thought: '',
    toolName: 'Read activity log',
    type: 'tool_execution',
  }
  useActivityStore.setState({
    activitiesByExecution: {
      [EXECUTION_ID]: [...questionActivities, plan, command, fileRead],
    },
  })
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
      seedDiffs: () => Promise<void>;
      seedImages: () => Promise<void>;
      seedQuestionPending: () => Promise<void>;
      seedQuestionStates: () => Promise<void>;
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
  seedDiffs: async () => {
    seedDiffs()
    await flushReact()
  },
  seedImages: async () => {
    seedImages()
    await flushReact()
  },
  seedQuestionPending: async () => {
    seedQuestionPending()
    await flushReact()
  },
  seedQuestionStates: async () => {
    seedQuestionStates()
    await flushReact()
  },
  simulateInPlaceTokenRefresh,
}

function E2EThemeSync({ children }: { children: ReactNode }) {
  const { setTheme } = useTheme()
  useEffect(() => {
    const observer = new MutationObserver(() => {
      setTheme(document.documentElement.classList.contains('dark') ? 'dark' : 'light')
    })
    observer.observe(document.documentElement, { attributeFilter: ['class'], attributes: true })
    return () => observer.disconnect()
  }, [setTheme])
  return children
}

const isMobileViewport = window.matchMedia('(max-width: 767px)').matches
const scrollContainerStyle = isMobileViewport
  ? { minHeight: '100vh' }
  : { height: '640px', overflowY: 'auto' as const }

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <QueryClientProvider client={queryClient}>
      <ThemeProvider
        attribute="class"
        defaultTheme="light"
        enableSystem={false}
        storageKey="kratis-e2e-activity-log-theme"
      >
        <E2EThemeSync>
          <main className="bg-background text-foreground min-h-screen p-4" id="activity-scroll" style={scrollContainerStyle}>
            <ExecutionActivityLog executionId={EXECUTION_ID} />
          </main>
        </E2EThemeSync>
      </ThemeProvider>
    </QueryClientProvider>
  </StrictMode>,
)
