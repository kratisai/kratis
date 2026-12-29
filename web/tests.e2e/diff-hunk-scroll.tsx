import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ThemeProvider } from 'next-themes'
import { type ReactNode, StrictMode } from 'react'
import { createRoot } from 'react-dom/client'

import { ActivityDiffViewer } from '@/components/session/activities/activity-diff'
import { DiffHunkViewer } from '@/components/session/diff/diff-hunk-viewer'
import { useDiffReviewStore } from '@/store/diff-review-store'
import '@/index.css'

const LONG_LINE = `  const value = "${'x'.repeat(380)}"`

const TALL_PATCH = buildTallPatch()
const SHORT_PATCH = `--- a/src/narrow.ts\n+++ b/src/narrow.ts\n@@ -1,3 +1,3 @@\n const a = 1\n-const b = 2\n+const b = 3\n const c = 4\n`
const TRAILING_PATCH = `--- a/src/trailing.ts\n+++ b/src/trailing.ts\n@@ -20,6 +20,7 @@ export function calculate()\n const a = 1\n-const b = 2\n+const b = 3\n+const c = 4\n const d = 5\n const e = 6\n const f = 7\n const g = 8\n`
const DELETED_PATCH = `--- a/src/deleted.ts\n+++ b/src/deleted.ts\n@@ -1,5 +0,0 @@\n-const a = 1\n-const b = 2\n-const c = 3\n-const d = 4\n-const e = 5\n`

function buildTallPatch(): string {
  const contextLines = Array.from({ length: 118 }, () => ` ${LONG_LINE}`)
  const innerLines = [
    ' const first = 1',
    '-const changed = 2',
    '+const changed = 3',
    ...contextLines,
  ]
  const merged = [...innerLines, ' const last = 4'].join('\n')
  const count = innerLines.length
  return `--- a/src/wide.ts\n+++ b/src/wide.ts\n@@ -1,${count} +1,${count} @@ export function wide()\n${merged}\n`
}

function DiffPane({ patch, path, showOther }: { patch: string; path: string; showOther: boolean }) {
  return (
    <div
      className="flex-1 overflow-visible md:relative md:h-[560px] md:overflow-y-auto"
      data-testid="pane"
    >
      <div className="mx-auto space-y-2 p-2 sm:space-y-4 sm:p-4">
        <div
          className="border-border/70 divide-border/60 bg-card divide-y rounded-lg border"
          data-testid="file-card"
        >
          <div className="border-border bg-card sticky top-0 z-10 border-b px-3 py-2 text-xs">
            {path}
          </div>
          <DiffHunkViewer
            chatId="chat-e2e"
            comments={[]}
            executionId="exec-e2e"
            patch={patch}
            path={path}
          />
        </div>
        {showOther && (
          <ActivityDiffViewer
            diff={{
              newText: `const value = "${'x'.repeat(380)}"`,
              oldText: 'const value = "short"',
              path: 'src/other.ts',
            }}
          />
        )}
      </div>
    </div>
  )
}

function Fixture() {
  const search = new URLSearchParams(location.search)
  const layout = search.get('layout') ?? 'single'
  const variant = search.get('variant')
  const showOther = search.get('other') === '1'
  const patch =
    variant === 'trailing'
      ? TRAILING_PATCH
      : variant === 'deleted'
        ? DELETED_PATCH
        : variant === 'short'
          ? SHORT_PATCH
          : TALL_PATCH
  const path =
    variant === 'trailing'
      ? 'src/trailing.ts'
      : variant === 'deleted'
        ? 'src/deleted.ts'
        : variant === 'short'
          ? 'src/narrow.ts'
          : 'src/wide.ts'

  if (layout === 'side-by-side') {
    return (
      <div className="flex min-h-0 min-w-0 flex-1 overflow-visible md:overflow-hidden">
        <div className="border-border/60 hidden min-w-0 flex-1 flex-col overflow-auto border-r xl:flex xl:max-w-[50%]">
          <div className="text-muted-foreground w-full space-y-2 px-2 py-4 text-xs sm:px-4">
            {Array.from({ length: 40 }, (_, index) => (
              <p key={index}>Activity line {index + 1}</p>
            ))}
          </div>
        </div>
        <div className="min-w-0 flex-1 overflow-visible md:overflow-hidden">
          <DiffPane patch={patch} path={path} showOther={showOther} />
        </div>
      </div>
    )
  }

  return <DiffPane patch={patch} path={path} showOther={showOther} />
}

function ThemedApp({ children }: { children: ReactNode }) {
  const search = new URLSearchParams(location.search)
  const theme = search.get('theme') ?? 'light'
  return (
    <ThemeProvider attribute="class" defaultTheme={theme} enableSystem={false}>
      {children}
    </ThemeProvider>
  )
}

useDiffReviewStore.setState({ diffViewMode: 'unified' })

const fixtureSearch = new URLSearchParams(location.search)
if (fixtureSearch.get('variant') === 'trailing') {
  const originalFetch = window.fetch.bind(window)
  window.fetch = async (input, init) => {
    const rawUrl = typeof input === 'string' ? input : input instanceof Request ? input.url : input.toString()
    const url = new URL(rawUrl, location.origin)
    if (url.pathname.endsWith('/diff/context')) {
      const startLine = Number(url.searchParams.get('startLine'))
      const endLine = Number(url.searchParams.get('endLine'))
      const lines = Array.from(
        { length: Math.max(0, endLine - startLine + 1) },
        (_, index) => `const trailingLine${startLine + index} = ${startLine + index}`,
      )
      return new Response(
        JSON.stringify({
          lines,
          path: url.searchParams.get('path') ?? 'src/trailing.ts',
          startLine,
        }),
        { headers: { 'Content-Type': 'application/json' }, status: 200 },
      )
    }
    return originalFetch(input, init)
  }
}

const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <ThemedApp>
      <QueryClientProvider client={queryClient}>
        <Fixture />
      </QueryClientProvider>
    </ThemedApp>
  </StrictMode>,
)
