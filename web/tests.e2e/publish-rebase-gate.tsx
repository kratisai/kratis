import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ThemeProvider } from 'next-themes'
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import type { PublishCapabilities } from '@/types/diff-types'

import { PublishModal } from '@/components/session/diff/publish-modal'
import { useAuthStore } from '@/store/auth-store'
import '@/index.css'

const CHAT_ID = 'chat-e2e'
const EXECUTION_ID = 'exec-e2e'

function baseCapabilities(overrides: Partial<PublishCapabilities> = {}): PublishCapabilities {
  return {
    canCreateRepository: false,
    canEscalateToAgent: true,
    changeSet: {
      additions: 148,
      deletions: 23,
      digest: 'change-set-digest',
      files: [
        {
          additions: 92,
          deletions: 8,
          path: 'web/src/components/session/diff/publish-modal.tsx',
          status: 'MODIFIED',
        },
        {
          additions: 56,
          deletions: 15,
          path: 'web/src/hooks/use-publish-session.ts',
          status: 'ADDED',
        },
      ],
    },
    commitCount: 2,
    defaultBaseBranch: 'main',
    digest: 'digest-1',
    hasUncommittedChanges: false,
    incomingCommits: 4,
    newRepo: false,
    rebaseConflictPaths: [],
    rebaseVerdict: 'NOT_NEEDED',
    repositoryType: 'GITHUB',
    stats: {
      additions: 148,
      commitsAhead: 2,
      deletions: 23,
      formattedSummary: '2 commits (+148, -23 lines)',
      hasChanges: true,
      stagedFiles: 0,
      unstagedFiles: 0,
    },
    suggestedBody:
      'Move the rebase verdict to the server and split the publish dialog into focused views.',
    suggestedTitle: 'feat(publish): add rebase verdict gate',
    supportsPullRequests: true,
    target: { branchName: 'kratis/feature-rebase-gate', kind: 'OPEN_PR' },
    visibilityOptions: [],
    ...overrides,
  }
}

function initialState(): PublishCapabilities {
  const state = new URLSearchParams(location.search).get('state') ?? 'mechanical'
  if (state === 'agent') {
    return baseCapabilities({
      rebaseConflictPaths: ['web/src/components/session/diff/publish-modal.tsx'],
      rebaseVerdict: 'AGENT',
    })
  }
  if (state === 'regated') {
    return baseCapabilities({ rebaseVerdict: 'MECHANICAL' })
  }
  if (state === 'published') {
    return baseCapabilities({
      incomingCommits: 0,
      rebaseVerdict: 'NOT_NEEDED',
    })
  }
  return baseCapabilities({ rebaseVerdict: 'MECHANICAL' })
}

let capabilities = initialState()
let rebaseAndRetestCalls = 0
let rebaseCalls = 0

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    headers: { 'Content-Type': 'application/json' },
    status,
  })
}

const originalFetch = window.fetch.bind(window)
window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
  const url =
    typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
  const parsed = new URL(url, location.origin)
  const method = init?.method ?? 'GET'

  if (
    parsed.pathname === `/api/v1/chats/${CHAT_ID}/executions/${EXECUTION_ID}/publish-capabilities`
  ) {
    return json(capabilities)
  }
  if (
    parsed.pathname === `/api/v1/chats/${CHAT_ID}/executions/${EXECUTION_ID}/rebase` &&
    method === 'POST'
  ) {
    rebaseCalls += 1
    const state = new URLSearchParams(location.search).get('state') ?? 'mechanical'
    if (state === 'regated') {
      capabilities = {
        ...capabilities,
        rebaseConflictPaths: ['web/src/components/session/diff/publish-modal.tsx'],
        rebaseVerdict: 'AGENT',
      }
      return json({ errors: { errorCode: 'REBASE_CONFLICT' }, message: 'Rebase conflict' }, 409)
    }
    capabilities = { ...capabilities, incomingCommits: 0, rebaseVerdict: 'NOT_NEEDED' }
    return json(capabilities)
  }
  if (
    parsed.pathname === `/api/v1/chats/${CHAT_ID}/executions/${EXECUTION_ID}/rebase-and-retest` &&
    method === 'POST'
  ) {
    rebaseAndRetestCalls += 1
    return new Response(null, { status: 202 })
  }
  if (
    parsed.pathname === `/api/v1/chats/${CHAT_ID}/executions/${EXECUTION_ID}/publish-pr` &&
    method === 'POST'
  ) {
    capabilities = baseCapabilities({
      changeSet: { additions: 0, deletions: 0, digest: 'empty', files: [] },
      commitCount: 0,
      incomingCommits: 0,
      stats: {
        additions: 0,
        commitsAhead: 0,
        deletions: 0,
        formattedSummary: 'There are no changes to publish',
        hasChanges: false,
        stagedFiles: 0,
        unstagedFiles: 0,
      },
    })
    return json({
      baseBranch: 'main',
      headBranch: 'kratis/feature-rebase-gate',
      prNumber: 47,
      prUrl: 'https://github.com/kratis/workspace/pull/47',
    })
  }
  if (parsed.pathname.endsWith('/credentials')) {
    return json([])
  }
  return originalFetch(input, init)
}

window.__publishRebaseGate = {
  getRebaseAndRetestCalls: () => rebaseAndRetestCalls,
  getRebaseCalls: () => rebaseCalls,
}

declare global {
  interface Window {
    __publishRebaseGate: {
      getRebaseAndRetestCalls: () => number
      getRebaseCalls: () => number
    }
  }
}

useAuthStore.setState({
  accessToken: 'e2e-token',
  currentTeamId: null,
  isAuthenticated: true,
  refreshToken: 'e2e-refresh',
  tokenExpiry: Date.now() + 3_600_000,
  user: { email: 'e2e@kratis.ai', id: 'user-e2e', name: 'E2E User' },
})

const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
const search = new URLSearchParams(location.search)
const theme = search.get('theme') ?? 'light'

function Fixture() {
  return (
    <ThemeProvider attribute="class" defaultTheme={theme} enableSystem={false}>
      <QueryClientProvider client={queryClient}>
        <PublishModal
          chatId={CHAT_ID}
          environmentId="env-e2e"
          environmentStatus="CONNECTED"
          executionId={EXECUTION_ID}
          onOpenChange={() => undefined}
          open
        />
      </QueryClientProvider>
    </ThemeProvider>
  )
}

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <Fixture />
  </StrictMode>,
)
