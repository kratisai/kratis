import { CheckCircle2, ExternalLink } from 'lucide-react'

import type { PullRequestResult, PushBranchResponse } from '@/types/diff-types'

import { Button } from '@/components/ui/button'
import { DialogFooter } from '@/components/ui/dialog'
import { isSafeHttpUrl } from '@/lib/utils'

export interface PublishOutcomeProps {
  onClose: () => void
  prResult: null | PullRequestResult
  pushResult: null | PushBranchResponse
  updatingExisting: boolean
}

export function PublishOutcome({
  onClose,
  prResult,
  pushResult,
  updatingExisting,
}: PublishOutcomeProps) {
  return (
    <div className="min-h-0 flex-1 space-y-4 overflow-y-auto py-2">
      {prResult ? (
        <div className="space-y-3 rounded-lg border border-emerald-500/30 bg-emerald-500/10 p-4">
          <div className="flex items-center gap-2 text-sm font-medium text-emerald-600 dark:text-emerald-400">
            <CheckCircle2 className="h-5 w-5 shrink-0" />
            {updatingExisting ? 'Changes Pushed' : 'Pull Request Created Successfully'}
          </div>
          <p className="text-muted-foreground text-xs">
            Your changes have been pushed to branch{' '}
            <code className="font-mono">{prResult.headBranch}</code>
            {updatingExisting ? (
              <>
                {' '}
                against <code className="font-mono">{prResult.baseBranch}</code>.
              </>
            ) : (
              <>
                {' '}
                and a Pull Request was opened against{' '}
                <code className="font-mono">{prResult.baseBranch}</code>.
              </>
            )}
          </p>
          {isSafeHttpUrl(prResult.prUrl) && (
            <div className="pt-1">
              <a
                className="inline-flex items-center gap-1.5 rounded-md bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white transition-colors hover:bg-emerald-700"
                href={prResult.prUrl}
                rel="noreferrer"
                target="_blank"
              >
                Open PR #{prResult.prNumber}
                <ExternalLink className="h-3.5 w-3.5" />
              </a>
            </div>
          )}
        </div>
      ) : (
        pushResult && (
          <div className="space-y-2 rounded-lg border border-blue-500/30 bg-blue-500/10 p-4">
            <div className="flex items-center gap-2 text-sm font-medium text-blue-600 dark:text-blue-400">
              <CheckCircle2 className="h-5 w-5 shrink-0" />
              Branch Pushed Successfully
            </div>
            <p className="text-muted-foreground text-xs">
              Pushed commit <code className="font-mono">{pushResult.commitSha.slice(0, 7)}</code> to
              branch <code className="font-mono">{pushResult.branchName}</code> (
              {pushResult.remoteRef}).
            </p>
          </div>
        )
      )}
      <DialogFooter className="pt-2">
        <Button onClick={onClose} type="button">
          Close
        </Button>
      </DialogFooter>
    </div>
  )
}
