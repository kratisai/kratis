import { GitPullRequest, Loader2 } from 'lucide-react'

import type { EnvironmentStatus } from '@/types/websocket-types'

import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from '@/components/ui/dialog'
import { usePublishSession } from '@/hooks/use-publish-session'
import { sanitizeBranchName } from '@/lib/publish-branch'

import { PublishBlockedNotice } from './publish-blocked-notice'
import { PublishForm } from './publish-form'
import { PublishNotice } from './publish-notice'
import { PublishOutcome } from './publish-outcome'
import { PublishRebaseGate } from './publish-rebase-gate'

export { sanitizeBranchName }

export interface PublishModalProps {
  chatId: string
  environmentId?: null | string
  environmentStatus?: EnvironmentStatus
  executionId: string
  onOpenChange: (open: boolean) => void
  onWake?: () => void
  open: boolean
}

export function PublishModal({
  chatId,
  environmentId,
  environmentStatus,
  executionId,
  onOpenChange,
  onWake,
  open,
}: PublishModalProps) {
  const session = usePublishSession({
    chatId,
    environmentId,
    environmentStatus,
    executionId,
    onWake,
    open,
  })

  const close = () => onOpenChange(false)
  const wakeErrorMessage =
    session.wakeError instanceof Error ? session.wakeError.message : undefined

  return (
    <Dialog onOpenChange={onOpenChange} open={open}>
      <DialogContent className="fixed inset-0 top-0 left-0 z-50 flex h-dvh w-screen max-w-none translate-x-0 translate-y-0 flex-col overflow-hidden rounded-none border-none p-4 sm:top-[50%] sm:left-[50%] sm:h-auto sm:max-h-[90vh] sm:w-full sm:max-w-[720px] sm:translate-x-[-50%] sm:translate-y-[-50%] sm:rounded-lg sm:border sm:p-6 sm:shadow-lg md:max-w-[800px]">
        <DialogHeader className="shrink-0">
          <DialogTitle className="flex items-center gap-2">
            <GitPullRequest className="text-primary h-5 w-5" />
            Publish Changes
          </DialogTitle>
          <DialogDescription>
            Publish the agent&apos;s changes to your remote repository or export as a patch.
          </DialogDescription>
        </DialogHeader>

        {session.isLoading ? (
          <div className="text-muted-foreground flex min-h-0 flex-1 flex-col items-center justify-center py-12 text-center">
            <Loader2 className="text-primary mb-3 h-7 w-7 animate-spin" />
            <p className="text-sm font-medium">
              Checking repository status and preparing publish details...
            </p>
          </div>
        ) : (
          renderView()
        )}
      </DialogContent>
    </Dialog>
  )

  function renderView() {
    switch (session.view) {
      case 'BLOCKED':
        return (
          <PublishBlockedNotice
            environmentStatus={environmentStatus}
            onClose={close}
            onDownloadPatch={() => void session.handleExportPatch()}
            onRetryWake={session.retryWake}
            wakeFailed={session.wakeFailed}
          />
        )
      case 'FORM':
        if (session.patchOnlyNewRepo) {
          return <PublishNotice onClose={close} variant="patch-only-new-repo" />
        }
        return (
          <PublishForm
            actionError={session.actionError}
            body={session.body}
            branchName={session.branchName}
            canCreateRemote={session.canCreateRemote}
            changeSet={session.changeSet}
            commitMessage={session.commitMessage}
            creatingPr={session.creatingPr}
            credentialId={session.credentialId}
            credentials={session.credentials}
            isNewRepo={session.isNewRepo}
            isPending={session.isSubmitting}
            isSquash={session.isSquash}
            onBodyChange={session.onBodyChange}
            onBranchNameChange={session.handleBranchNameChange}
            onClose={close}
            onCommitMessageChange={session.onCommitMessageChange}
            onCredentialIdChange={session.handleCredentialIdChange}
            onRepositoryNameChange={session.handleRepositoryNameChange}
            onSquashChange={session.onSquashChange}
            onSubmit={session.handleSubmit}
            onVisibilityChange={session.handleVisibilityChange}
            repositoryName={session.repositoryName}
            showSquashCheckbox={session.showSquashCheckbox}
            target={session.target}
            updatingExisting={session.isUpdatingExisting}
            visibility={session.visibility}
            visibilityOptions={session.visibilityOptions}
          />
        )
      case 'NO_CHANGES':
        return <PublishNotice onClose={close} variant="no-changes" />
      case 'PUBLISHED':
        return (
          <PublishOutcome
            onClose={close}
            prResult={session.prResult}
            pushResult={session.pushResult}
            updatingExisting={session.updatingExistingAtPublish}
          />
        )
      case 'REBASE_GATE':
        return (
          <PublishRebaseGate
            canEscalateToAgent={session.canEscalateToAgent}
            conflictPaths={session.conflictPaths}
            defaultBaseBranch={session.defaultBaseBranch}
            error={session.gateError}
            gateMeans={session.gateMeans}
            incomingCommits={session.incomingCommits}
            isEscalating={session.isEscalating}
            isMechanicalConflict={session.mechanicalConflict}
            isRebasing={session.isRebasing}
            isRefreshingAfterRebase={session.isRefreshingAfterRebase}
            onAgentRebase={session.onAgentRebase}
            onClose={close}
            onMechanicalRebase={session.onMechanicalRebase}
          />
        )
      case 'UNREADABLE':
        return (
          <PublishNotice
            message={wakeErrorMessage}
            onRetry={session.refetchCapabilities}
            variant="unreadable"
          />
        )
    }
  }
}
