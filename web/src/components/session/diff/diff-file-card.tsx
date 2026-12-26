import {
  ChevronDown,
  ChevronRight,
  FileCode,
  FileDiff,
  FileMinus,
  FilePlus,
  Loader2,
} from 'lucide-react'
import { useState } from 'react'

import type { DiffCommentDraft, DiffSummaryFileDto } from '@/types/diff-types'
import type { EnvironmentStatus } from '@/types/websocket-types'

import { Button } from '@/components/ui/button'
import { useFileDiff } from '@/hooks/use-diff'
import { useResumeEnvironment } from '@/hooks/use-environments'
import { getImageMimeType, isImageFilePath } from '@/lib/diff-image'
import { cn } from '@/lib/utils'
import { useDiffReviewStore } from '@/store/diff-review-store'

import { DiffHunkViewer } from './diff-hunk-viewer'
import { DiffImageViewer } from './diff-image-viewer'

const EMPTY_COMMENTS: DiffCommentDraft[] = []

interface DiffFileCardProps {
  chatId: string
  environmentId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  file: DiffSummaryFileDto
  onWake?: () => void
}

export function DiffFileCard({
  chatId,
  environmentId,
  environmentStatus,
  executionId,
  file,
  onWake,
}: DiffFileCardProps) {
  const isCollapsed = useDiffReviewStore((state) => state.collapsedFiles[file.path] ?? true)
  const toggleFileCollapsed = useDiffReviewStore((state) => state.toggleFileCollapsed)
  const resumeEnvironment = useResumeEnvironment()
  const draftComments = useDiffReviewStore(
    (state) => state.draftComments[executionId] ?? EMPTY_COMMENTS,
  )
  const fileComments = draftComments.filter((c) => c.path === file.path)
  const [svgViewMode, setSvgViewMode] = useState<'source' | 'visual'>('visual')

  const isImage = Boolean(file.isImage || isImageFilePath(file.path))
  const isSvg =
    isImage &&
    (file.mimeType === 'image/svg+xml' || getImageMimeType(file.path) === 'image/svg+xml')
  const showSourceDiff = !isImage || (isSvg && svgViewMode === 'source')

  const {
    data: fileDiff,
    isError,
    isLoading,
  } = useFileDiff(chatId, executionId, file.path, !isCollapsed && showSourceDiff)

  const handleToggle = () => {
    if (isCollapsed && environmentStatus === 'SLEEPING' && environmentId) {
      if (onWake) {
        onWake()
      } else {
        resumeEnvironment.mutate(environmentId)
      }
    }
    toggleFileCollapsed(file.path)
  }

  const lastSlashIndex = file.path.lastIndexOf('/')
  const dirPath = lastSlashIndex !== -1 ? file.path.slice(0, lastSlashIndex) : ''
  const fileName = lastSlashIndex !== -1 ? file.path.slice(lastSlashIndex + 1) : file.path

  const getStatusIcon = () => {
    switch (file.status) {
      case 'ADDED':
        return <FilePlus className="h-3.5 w-3.5 shrink-0 text-emerald-500" />
      case 'DELETED':
        return <FileMinus className="h-3.5 w-3.5 shrink-0 text-rose-500" />
      case 'RENAMED':
        return <FileDiff className="h-3.5 w-3.5 shrink-0 text-amber-500" />
      default:
        return <FileCode className="h-3.5 w-3.5 shrink-0 text-blue-500" />
    }
  }

  return (
    <div
      className={cn('transition-colors', isCollapsed ? 'opacity-90' : 'opacity-100')}
      data-testid={`diff-file-${file.path}`}
    >
      {/* File Card Header */}
      <div
        className="bg-muted/95 hover:bg-muted/90 border-border/40 sticky top-14 z-10 flex cursor-pointer items-center justify-between gap-0 border-b px-0 py-2 text-xs backdrop-blur-xs transition-colors select-none md:top-0"
        onClick={handleToggle}
      >
        <div className="flex min-w-0 flex-1 items-center gap-1">
          <Button
            aria-label={isCollapsed ? 'Expand file diff' : 'Collapse file diff'}
            className="text-muted-foreground h-4 w-4 shrink-0"
            size="icon"
            variant="ghost"
          >
            {isCollapsed ? (
              <ChevronRight className="h-3.5 w-3.5" />
            ) : (
              <ChevronDown className="h-3.5 w-3.5" />
            )}
          </Button>

          {getStatusIcon()}

          <div
            className="flex min-w-0 items-center font-mono text-xs font-medium"
            title={file.path}
          >
            {dirPath && (
              <>
                <span className="text-muted-foreground truncate">{dirPath}</span>
                <span className="text-muted-foreground/60 shrink-0">/</span>
              </>
            )}
            <span className="text-foreground shrink-0">{fileName}</span>
          </div>

          {fileComments.length > 0 && (
            <span className="bg-primary/15 text-primary py-0.2 rounded-full px-1.5 text-[10px] font-semibold">
              {fileComments.length}
            </span>
          )}
        </div>

        {isSvg && (
          <div
            aria-label="SVG diff view"
            className="bg-muted mr-1.5 flex shrink-0 items-center gap-0.5 rounded-md p-0.5 text-[10px]"
            onClick={(event) => event.stopPropagation()}
            role="group"
          >
            <button
              aria-pressed={svgViewMode === 'visual'}
              className={cn(
                'rounded px-1.5 py-0.5 font-medium transition-colors',
                svgViewMode === 'visual'
                  ? 'bg-background text-foreground shadow-xs'
                  : 'text-muted-foreground hover:text-foreground',
              )}
              data-testid="svg-view-visual"
              onClick={() => setSvgViewMode('visual')}
              type="button"
            >
              Visual Diff
            </button>
            <button
              aria-pressed={svgViewMode === 'source'}
              className={cn(
                'rounded px-1.5 py-0.5 font-medium transition-colors',
                svgViewMode === 'source'
                  ? 'bg-background text-foreground shadow-xs'
                  : 'text-muted-foreground hover:text-foreground',
              )}
              data-testid="svg-view-source"
              onClick={() => setSvgViewMode('source')}
              type="button"
            >
              Source Diff
            </button>
          </div>
        )}

        {/* Change stats */}
        <div className="flex shrink-0 items-center gap-1.5 px-1 font-mono text-[9px] font-medium">
          {file.additions > 0 && (
            <span className="text-emerald-600 dark:text-emerald-400">+{file.additions}</span>
          )}
          {file.deletions > 0 && (
            <span className="text-rose-600 dark:text-rose-400">-{file.deletions}</span>
          )}
        </div>
      </div>

      {/* File Diff Body */}
      {!isCollapsed && (
        <div className="border-border/40 bg-card border-t">
          {isImage && !(isSvg && svgViewMode === 'source') ? (
            <DiffImageViewer chatId={chatId} executionId={executionId} file={file} />
          ) : (
            <>
              {isLoading && (
                <div className="text-muted-foreground flex items-center justify-center gap-2 py-6 text-xs">
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                  <span>Loading file diff...</span>
                </div>
              )}

              {isError && (
                <div className="text-destructive py-4 text-center text-xs">
                  Failed to load diff for this file.
                </div>
              )}

              {fileDiff && (
                <DiffHunkViewer
                  chatId={chatId}
                  comments={fileComments}
                  executionId={executionId}
                  patch={fileDiff.patch}
                  path={file.path}
                  totalLines={fileDiff.totalLines}
                />
              )}
            </>
          )}
        </div>
      )}
    </div>
  )
}
