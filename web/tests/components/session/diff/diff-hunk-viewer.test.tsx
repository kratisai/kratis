import { fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import type { DiffCommentDraft } from '@/types/diff-types'

import { buildCommentExtendData, DiffHunkViewer } from '@/components/session/diff/diff-hunk-viewer'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { useExecutionEnvironment } from '@/hooks/use-executions'
import * as diffApi from '@/lib/diff-api'
import { useDiffReviewStore } from '@/store/diff-review-store'

vi.mock('@/hooks/use-executions', () => ({
  useExecutionEnvironment: vi.fn(),
}))

vi.mock('@/hooks/use-environments', () => ({
  useResumeEnvironment: vi.fn(),
}))

const SAMPLE_PATCH = `@@ -10,4 +10,5 @@ function calculateTotal()
 const a = 1;
-const b = 2;
+const b = 3;
+const c = 4;
 return a + b;
`

const MULTI_HUNK_PATCH = `@@ -10,4 +10,4 @@ function calculateTotal()
 const a = 1;
-const b = 2;
+const b = 3;
 const c = 4;
 const d = 5;
@@ -30,6 +30,6 @@ function calculateTotal()
 const x = 1;
-const y = 2;
+const y = 3;
 const z = 3;
 const q = 4;
 const r = 5;
 const s = 6;
`

describe('DiffHunkViewer', () => {
  beforeEach(() => {
    // restoreAllMocks (not clearAllMocks) so a mockResolvedValueOnce left in the
    // queue by an earlier test cannot leak into the next one
    vi.restoreAllMocks()
    vi.mocked(useExecutionEnvironment).mockReturnValue({
      environmentId: 'env-awake',
      environmentStatus: 'CONNECTED',
      isAwake: true,
      isLoading: false,
      isSleeping: false,
    })
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isPending: false,
      mutateAsync: vi.fn(),
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    useDiffReviewStore.setState({
      activeCommentBox: null,
      activeStickyBreadcrumb: null,
      diffViewMode: 'unified',
      draftComments: {},
    })
  })

  it('renders hunk scope header and diff content', () => {
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const container = screen.getByTestId('diff-hunk-viewer')
    expect(container).toBeInTheDocument()
  })

  it('shows expansion buttons and fetches slice on expand', async () => {
    vi.spyOn(diffApi, 'fetchFileSlice').mockResolvedValue({
      lines: ['// expanded context line'],
      path: 'src/calc.ts',
      startLine: 1,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const topExpander = screen.getByTestId('diff-expand-top')
    expect(within(topExpander).getAllByRole('button')).toHaveLength(2)

    fireEvent.click(within(topExpander).getByRole('button', { name: /^show$/i }))
    expect(diffApi.fetchFileSlice).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/calc.ts', 1, 9)

    await waitFor(() => {
      expect(screen.getByText('// expanded context line')).toBeInTheDocument()
    })
  })

  it('supports toggling split and unified view mode from store', () => {
    const { rerender } = render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    expect(screen.getByTestId('diff-hunk-viewer')).toBeInTheDocument()

    // Switch to split mode
    useDiffReviewStore.getState().setDiffViewMode('split')
    rerender(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    expect(screen.getByTestId('diff-hunk-viewer')).toBeInTheDocument()
  })

  it('renders diff viewer on mobile viewport', () => {
    window.innerWidth = 500
    window.dispatchEvent(new Event('resize'))

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    expect(screen.getByTestId('diff-hunk-viewer')).toBeInTheDocument()

    // Restore desktop width
    window.innerWidth = 1024
    window.dispatchEvent(new Event('resize'))
  })

  it('scopes horizontal scrolling to each hunk and keeps expand controls outside the scroll area', () => {
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/calc.ts"
      />,
    )

    // One independent horizontal scroll container per hunk: wide diffs scroll l/r
    // inside their hunk instead of stretching the page
    const scrollers = screen.getAllByTestId(/^diff-hunk-scroll-\d+$/)
    expect(scrollers).toHaveLength(2)
    for (const scroller of scrollers) {
      expect(scroller).toHaveClass('overflow-x-auto')
    }

    // Expand controls live outside the scroll containers so they never scroll away
    const gapButtons = screen.getAllByTitle('Show more lines above')
    expect(gapButtons.length).toBeGreaterThan(0)
    for (const button of gapButtons) {
      for (const scroller of scrollers) {
        expect(scroller.contains(button)).toBe(false)
      }
    }
  })

  it('renders no scroll rail while a hunk has no horizontal overflow', () => {
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/calc.ts"
      />,
    )

    expect(screen.queryByTestId('diff-hunk-scroll-rail-0')).not.toBeInTheDocument()
    expect(screen.queryByTestId('diff-hunk-scroll-rail-1')).not.toBeInTheDocument()
  })

  it('renders one sticky rail per overflowing hunk outside the scroll wrapper', () => {
    const { container } = render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/calc.ts"
      />,
    )

    for (const scroller of container.querySelectorAll<HTMLElement>(
      '.diff-table-scroll-container',
    )) {
      Object.defineProperty(scroller, 'scrollWidth', { configurable: true, value: 1200 })
      Object.defineProperty(scroller, 'clientWidth', { configurable: true, value: 400 })
      fireEvent.scroll(scroller)
    }

    const rails = screen.getAllByTestId(/^diff-hunk-scroll-rail-/)
    expect(rails).toHaveLength(2)

    const scrollers = screen.getAllByTestId(/^diff-hunk-scroll-\d+$/)
    expect(scrollers).toHaveLength(2)
    rails.forEach((rail, index) => {
      expect(rail).toHaveClass('sticky', 'bottom-0', 'min-h-2')
      expect(rail).toHaveAttribute('tabindex', '0')
      expect(screen.getByTestId(`diff-hunk-scroll-rail-${index}`)).toBe(rail)
      expect(scrollers[index]?.contains(rail)).toBe(false)
      expect(screen.getByTestId(`diff-hunk-block-${index}`)).toContainElement(rail)
    })
  })

  it('renders full git diff payload including git header and hunks', () => {
    const fullGitPatch = `diff --git a/control-plane/src/main/java/com/kratisai/controlplane/service/ChatFluxRegistry.java b/control-plane/src/main/java/com/kratisai/controlplane/service/ChatFluxRegistry.java
index 191f8cb..45e4ba8 100644
--- a/control-plane/src/main/java/com/kratisai/controlplane/service/ChatFluxRegistry.java
+++ b/control-plane/src/main/java/com/kratisai/controlplane/service/ChatFluxRegistry.java
@@ -22,6 +22,10 @@ public class ChatFluxRegistry {
         activeStreams.put(chatId, managedFlux);
     }
 
+    public void remove(UUID chatId) {
+        activeStreams.remove(chatId);
+    }
+
     public Flux<ClientPayload.ChatStreamPayload> get(UUID chatId) {
         return activeStreams.get(chatId);
     }
`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={fullGitPatch}
        path="control-plane/src/main/java/com/kratisai/controlplane/service/ChatFluxRegistry.java"
      />,
    )

    const container = screen.getByTestId('diff-hunk-viewer')
    expect(container).toHaveTextContent('public class ChatFluxRegistry {')
    expect(container).toHaveTextContent('public void remove(UUID chatId)')
    expect(container).toHaveTextContent('activeStreams.remove(chatId);')
  })

  it('suppresses top expander when diff starts at line 1', () => {
    const patchAtLine1 = `@@ -1,4 +1,5 @@\n const a = 1;\n+const b = 2;\n const c = 3;\n const d = 4;\n`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={patchAtLine1}
        path="src/start.ts"
      />,
    )

    expect(screen.queryByTestId('diff-expand-top')).not.toBeInTheDocument()
    expect(screen.getByTestId('diff-expand-bottom')).toBeInTheDocument()
  })

  it('suppresses bottom expander when expanding bottom reaches EOF', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice').mockResolvedValue({
      lines: ['// last line of file'],
      path: 'src/calc.ts',
      startLine: 15,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const bottomExpander = screen.getByTestId('diff-expand-bottom')
    fireEvent.click(within(bottomExpander).getByRole('button', { name: /^show$/i }))
    expect(sliceSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/calc.ts', 15, 25)

    await waitFor(() => {
      // The short slice signals EOF, so the bottom expander is suppressed
      expect(screen.queryByTestId('diff-expand-bottom')).not.toBeInTheDocument()
    })
  })

  it('suppresses bottom expander when expanding bottom returns an empty slice', async () => {
    vi.spyOn(diffApi, 'fetchFileSlice').mockResolvedValue({
      lines: [],
      path: 'src/calc.ts',
      startLine: 15,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const bottomExpander = screen.getByTestId('diff-expand-bottom')
    fireEvent.click(within(bottomExpander).getByRole('button', { name: /^show$/i }))

    await waitFor(() => {
      expect(screen.queryByTestId('diff-expand-bottom')).not.toBeInTheDocument()
    })
  })

  it('shows the bottom expander for a hunk that ends well before the end of the file', () => {
    const midFilePatch = `@@ -40,4 +40,5 @@\n const a = 1;\n+const b = 2;\n const c = 3;\n const d = 4;\n const e = 5;\n`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={midFilePatch}
        path="src/mid.ts"
      />,
    )

    expect(screen.getByTestId('diff-expand-top')).toBeInTheDocument()
    expect(screen.getByTestId('diff-expand-bottom')).toBeInTheDocument()
  })

  it('does not crash in split mode when a comment is attached to an added-only line', () => {
    useDiffReviewStore.setState({ diffViewMode: 'split' })

    const addedOnlyPatch = `@@ -1,1 +1,2 @@\n const a = 1;\n+const b = 2;\n`
    const comment: DiffCommentDraft = {
      comment: 'review note',
      createdAt: 1,
      id: 'c1',
      line: 2,
      path: 'src/add.ts',
      side: 'new',
    }

    expect(() =>
      render(
        <DiffHunkViewer
          chatId="chat-1"
          comments={[comment]}
          executionId="exec-1"
          patch={addedOnlyPatch}
          path="src/add.ts"
        />,
      ),
    ).not.toThrow()
  })

  describe('buildCommentExtendData', () => {
    it('places a new-side comment only in the new file map', () => {
      const comment: DiffCommentDraft = {
        comment: 'note',
        createdAt: 1,
        id: 'c-new',
        line: 32,
        path: 'src/c.ts',
        side: 'new',
      }

      const { newFile, oldFile } = buildCommentExtendData([comment])

      expect(newFile['32'].data.comments).toEqual([comment])
      expect(oldFile['32']).toBeUndefined()
    })

    it('places an old-side comment only in the old file map', () => {
      const comment: DiffCommentDraft = {
        comment: 'note',
        createdAt: 1,
        id: 'c-old',
        line: 32,
        path: 'src/c.ts',
        side: 'old',
      }

      const { newFile, oldFile } = buildCommentExtendData([comment])

      expect(oldFile['32'].data.comments).toEqual([comment])
      expect(newFile['32']).toBeUndefined()
    })

    it('defaults comments without a side to the new side', () => {
      const comment: DiffCommentDraft = {
        comment: 'legacy note',
        createdAt: 1,
        id: 'c-legacy',
        line: 32,
        path: 'src/c.ts',
      }

      const { newFile, oldFile } = buildCommentExtendData([comment])

      expect(newFile['32'].data.comments).toEqual([comment])
      expect(oldFile['32']).toBeUndefined()
    })

    it('keeps old-side and new-side comments on the same line in their own maps', () => {
      const oldComment: DiffCommentDraft = {
        comment: 'old-side note',
        createdAt: 1,
        id: 'c-old',
        line: 32,
        path: 'src/c.ts',
        side: 'old',
      }
      const newComment: DiffCommentDraft = {
        comment: 'new-side note',
        createdAt: 1,
        id: 'c-new',
        line: 32,
        path: 'src/c.ts',
        side: 'new',
      }

      const { newFile, oldFile } = buildCommentExtendData([oldComment, newComment])

      expect(oldFile['32'].data.comments).toEqual([oldComment])
      expect(newFile['32'].data.comments).toEqual([newComment])
    })

    it('groups multiple comments on the same line and side', () => {
      const first: DiffCommentDraft = {
        comment: 'first note',
        createdAt: 1,
        id: 'c1',
        line: 10,
        path: 'src/c.ts',
        side: 'new',
      }
      const second: DiffCommentDraft = {
        comment: 'second note',
        createdAt: 1,
        id: 'c2',
        line: 10,
        path: 'src/c.ts',
        side: 'new',
      }

      const { newFile } = buildCommentExtendData([first, second])

      expect(newFile['10'].data.comments).toEqual([first, second])
    })
  })

  it('renders the bottom expander for a multi-hunk patch whose last hunk is far down the file', () => {
    const deepHunkPatch = `@@ -10,4 +10,5 @@ function first()
 const a = 1;
-const b = 2;
+const b = 3;
+const c = 4;
 const d = 5;
 const e = 6;
@@ -300,4 +300,5 @@ function second()
 const x = 1;
-const y = 2;
+const y = 3;
+const z = 4;
 const q = 5;
 const r = 6;
`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={deepHunkPatch}
        path="src/deep.ts"
      />,
    )

    const bottomExpander = screen.getByTestId('diff-expand-bottom')
    expect(within(bottomExpander).getByRole('button', { name: /^show$/i })).toBeInTheDocument()
    expect(within(bottomExpander).getByRole('button', { name: /^more$/i })).toBeInTheDocument()
  })

  it('requests the next slice and renders returned lines when expanding bottom', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice').mockResolvedValue({
      lines: Array.from({ length: 11 }, (_, k) => `// bottom line ${k + 1}`),
      path: 'src/calc.ts',
      startLine: 15,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    fireEvent.click(
      within(screen.getByTestId('diff-expand-bottom')).getByRole('button', { name: /^show$/i }),
    )
    expect(sliceSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/calc.ts', 15, 25)

    await waitFor(() => {
      expect(screen.getByText('// bottom line 1')).toBeInTheDocument()
    })
    expect(screen.getByTestId('diff-expand-bottom')).toBeInTheDocument()
  })

  it('does not render the bottom expander for a deleted file', () => {
    const deletedPatch = `@@ -1,5 +0,0 @@\n-line 1\n-line 2\n-line 3\n-line 4\n-line 5\n`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={deletedPatch}
        path="src/deleted.ts"
      />,
    )

    expect(screen.queryByTestId('diff-expand-bottom')).not.toBeInTheDocument()
  })

  it('does not render the bottom expander for a full-file added file', () => {
    const addedPatch = `@@ -0,0 +1,3 @@\n+line 1\n+line 2\n+line 3\n`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={addedPatch}
        path="src/added.ts"
      />,
    )

    expect(screen.queryByTestId('diff-expand-top')).not.toBeInTheDocument()
    expect(screen.queryByTestId('diff-expand-bottom')).not.toBeInTheDocument()
  })

  it('renders expanders in top, gap, then bottom order', () => {
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    const ordered = [
      screen.getByTestId('diff-expand-top'),
      screen.getByTestId('diff-hunk-block-0'),
      screen.getByTestId('diff-expand-gap-0'),
      screen.getByTestId('diff-hunk-block-1'),
      screen.getByTestId('diff-expand-bottom'),
    ]
    for (let i = 0; i < ordered.length - 1; i++) {
      expect(
        ordered[i].compareDocumentPosition(ordered[i + 1]) & Node.DOCUMENT_POSITION_FOLLOWING,
      ).toBeTruthy()
    }
  })

  it('renders Show and More link buttons between hunks for multi-hunk diffs', () => {
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    const expanders = [
      screen.getByTestId('diff-expand-top'),
      screen.getByTestId('diff-expand-gap-0'),
      screen.getByTestId('diff-expand-bottom'),
    ]
    for (const expander of expanders) {
      expect(within(expander).getAllByRole('button')).toHaveLength(2)
      expect(within(expander).getByRole('button', { name: /^show$/i })).toBeInTheDocument()
      expect(within(expander).getByRole('button', { name: /^more$/i })).toBeInTheDocument()
    }
  })

  it('adds lines to the previous hunk when expanding down between hunks', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice')
    sliceSpy.mockResolvedValueOnce({
      lines: Array.from({ length: 10 }, (_, k) => `// gap line ${k + 1}`),
      path: 'src/multi.ts',
      startLine: 14,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    const gapExpander = screen.getByTestId('diff-expand-gap-0')
    fireEvent.click(within(gapExpander).getByRole('button', { name: /^more$/i }))
    expect(sliceSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/multi.ts', 14, 23)

    await waitFor(() => {
      expect(screen.getByText('// gap line 1')).toBeInTheDocument()
    })

    // Gap lines 24..29 remain, so both between-hunks buttons stay
    expect(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^show$/i }),
    ).toBeInTheDocument()
    expect(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^more$/i }),
    ).toBeInTheDocument()
  })

  it('adds lines to the next hunk when expanding up between hunks', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice')
    sliceSpy.mockResolvedValueOnce({
      lines: Array.from({ length: 10 }, (_, k) => `// gap line ${k + 1}`),
      path: 'src/multi.ts',
      startLine: 20,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    const gapExpander = screen.getByTestId('diff-expand-gap-0')
    fireEvent.click(within(gapExpander).getByRole('button', { name: /^show$/i }))
    expect(sliceSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/multi.ts', 20, 29)

    await waitFor(() => {
      expect(screen.getByText('// gap line 1')).toBeInTheDocument()
    })

    // Gap lines 14..19 remain, so both between-hunks buttons stay
    expect(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^show$/i }),
    ).toBeInTheDocument()
    expect(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^more$/i }),
    ).toBeInTheDocument()
  })

  it('hides the between-hunks buttons once the gap is fully expanded', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice')
    sliceSpy
      .mockResolvedValueOnce({
        lines: Array.from({ length: 10 }, (_, k) => `// gap line ${k + 1}`),
        path: 'src/multi.ts',
        startLine: 14,
      })
      .mockResolvedValueOnce({
        lines: Array.from({ length: 6 }, (_, k) => `// gap line ${k + 11}`),
        path: 'src/multi.ts',
        startLine: 24,
      })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    // Expand down first (lines 14..23), then up (lines 24..29)
    fireEvent.click(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^more$/i }),
    )
    await screen.findByText('// gap line 1')

    fireEvent.click(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^show$/i }),
    )
    expect(sliceSpy).toHaveBeenLastCalledWith('chat-1', 'exec-1', 'src/multi.ts', 24, 29)

    await waitFor(() => {
      expect(screen.getByText('// gap line 16')).toBeInTheDocument()
      expect(screen.queryByTestId('diff-expand-gap-0')).not.toBeInTheDocument()
    })

    // top and bottom expanders remain
    expect(screen.getByTestId('diff-expand-top')).toBeInTheDocument()
    expect(screen.getByTestId('diff-expand-bottom')).toBeInTheDocument()
  })

  it('does not render between-hunks buttons when hunks are adjacent', () => {
    const adjacentHunksPatch = `@@ -5,4 +5,4 @@
 const a = 1;
+const b = 2;
-const c = 3;
 const d = 4;
 const e = 5;
@@ -9,4 +9,4 @@
 const f = 6;
+const g = 7;
-const h = 7;
 const i = 8;
 const j = 9;
`
    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={adjacentHunksPatch}
        path="src/adjacent.ts"
      />,
    )

    // Only top and bottom expanders; no gap between hunks
    expect(screen.getByTestId('diff-expand-top')).toBeInTheDocument()
    expect(screen.getByTestId('diff-expand-bottom')).toBeInTheDocument()
    expect(screen.queryByTestId('diff-expand-gap-0')).not.toBeInTheDocument()
  })

  it('suppresses the between-hunks buttons when the slice fetch fails', async () => {
    vi.spyOn(diffApi, 'fetchFileSlice').mockRejectedValue(new Error('slice fetch failed'))

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    fireEvent.click(
      within(screen.getByTestId('diff-expand-gap-0')).getByRole('button', { name: /^more$/i }),
    )

    await waitFor(() => {
      expect(screen.queryByTestId('diff-expand-gap-0')).not.toBeInTheDocument()
    })
  })

  it('expands the hunk without showing the drawer when the sandbox is awake, even if another team environment is sleeping', async () => {
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice').mockResolvedValue({
      lines: ['// expanded context line'],
      path: 'src/calc.ts',
      startLine: 1,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    fireEvent.click(
      within(screen.getByTestId('diff-expand-top')).getByRole('button', { name: /^show$/i }),
    )

    expect(sliceSpy).toHaveBeenCalledWith('chat-1', 'exec-1', 'src/calc.ts', 1, 9)
    expect(screen.queryByTestId('resume-environment-drawer')).not.toBeInTheDocument()

    await waitFor(() => {
      expect(screen.getByText('// expanded context line')).toBeInTheDocument()
    })
  })

  it('shows the resume drawer instead of expanding when the environment is sleeping', () => {
    const mutateAsync = vi.fn().mockResolvedValue({})
    vi.mocked(useExecutionEnvironment).mockReturnValue({
      environmentId: 'env-sleeping',
      environmentStatus: 'SLEEPING',
      isAwake: false,
      isLoading: false,
      isSleeping: true,
    })
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isPending: false,
      mutateAsync,
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice')

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const topExpander = screen.getByTestId('diff-expand-top')
    fireEvent.click(within(topExpander).getByRole('button', { name: /^show$/i }))

    expect(screen.getByTestId('resume-environment-drawer')).toBeInTheDocument()
    expect(
      screen.getByText('Sandbox environment is sleeping. Resume environment to load more lines.'),
    ).toBeInTheDocument()
    expect(sliceSpy).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: /resume environment/i }))
    expect(mutateAsync).toHaveBeenCalledWith('env-sleeping')
  })

  it('shows the resume drawer for between-hunks expansion when the environment is sleeping', () => {
    const mutateAsync = vi.fn().mockResolvedValue({})
    vi.mocked(useExecutionEnvironment).mockReturnValue({
      environmentId: 'env-sleeping',
      environmentStatus: 'SLEEPING',
      isAwake: false,
      isLoading: false,
      isSleeping: true,
    })
    vi.mocked(useResumeEnvironment).mockReturnValue({
      isPending: false,
      mutateAsync,
    } as unknown as ReturnType<typeof useResumeEnvironment>)
    const sliceSpy = vi.spyOn(diffApi, 'fetchFileSlice')

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={MULTI_HUNK_PATCH}
        path="src/multi.ts"
      />,
    )

    const gapExpander = screen.getByTestId('diff-expand-gap-0')
    fireEvent.click(within(gapExpander).getByRole('button', { name: /^more$/i }))

    expect(within(gapExpander).getByTestId('resume-environment-drawer')).toBeInTheDocument()
    expect(
      screen.getByText('Sandbox environment is sleeping. Resume environment to load more lines.'),
    ).toBeInTheDocument()
    expect(sliceSpy).not.toHaveBeenCalled()

    fireEvent.click(screen.getByRole('button', { name: /resume environment/i }))
    expect(mutateAsync).toHaveBeenCalledWith('env-sleeping')
  })

  it('toggles the resume drawer closed when clicking the same expander twice', () => {
    vi.mocked(useExecutionEnvironment).mockReturnValue({
      environmentId: 'env-sleeping',
      environmentStatus: 'SLEEPING',
      isAwake: false,
      isLoading: false,
      isSleeping: true,
    })

    render(
      <DiffHunkViewer
        chatId="chat-1"
        comments={[]}
        executionId="exec-1"
        patch={SAMPLE_PATCH}
        path="src/calc.ts"
      />,
    )

    const moreButton = within(screen.getByTestId('diff-expand-top')).getByRole('button', {
      name: /^more$/i,
    })
    fireEvent.click(moreButton)
    expect(screen.getByTestId('resume-environment-drawer')).toBeInTheDocument()

    fireEvent.click(moreButton)
    expect(screen.queryByTestId('resume-environment-drawer')).not.toBeInTheDocument()
  })
})
