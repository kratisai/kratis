import { DiffFile, DiffModeEnum, DiffView } from '@git-diff-view/react'
import '@git-diff-view/react/styles/diff-view.css'
import { useTheme } from 'next-themes'
import { useMemo } from 'react'

import type { ActivityDiff } from '@/types/execution-activity-types'

import { getFileLanguage } from '@/components/session/diff/diff-hunk-viewer'
import { useIsMobile } from '@/hooks/use-is-mobile'
import { buildUnifiedPatch, summarizeDiff } from '@/lib/text-diff'

interface ActivityDiffViewerProps {
  diff: ActivityDiff
}

export function ActivityDiffViewer({ diff }: ActivityDiffViewerProps) {
  const isMobile = useIsMobile()
  const { resolvedTheme } = useTheme()
  const theme = resolvedTheme === 'dark' ? 'dark' : 'light'

  const oldText = diff.oldText ?? ''
  const newText = diff.newText ?? ''
  const path = diff.path ?? ''

  const diffFile = useMemo(() => {
    const patch = buildUnifiedPatch(oldText, newText)
    if (patch === '') return null
    try {
      const fileLang = getFileLanguage(path)
      const file = new DiffFile(
        path,
        '',
        path,
        '',
        [`--- a/${path}\n+++ b/${path}\n${patch}`],
        fileLang,
        fileLang,
      )
      file.initTheme(theme)
      file.initRaw()
      file.buildSplitDiffLines()
      file.buildUnifiedDiffLines()
      file.initSyntax()
      return file
    } catch {
      return null
    }
  }, [newText, oldText, path, theme])

  if (diffFile === null) return null

  return (
    <div
      className="activity-diff-viewer border-border/40 bg-card text-foreground overflow-hidden rounded border font-mono text-xs"
      data-testid="activity-diff-viewer"
    >
      {path !== '' && <div className="text-muted-foreground px-2 py-1">{path}</div>}
      <div className="overflow-x-auto overscroll-x-contain">
        <DiffView
          diffFile={diffFile}
          diffViewFontSize={isMobile ? 9 : 11}
          diffViewHighlight
          diffViewMode={DiffModeEnum.Unified}
          diffViewTheme={theme}
          diffViewWrap={false}
        />
      </div>
    </div>
  )
}

export function DiffSummaryChip({ diff }: { diff: ActivityDiff }) {
  const oldText = diff.oldText ?? ''
  const newText = diff.newText ?? ''
  const { additions, deletions } = useMemo(
    () => summarizeDiff(oldText, newText),
    [newText, oldText],
  )
  if (additions === 0 && deletions === 0) return null

  return (
    <span className="flex shrink-0 items-center gap-1.5 px-1 font-mono text-[9px] font-medium">
      {deletions > 0 && <span className="text-rose-600 dark:text-rose-400">-{deletions}</span>}
      {additions > 0 && (
        <span className="text-emerald-600 dark:text-emerald-400">+{additions}</span>
      )}
    </span>
  )
}
