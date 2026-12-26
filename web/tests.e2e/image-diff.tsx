import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { ThemeProvider } from 'next-themes'
import { createRoot } from 'react-dom/client'

import type { DiffSummaryFileDto, GitDiffStatus } from '@/types/diff-types'

import { DiffFileCard } from '@/components/session/diff/diff-file-card'
import { useDiffReviewStore } from '@/store/diff-review-store'
import '@/index.css'

const FORMATS: Record<string, { assetExt: string; mimeType: string }> = {
  apng: { assetExt: 'apng', mimeType: 'image/apng' },
  avif: { assetExt: 'avif', mimeType: 'image/avif' },
  bmp: { assetExt: 'bmp', mimeType: 'image/bmp' },
  gif: { assetExt: 'gif', mimeType: 'image/gif' },
  ico: { assetExt: 'ico', mimeType: 'image/x-icon' },
  jpeg: { assetExt: 'jpg', mimeType: 'image/jpeg' },
  png: { assetExt: 'png', mimeType: 'image/png' },
  svg: { assetExt: 'svg', mimeType: 'image/svg+xml' },
  webp: { assetExt: 'webp', mimeType: 'image/webp' },
}

const SVG_PATCH = `diff --git a/assets/logo.svg b/assets/logo.svg
--- a/assets/logo.svg
+++ b/assets/logo.svg
@@ -1,7 +1,8 @@
 <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 800 600" width="800" height="600">
-  <rect width="800" height="600" fill="#e0f2fe" />
-  <rect x="80" y="70" width="640" height="460" rx="36" fill="#ffffff" stroke="#93c5fd" stroke-width="4" />
-  <circle cx="285" cy="275" r="105" fill="#2563eb" />
-  <rect x="430" y="330" width="200" height="80" fill="#f97316" />
+  <rect width="800" height="600" fill="#dcfce7" />
+  <rect x="80" y="70" width="640" height="460" rx="36" fill="#ffffff" stroke="#86efac" stroke-width="4" />
+  <circle cx="350" cy="310" r="110" fill="#0891b2" />
+  <rect x="390" y="285" width="210" height="85" fill="#e11d48" />
+  <rect x="500" y="140" width="150" height="80" rx="24" fill="#16a34a" />
   <text x="400" y="505" text-anchor="middle" font-family="sans-serif" font-size="34" fill="#334155">Kratis Logo</text>
 </svg>
`

const params = new URLSearchParams(location.search)
const formatKey = params.get('format') ?? 'png'
const format = FORMATS[formatKey] ?? FORMATS.png
const status = (params.get('status') ?? 'MODIFIED') as GitDiffStatus
const path = `assets/logo.${formatKey}`
const variant = params.get('variant') ?? 'single'

const originalFetch = window.fetch.bind(window)
window.fetch = async (input: RequestInfo | URL, init?: RequestInit) => {
  const url =
    typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url
  const parsed = new URL(url, location.origin)
  if (parsed.pathname.includes('/diff/image')) {
    const side = parsed.searchParams.get('side') === 'old' ? 'old' : 'new'
    return originalFetch(`/tests.e2e/fixtures/images/logo-${side}.${format.assetExt}`)
  }
  if (parsed.pathname.includes('/diff/file')) {
    return new Response(
      JSON.stringify({
        additions: 5,
        deletions: 4,
        patch: SVG_PATCH,
        path,
        totalLines: 11,
      }),
      { headers: { 'Content-Type': 'application/json' }, status: 200 },
    )
  }
  return originalFetch(input, init)
}

const file: DiffSummaryFileDto = {
  additions: status === 'ADDED' ? 1 : 5,
  deletions: status === 'DELETED' ? 1 : 4,
  isCollapsedByDefault: false,
  isImage: true,
  mimeType: format.mimeType,
  path,
  status,
}

useDiffReviewStore.setState({ collapsedFiles: { [path]: false }, diffViewMode: 'unified' })

function Card() {
  return (
    <div className="border-border/70 divide-border/60 bg-card overflow-hidden rounded-lg border shadow-sm">
      <DiffFileCard
        chatId="chat-e2e"
        environmentStatus="CONNECTED"
        executionId="exec-e2e"
        file={file}
      />
    </div>
  )
}

function Fixture() {
  if (variant === 'svg-compare') {
    return (
      <div className="mx-auto max-w-[1400px] space-y-5 p-6" data-testid="image-diff-fixture">
        <header>
          <h1 className="text-xl font-semibold">SVG diff · Visual Diff vs Source Diff</h1>
          <p className="text-muted-foreground mt-1 text-sm">
            The same SVG change shown as a rendered image comparison and as an XML hunk diff.
          </p>
        </header>
        <div className="grid gap-5 lg:grid-cols-2">
          <section className="min-w-0 space-y-2" data-testid="svg-visual-panel">
            <h2 className="text-sm font-semibold">Visual Diff</h2>
            <Card />
          </section>
          <section className="min-w-0 space-y-2" data-testid="svg-source-panel">
            <h2 className="text-sm font-semibold">Source Diff</h2>
            <Card />
          </section>
        </div>
      </div>
    )
  }

  return (
    <div className="mx-auto max-w-5xl space-y-5 p-6" data-testid="image-diff-fixture">
      <header>
        <h1 className="text-xl font-semibold">
          Image diff · {path} · {status}
        </h1>
        <p className="text-muted-foreground mt-1 text-sm">
          Before and after revisions rendered from the diff image endpoint.
        </p>
      </header>
      <Card />
    </div>
  )
}

const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })

createRoot(document.getElementById('root')!).render(
  <ThemeProvider attribute="class" defaultTheme="light" enableSystem={false}>
    <QueryClientProvider client={queryClient}>
      <Fixture />
    </QueryClientProvider>
  </ThemeProvider>,
)
