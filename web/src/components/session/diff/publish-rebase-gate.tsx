import { AlertCircle, Loader2, RefreshCw } from 'lucide-react'

import type { RebaseGateMeans } from '@/hooks/use-publish-session'

import { Button } from '@/components/ui/button'
import { DialogFooter } from '@/components/ui/dialog'

export interface PublishRebaseGateProps {
  canEscalateToAgent: boolean
  conflictPaths: string[]
  defaultBaseBranch: string
  error: null | string
  gateMeans: RebaseGateMeans
  incomingCommits: number
  isEscalating: boolean
  isMechanicalConflict: boolean
  isRebasing: boolean
  isRefreshingAfterRebase: boolean
  onAgentRebase: () => void
  onClose: () => void
  onMechanicalRebase: () => void
}

export function PublishRebaseGate({
  canEscalateToAgent,
  conflictPaths,
  defaultBaseBranch,
  error,
  gateMeans,
  incomingCommits,
  isEscalating,
  isMechanicalConflict,
  isRebasing,
  isRefreshingAfterRebase,
  onAgentRebase,
  onClose,
  onMechanicalRebase,
}: PublishRebaseGateProps) {
  const commitLabel = `${incomingCommits} new commit${incomingCommits === 1 ? '' : 's'}`
  const agentMeans = gateMeans === 'AGENT'
  const showAgentButton = agentMeans && canEscalateToAgent

  return (
    <div className="min-h-0 flex-1 space-y-4 overflow-y-auto py-2">
      <div className="flex items-start gap-2 rounded-md border border-amber-500/40 bg-amber-500/10 p-3 text-xs text-amber-700 dark:text-amber-400">
        <RefreshCw className="mt-0.5 h-4 w-4 shrink-0 text-amber-600 dark:text-amber-400" />
        <div className="space-y-1">
          {agentMeans ? (
            <>
              <span className="font-semibold">
                {isMechanicalConflict
                  ? `A mechanical rebase is no longer possible onto origin/${defaultBaseBranch}.`
                  : `${defaultBaseBranch} has ${commitLabel}. The agent must rebase before publish.`}
              </span>
              <p className="text-muted-foreground">
                {isMechanicalConflict
                  ? `origin/${defaultBaseBranch} moved and the mechanical rebase conflicts with your changes. The agent can rebase onto the updated target and re-run the tests.`
                  : `A mechanical rebase would conflict with your changes. The agent can rebase onto origin/${defaultBaseBranch} and re-run the tests.`}
              </p>
              {conflictPaths.length > 0 && (
                <p className="text-muted-foreground break-words">
                  The rebase conflicts in {conflictPaths.join(', ')}.
                </p>
              )}
            </>
          ) : (
            <>
              <span className="font-semibold">
                {defaultBaseBranch} has {commitLabel}. Rebase required before publish.
              </span>
              <p className="text-muted-foreground">
                Your changes will be rebased onto origin/{defaultBaseBranch} before publishing.
              </p>
            </>
          )}
          {isRefreshingAfterRebase && (
            <p className="text-muted-foreground">
              Rebase complete. Refreshing repository status...
            </p>
          )}
        </div>
      </div>

      {agentMeans && !canEscalateToAgent && (
        <div className="border-border/60 bg-muted/20 rounded-md border p-3 text-xs">
          <p className="text-foreground font-medium">
            The agent cannot rebase a finished execution.
          </p>
          <p className="text-muted-foreground mt-0.5">
            Start a new run from this chat to let the agent resolve the conflict and retest.
          </p>
        </div>
      )}

      {error && (
        <div className="border-destructive/30 bg-destructive/10 text-destructive flex items-start gap-2 rounded-lg border p-3 text-xs">
          <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
          <span>{error}</span>
        </div>
      )}

      <DialogFooter className="border-border/50 bg-card sticky bottom-0 flex flex-col-reverse gap-2 border-t pt-2 pb-[max(0.5rem,env(safe-area-inset-bottom))] sm:flex-row sm:justify-end">
        <Button
          disabled={isRebasing || isEscalating}
          onClick={onClose}
          type="button"
          variant="outline"
        >
          Close
        </Button>
        {agentMeans ? (
          showAgentButton && (
            <Button
              className="gap-1.5"
              disabled={isEscalating}
              onClick={onAgentRebase}
              type="button"
            >
              {isEscalating && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Ask the agent to rebase and retest
            </Button>
          )
        ) : (
          <Button
            className="gap-1.5"
            disabled={isRebasing}
            onClick={onMechanicalRebase}
            type="button"
          >
            {isRebasing && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
            {isRefreshingAfterRebase
              ? 'Refreshing status...'
              : isRebasing
                ? 'Rebasing...'
                : `Rebase onto ${defaultBaseBranch}`}
          </Button>
        )}
      </DialogFooter>
    </div>
  )
}
