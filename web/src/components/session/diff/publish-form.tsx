import { AlertCircle, GitPullRequest, Loader2 } from 'lucide-react'

import type { RepoCredentialDto } from '@/types/auth-types'
import type { ChangeSetSummaryDto, RepositoryVisibility, TargetDto } from '@/types/diff-types'

import { Button } from '@/components/ui/button'
import { Checkbox } from '@/components/ui/checkbox'
import { DialogFooter } from '@/components/ui/dialog'
import { Input } from '@/components/ui/input'
import { Label } from '@/components/ui/label'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import { Textarea } from '@/components/ui/textarea'

export interface PublishFormProps {
  actionError: null | string
  body: string
  branchName: string
  canCreateRemote: boolean
  changeSet?: ChangeSetSummaryDto
  commitMessage: string
  creatingPr: boolean
  credentialId: string
  credentials?: RepoCredentialDto[]
  isNewRepo: boolean
  isPending: boolean
  isSquash: boolean
  onBodyChange: (value: string) => void
  onBranchNameChange: (value: string) => void
  onClose: () => void
  onCommitMessageChange: (value: string) => void
  onCredentialIdChange: (value: string) => void
  onRepositoryNameChange: (value: string) => void
  onSquashChange: (value: boolean) => void
  onSubmit: (event: React.FormEvent) => void
  onVisibilityChange: (value: RepositoryVisibility) => void
  repositoryName: string
  showSquashCheckbox: boolean
  target?: TargetDto
  updatingExisting: boolean
  visibility: RepositoryVisibility
  visibilityOptions: RepositoryVisibility[]
}

export function PublishForm({
  actionError,
  body,
  branchName,
  canCreateRemote,
  changeSet,
  commitMessage,
  creatingPr,
  credentialId,
  credentials,
  isNewRepo,
  isPending,
  isSquash,
  onBodyChange,
  onBranchNameChange,
  onClose,
  onCommitMessageChange,
  onCredentialIdChange,
  onRepositoryNameChange,
  onSquashChange,
  onSubmit,
  onVisibilityChange,
  repositoryName,
  showSquashCheckbox,
  target,
  updatingExisting,
  visibility,
  visibilityOptions,
}: PublishFormProps) {
  return (
    <form className="min-h-0 flex-1 space-y-4 overflow-y-auto py-2" onSubmit={onSubmit}>
      {target && (
        <p className="text-muted-foreground flex items-center gap-1.5 text-xs">
          <GitPullRequest className="h-3.5 w-3.5" />
          {target.kind === 'UPDATE_PR'
            ? `Updates PR #${target.prNumber}`
            : target.kind === 'OPEN_PR_NEW_BRANCH'
              ? `Opens a new PR on ${target.branchName}`
              : 'Opens a new PR'}
        </p>
      )}

      {actionError && (
        <div className="border-destructive/30 bg-destructive/10 text-destructive flex items-start gap-2 rounded-lg border p-3 text-xs">
          <AlertCircle className="mt-0.5 h-4 w-4 shrink-0" />
          <span>{actionError}</span>
        </div>
      )}

      {changeSet && changeSet.files.length > 0 && (
        <div className="border-border/60 bg-muted/20 rounded-md border p-3">
          <div className="mb-2 flex items-center justify-between text-xs font-semibold">
            <span>Changed files ({changeSet.files.length})</span>
            <span className="text-muted-foreground">
              +{changeSet.additions} / -{changeSet.deletions} lines
            </span>
          </div>
          <div className="max-h-36 space-y-1 overflow-y-auto text-xs">
            {changeSet.files.map((file) => (
              <div
                className="text-muted-foreground hover:text-foreground flex items-center justify-between py-0.5 font-mono"
                key={file.path}
              >
                <span className="truncate">{file.path}</span>
                <span className="bg-muted shrink-0 rounded px-1 text-[10px] uppercase">
                  {file.status}
                </span>
              </div>
            ))}
          </div>
        </div>
      )}

      {isNewRepo && canCreateRemote && (
        <div className="border-border/60 bg-muted/20 space-y-3 rounded-lg border p-3">
          <div className="flex items-center gap-2">
            <GitPullRequest className="text-primary h-4 w-4" />
            <span className="text-xs font-semibold">Remote Repository</span>
          </div>

          <div className="space-y-1.5">
            <Label htmlFor="repo-name">Repository Name</Label>
            <Input
              disabled={isPending}
              id="repo-name"
              onChange={(e) => onRepositoryNameChange(e.target.value)}
              placeholder="repository-name"
              value={repositoryName}
            />
          </div>

          {visibilityOptions.length > 1 && (
            <div className="space-y-1.5">
              <Label htmlFor="repo-visibility">Visibility</Label>
              <Select
                disabled={isPending}
                onValueChange={(val) => onVisibilityChange(val as RepositoryVisibility)}
                value={visibility}
              >
                <SelectTrigger id="repo-visibility">
                  <SelectValue placeholder="Select visibility" />
                </SelectTrigger>
                <SelectContent>
                  {visibilityOptions.map((opt) => (
                    <SelectItem key={opt} value={opt}>
                      {opt.charAt(0) + opt.slice(1).toLowerCase()}
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
          )}

          {credentials && credentials.length > 0 && (
            <div className="space-y-1.5">
              <Label htmlFor="repo-credential">Git Credential</Label>
              <Select
                disabled={isPending}
                onValueChange={onCredentialIdChange}
                value={credentialId}
              >
                <SelectTrigger id="repo-credential">
                  <SelectValue placeholder="Select credential" />
                </SelectTrigger>
                <SelectContent>
                  {credentials.map((cred) => (
                    <SelectItem key={cred.id} value={cred.id}>
                      {cred.name} ({cred.type})
                    </SelectItem>
                  ))}
                </SelectContent>
              </Select>
            </div>
          )}
        </div>
      )}

      <div className="space-y-1.5">
        <Label htmlFor="branch-name">Branch name</Label>
        <Input
          disabled={isPending}
          id="branch-name"
          onChange={(e) => onBranchNameChange(e.target.value)}
          value={branchName}
        />
      </div>

      <div className="space-y-1.5">
        <Label htmlFor="commit-message">
          {creatingPr ? 'Pull request title' : 'Commit message'}
        </Label>
        <Input
          disabled={isPending}
          id="commit-message"
          onChange={(e) => onCommitMessageChange(e.target.value)}
          value={commitMessage}
        />
      </div>

      {creatingPr && (
        <div className="space-y-1.5">
          <Label htmlFor="pr-body">Pull request description</Label>
          <Textarea
            className="min-h-[100px] resize-y"
            disabled={isPending}
            id="pr-body"
            onChange={(e) => onBodyChange(e.target.value)}
            value={body}
          />
        </div>
      )}

      {showSquashCheckbox && (
        <div className="flex items-center space-x-2 pt-1">
          <Checkbox
            checked={isSquash}
            disabled={isPending}
            id="squash-commits"
            onCheckedChange={(checked) => onSquashChange(Boolean(checked))}
          />
          <Label
            className="text-muted-foreground cursor-pointer text-xs font-normal"
            htmlFor="squash-commits"
          >
            Squash commits into a single commit before push
          </Label>
        </div>
      )}

      <DialogFooter className="border-border/50 bg-card sticky bottom-0 flex flex-col-reverse gap-2 border-t pt-2 pb-[max(0.5rem,env(safe-area-inset-bottom))] sm:flex-row sm:justify-end">
        <Button disabled={isPending} onClick={onClose} type="button" variant="outline">
          Cancel
        </Button>
        <Button className="gap-1.5" disabled={isPending} type="submit">
          {isPending && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
          {creatingPr ? 'Create Pull Request' : updatingExisting ? 'Update PR' : 'Publish'}
        </Button>
      </DialogFooter>
    </form>
  )
}
