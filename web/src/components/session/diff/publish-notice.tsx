import { AlertCircle } from 'lucide-react'

import { Button } from '@/components/ui/button'

type PublishNoticeProps =
  | {
      message?: string
      onRetry: () => void
      variant: 'unreadable'
    }
  | {
      onClose: () => void
      variant: 'no-changes'
    }
  | {
      onClose: () => void
      variant: 'patch-only-new-repo'
    }

export function PublishNotice(props: PublishNoticeProps) {
  switch (props.variant) {
    case 'no-changes':
      return (
        <>
          <div className="flex items-start gap-2 rounded-md border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-600 dark:text-amber-400">
            <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
            <div>
              <span className="font-semibold">There are no changes to publish.</span>
              <p className="text-muted-foreground mt-0.5">
                The workspace matches the branch and has no unpushed commits.
              </p>
            </div>
          </div>
          <div className="flex justify-end pt-2">
            <Button onClick={props.onClose} type="button">
              Close
            </Button>
          </div>
        </>
      )
    case 'patch-only-new-repo':
      return (
        <>
          <div className="flex items-start gap-2 rounded-md border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-600 dark:text-amber-400">
            <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
            <div>
              <span className="font-semibold">Automatic repository creation is unavailable.</span>
              <p className="text-muted-foreground mt-0.5">
                Creating a remote repository requires a personal access token or app credential. Use
                Download diff in the execution actions menu to apply the agent&apos;s changes to a
                repository you create.
              </p>
            </div>
          </div>
          <div className="flex justify-end pt-2">
            <Button onClick={props.onClose} type="button">
              Close
            </Button>
          </div>
        </>
      )
    case 'unreadable':
      return (
        <div className="border-destructive/40 bg-destructive/5 text-destructive flex flex-col items-center justify-center gap-2 rounded-lg border p-6 text-center">
          <AlertCircle className="h-6 w-6" />
          <p className="text-sm font-semibold">Unable to load publish details</p>
          <p className="text-muted-foreground text-xs">
            {props.message || 'Something went wrong while fetching the repository status.'}
          </p>
          <Button className="mt-2 h-7 text-xs" onClick={props.onRetry} size="sm" variant="outline">
            Try Again
          </Button>
        </div>
      )
  }
}
