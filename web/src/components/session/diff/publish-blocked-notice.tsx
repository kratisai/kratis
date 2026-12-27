import { AlertCircle, Download, Loader2, Moon } from 'lucide-react'

import type { EnvironmentStatus } from '@/types/websocket-types'

import { Button } from '@/components/ui/button'

export interface PublishBlockedNoticeProps {
  environmentStatus?: EnvironmentStatus
  onClose: () => void
  onDownloadPatch: () => void
  onRetryWake: () => void
  wakeFailed: boolean
}

export function PublishBlockedNotice({
  environmentStatus,
  onClose,
  onDownloadPatch,
  onRetryWake,
  wakeFailed,
}: PublishBlockedNoticeProps) {
  const isEnvironmentWaking =
    environmentStatus === 'SLEEPING' || environmentStatus === 'PENDING_CONNECT'

  if (isEnvironmentWaking) {
    return (
      <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-3 py-12 text-center">
        {wakeFailed ? (
          <>
            <AlertCircle className="text-destructive h-7 w-7" />
            <p className="text-sm font-medium">Could not wake the environment.</p>
            <p className="text-muted-foreground mx-auto max-w-sm text-xs">
              The sandbox did not accept the wake request, so the repository status cannot be read
              yet.
            </p>
          </>
        ) : (
          <>
            <Loader2 className="text-primary h-7 w-7 animate-spin" />
            <p className="text-sm font-medium">Waking environment to check repository status...</p>
          </>
        )}
        <Button onClick={onRetryWake} size="sm" variant="outline">
          Retry wake
        </Button>
      </div>
    )
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-4 py-8 text-center">
      <Moon className="text-muted-foreground h-7 w-7" />
      <div className="space-y-1">
        <p className="text-sm font-medium">Publishing needs a running environment.</p>
        <p className="text-muted-foreground mx-auto max-w-sm text-xs">
          The agent&apos;s workspace is not running, so the repository state cannot be read. Changes
          recorded for this execution are still available as a patch.
        </p>
      </div>
      <div className="flex items-center gap-2">
        <Button onClick={() => void onDownloadPatch()} size="sm" variant="outline">
          <Download className="h-3.5 w-3.5" />
          Download diff (.patch)
        </Button>
        <Button onClick={onClose} size="sm" variant="ghost">
          Close
        </Button>
      </div>
    </div>
  )
}
