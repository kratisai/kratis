import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import {
  createMemoryHistory,
  createRootRoute,
  createRoute,
  createRouter,
  RouterProvider,
} from '@tanstack/react-router'
import { StrictMode, useState } from 'react'
import { createRoot } from 'react-dom/client'

import type { ElicitationActivity } from '@/types/execution-activity-types'

import { ActivityElicitation } from '@/components/session/activities/activity-elicitation'
import { DiffInlineComment } from '@/components/session/diff/diff-inline-comment'
import { SteeringBar } from '@/components/session/diff/steering-bar'
import { DesignStageView } from '@/components/topic/design-stage-view'
import { Button } from '@/components/ui/button'
import { AskKratisView } from '@/components/views/ask-kratis-view'
import { useActivityStore } from '@/store/activity-store'
import { useAuthStore } from '@/store/auth-store'
import { useCanvasStore } from '@/store/canvas-store'
import { useChatStore } from '@/store/chat-store'
import { useDiffReviewStore } from '@/store/diff-review-store'
import { useUIStore } from '@/store/ui-store'
import { useWebSocketStore } from '@/store/websocket-store'
import '@/index.css'

const TEAM_ID = 'team-e2e'
const USER = { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' }

const ELICITATION: ElicitationActivity = {
  actionId: 'hitl-e2e',
  collapsed: false,
  executionId: 'exec-a',
  form: {
    properties: {
      target: { title: 'Target', type: 'string' },
    },
    type: 'object',
  },
  id: 'activity-e2e',
  message: 'Choose a deployment target',
  startedAt: '2026-01-01T00:00:00Z',
  state: 'pending_approval',
  type: 'elicitation',
}

type View = 'ask' | 'design-a' | 'design-b' | 'review' | 'run-a' | 'run-b'

const NAV_ITEMS: { id: View; label: string }[] = [
  { id: 'design-a', label: 'Topic A' },
  { id: 'design-b', label: 'Topic B' },
  { id: 'run-a', label: 'Run A' },
  { id: 'run-b', label: 'Run B' },
  { id: 'ask', label: 'Ask Kratis' },
  { id: 'review', label: 'Review' },
]

const queryClient = new QueryClient({
  defaultOptions: {
    mutations: { retry: false },
    queries: { retry: false },
  },
})

function initStores() {
  useActivityStore.setState({ resolveHitl: async () => undefined })
  useAuthStore.getState().login(USER, 'e2e-access-token', 'e2e-refresh-token', 3600)
  useAuthStore.getState().setCurrentTeamId(TEAM_ID)
  useCanvasStore.setState({ canvases: {}, unreadCanvasDocIds: {} })
  useChatStore.setState({ messages: {}, sendingChatIds: new Set() })
  useDiffReviewStore.setState({ activeCommentBox: null, draftComments: {} })
  useUIStore.setState({ selectedModelName: 'gpt-4o', selectedProviderId: 'openai' })
  useWebSocketStore.setState({ error: null, isConnected: true, isConnecting: false })
}

initStores()

function Fixture() {
  const [view, setView] = useState<View>('design-a')

  return (
    <div className="flex min-h-screen flex-col">
      <nav
        aria-label="Workspace navigation"
        className="border-border flex flex-wrap gap-2 border-b p-2"
      >
        {NAV_ITEMS.map((item) => (
          <Button
            aria-pressed={view === item.id}
            key={item.id}
            onClick={() => setView(item.id)}
            size="sm"
            variant={view === item.id ? 'default' : 'outline'}
          >
            {item.label}
          </Button>
        ))}
      </nav>
      <div className="min-h-0 flex-1 overflow-auto p-3">
        {view === 'design-a' && (
          <div className="h-[520px]" data-testid="design-a-view">
            <DesignStageView chatId="chat-a" />
          </div>
        )}
        {view === 'design-b' && (
          <div className="h-[520px]" data-testid="design-b-view">
            <DesignStageView chatId="chat-b" />
          </div>
        )}
        {view === 'run-a' && (
          <div className="mx-auto max-w-2xl space-y-3" data-testid="run-a-view">
            <p className="text-muted-foreground text-xs">Execution A</p>
            <SteeringBar
              chatId="chat-a"
              environmentStatus="CONNECTED"
              executionId="exec-a"
              executionStatus="RUNNING"
            />
          </div>
        )}
        {view === 'run-b' && (
          <div className="mx-auto max-w-2xl space-y-3" data-testid="run-b-view">
            <p className="text-muted-foreground text-xs">Execution B</p>
            <SteeringBar
              chatId="chat-a"
              environmentStatus="CONNECTED"
              executionId="exec-b"
              executionStatus="RUNNING"
            />
          </div>
        )}
        {view === 'ask' && (
          <div className="min-h-[640px]" data-testid="ask-view">
            <AskKratisView />
          </div>
        )}
        {view === 'review' && <ReviewView />}
      </div>
    </div>
  )
}

function ReviewView() {
  const [isDrafting, setIsDrafting] = useState(false)

  return (
    <div className="mx-auto max-w-2xl space-y-4">
      <ActivityElicitation activity={ELICITATION} executionId="exec-a" />
      <section className="border-border space-y-3 rounded-md border p-3">
        <div className="flex items-center justify-between gap-2">
          <span className="text-xs font-semibold">Inline comment draft</span>
          <Button onClick={() => setIsDrafting(true)} size="sm" variant="outline">
            Open comment box
          </Button>
        </div>
        <DiffInlineComment
          comments={[]}
          executionId="exec-a"
          isDrafting={isDrafting}
          line={12}
          onCloseDraft={() => setIsDrafting(false)}
          path="src/app.ts"
          side="new"
        />
      </section>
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
