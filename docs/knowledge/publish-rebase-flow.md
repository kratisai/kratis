# Publish & Rebase Flow

Git publish for sandbox executions. Target-state design and details: [`docs/plans/publish-state-reconciliation.md`](../plans/publish-state-reconciliation.md).

UI: `web/src/components/session/diff/`
RPCs: `sidecar/rpc/git_publish.go`

## Target-State Rules

`SandboxExecution.targetBranch` is the branch the PR merges into (example: `main`).
The control plane copies it from `Repository.branch` at execution creation.
The default is `main`.

1. **Rebase is a separate gate before publish.**
   `env.git_observe_publish` returns a read-only `rebaseVerdict`: `NOT_NEEDED` when `incomingCommitCount == 0`, `MECHANICAL` when the read-only simulation finds no conflict, `AGENT` when the simulation finds a conflict, and `UNKNOWN` when the simulation cannot run (git older than 2.38 without `merge-tree --write-tree`, a replay chain longer than 50 commits, or a git error). When the verdict is not `NOT_NEEDED`, publish is disabled until the rebase gate succeeds.
2. **The verdict simulation is read-only.**
   It runs only when `incomingCommitCount > 0` and never mutates refs, the index, or the working tree. It pre-filters upstream changed paths from the merge-base (with rename detection disabled so both sides of a rename are considered) against the change set plus untracked files, replays the local commits oldest-first with `git merge-tree --write-tree --merge-base=<parent-tree> <running> <commit-tree>`, simulates the stash pop with `git stash create` and merge-tree, and treats an untracked file that upstream also adds as a conflict. `.kratis` changes are ignored. `rebaseConflictPaths` lists the conflicted paths when the verdict is `AGENT`.
   On clean rebase, the workspace is updated, the execution base SHA advances to the new default-branch SHA, and publish becomes enabled (`rebaseVerdict == NOT_NEEDED`). If a mechanical rebase fails because `origin/<target>` moved, the dialog re-gates to the agent means and requires a separate authorisation before the agent is used.
3. **Live state decides publish actions.**
   Git does not decide PR lifecycle. The live provider check decides whether to update an open PR, open a new PR, or open a new branch.

| Live PR state | Target | Branch rule |
|---|---|---|
| No prior PR | `OPEN_PR` | Requested branch, LLM-suggested when available. If it exists with no PR, update it under a lease. |
| OPEN | `UPDATE_PR` | Current head branch, force-with-lease on its observed SHA. The LLM suggestion does not apply. |
| CLOSED, not merged | `OPEN_PR` | Same head branch, lease on its observed SHA. The user edits before publish. |
| MERGED | `OPEN_PR_NEW_BRANCH` | Mechanical `kratis/<executionId>-<n>`, with the LLM suggestion as the pre-fill and the mechanical name as the fallback. The merged branch is not changed. |
| Provider unavailable, prior PR exists | none | Blocked with `PROVIDER_UNAVAILABLE`. |

`env.checkout` always clones with an `origin` remote.
The connector persists the checked-out branch to `<credentials-dir>/diff_base_branch`.
A resume never re-runs `env.checkout`, so without persistence the base branch would be unknown.

The sidecar treats a missing `origin` as a new repository, diffing against the root
commit (`git rev-list --max-parents=0 HEAD`). A workspace with an `origin` remote is
never treated as new: when no branch is recorded the base is git's own `origin/HEAD`
(its default branch), falling back to the root commit only when the remote has no
resolvable default branch (a new repository given a remote but never pushed).
If the target branch is missing, `resolveBaseRef` returns an error.
The diff push never falls back to `HEAD` or `HEAD~1`.

## Diff storage and the read path

The sidecar pushes the diff manifest (`env.diff_manifest`) after each workspace
change, before execution completion, and after every (re)registration.
The manifest lists each changed file with the sha of its diff section.
The control plane asks for missing sections (`env.diff_sections`), stores each
section in blob storage at `diffs/{executionId}/{sha}`, and commits the
manifest to `execution_diff_snapshots`. There is no other diff transport.

The diff view (`/diff/summary`, `/diff/file`, `/diff/export`) is served only
from that persisted copy and never calls the connector — diffs stay viewable
while the sandbox sleeps, disconnects, or terminates. Only hunk context
expansion (`/diff/context`) reads live file content from a connected sandbox.

The publish flow (`SandboxExecutionPublishService`) pulls a fresh summary via
`env.git_observe_publish` because it must reflect the sandbox's current working
tree at publish time. The control plane passes the execution's target branch, and
`env.git_observe_publish` measures `changeSet` as the whole feature diff from
`merge-base(origin/<target>, HEAD)` to the working tree. `commitCount` and
`hasUnpushedChanges` report whether anything still needs to be pushed to
`origin/<branch>`; when that branch is gone, commits are compared with the target
by patch so merged work is not reported as unpublished. The observe fetch prunes
deleted remote branches so stale tracking refs cannot mask unpushed work.

## New repository publish

Until first publish, a new repository has `newRepoName` set and no remote.
The Publish dialog collects the name and visibility.
`publishPullRequest` or `pushBranch` then calls `ensureRemoteRepository`.

1. Resolve the provider from `newRepoCredential.providerMetadata.provider`.
2. If the credential is SSH or generic, show Download Patch instead of this path.
3. Derive the owner from the credential.
4. Reject a GitHub App installation on a personal account.
5. Validate the name against the team's registered repositories.
6. Call `RepoProvider.createRepository`.
7. Reuse an existing repository only if it has no commits.
8. If it has commits, fail with `RemoteRepositoryExistsException` (HTTP 409).
9. Call `env.git_set_remote` to set `origin`.
10. Push the root commit to `refs/heads/<defaultBranch>`.
11. Fetch.
12. Persist the repository and link it to the execution.
13. Clear `newRepoName` and `newRepoCredential`.
14. Run the normal push and PR flow.

The owner comes from the credential: GitHub user or App account, GitLab namespace or `gitlabGroup`, Bitbucket workspace, Azure org and project.

Visibility is a create-time argument only. Do not persist it.
Hide the control for Azure DevOps.

## Multiple pull requests

An execution can publish more than one pull request.
`SandboxExecution.publishedPrs` keeps every published PR: `prNumber`, `prUrl`, `headBranch`,
`baseBranch`, `status` (`OPEN`, `MERGED`, `CLOSED`), and `createdAt`.
The newest entry is the active PR.
`sandbox_execution_published_prs` (Liquibase `0.1/015`) stores the rows; the old
`published_pr_number` and `published_pr_url` columns are dropped after their values are copied.

The git remote decides the state; the database is a cache for rendering.

1. `publish-capabilities` calls `env.git_observe_publish` for the target branch head and
   reads live PR state from the provider.
2. `publish-capabilities` writes the merged or closed status to the stored history and returns
   `publishedPrs`, `previousPrMerged`, and `suggestedNewBranch`.
3. The publish dialog offers **Update existing PR #X** while the PR is open, and
   **Create a new Pull Request** by default when it is merged or closed.
4. `publish-pr` accepts `createNewPr` and `newBranchName`. An explicit request for a new PR, or a
   latest PR that is not open, opens a new PR instead of pushing to the old branch.
   When no PR is recorded, publish asks the provider for an open PR on the chosen branch and
   updates it instead of attempting a duplicate.
5. `env.git_push` derives a fresh branch (`kratis/<executionId>-<n>`) when the requested branch is
   already merged into the target. A branch that exists on `origin` without a recorded PR is
   rebased onto its remote tip and pushed under a lease on that observed tip. The result reports
   `requestedBranch`, `branchCreated`, and `previousBranchMerged`.

Branch names chosen by the user are kept unless the sidecar had to derive one.

For a fresh publish, `publish-capabilities` asks the ingestion model for a suitable
branch name together with the title and body. The service sanitizes the answer and uses
the mechanical name when the suggestion is not usable. The suggestion is a dialog
pre-fill only. Nothing stores it before publish. After a publish, the dialog pre-fills
from the last published branch (`change_sets.branch_name`), not from a new model answer.

## Squash

`env.git_push` creates the delta commit before any rebase onto `origin/<branch>`.
Do not squash onto a stale remote branch tip when the workspace has already rebased onto a
newer `origin/<target>`.

| Mode | Action |
|------|--------|
| First publish with squash | Soft-reset to `merge-base(origin/<target>, HEAD)` and commit |
| Republish on same target base with squash | Soft-reset to `merge-base(origin/<feature>, HEAD)` and commit local delta only |
| Republish after rebase onto newer target with squash | Soft-reset to `merge-base(origin/<target>, HEAD)` and commit; force-with-lease replaces stale `origin/<feature>` |
| No squash | Commit working-tree changes only. Keep agent commits. |

This keeps upstream target commits and external feature commits on the same base in history.

## Rebase on publish

Sidecar push order:

1. Fetch `origin` and capture the current `HEAD` and branch for atomic rollback on failure.
2. Reset the local branch with `git checkout -B <branch>`. The working tree carries the changes.
3. Create the delta commit on that branch.
4. If the remote branch exists on the same target base (not already superseded by a local rebase onto a newer `origin/<target>`), rebase onto its fetched tip.
5. If `origin/<target>` is not an ancestor, rebase onto it.
6. Push. When the remote branch exists, push with `--force-with-lease` pinned to the fetched tip.
7. If any step from squash through push fails, restore the pre-publish `HEAD`, branch, and
   working tree so working-tree edits survive and the workspace is never left on a
   half-published commit. The delta commit is discarded.

The delta commit is a normal commit, so rebase replays it.
If the requested branch was already merged, the sidecar derives `kratis/<executionId>-<n>`
and the control plane opens a new PR for it instead of updating the merged PR.
If listing remote branches fails, the publish fails rather than guessing a free name.

On conflict, abort the rebase and restore the pre-publish `HEAD`, branch, and working tree.
Return `-32001 REBASE_CONFLICT` (HTTP 409).
The control plane classifies a sidecar `REBASE_CONFLICT` or `STASH_CONFLICT` error token as `PublishException(REBASE_CONFLICT)`, so a stash-pop conflict is always HTTP 409, never 502.
The delta commit is discarded; the agent's edits remain in the working tree.

`publish-capabilities` reports `canEscalateToAgent` from `RebaseEscalation.canEscalate(executionStatus, environmentStatus)`:
allowed when the execution is `RUNNING` or `IDLE` and the environment is `CONNECTED`, `SLEEPING`, or `PENDING_CONNECT`.
`rebase-and-retest` enforces the same predicate and returns 202 for `DISPATCHED` or `QUEUED`, 409 for `SKIPPED`, and 503 for `WAKE_FAILED`, with an empty body.
The dialog offers **Rebase onto `<target>`** for `MECHANICAL` and `UNKNOWN`.
For `AGENT`, or a mechanical attempt that fails with `errorCode` `REBASE_CONFLICT`, the dialog offers **Ask the agent to rebase and retest** and names the conflicting paths when present.
The user authorises the agent means separately after a mechanical failure; nothing is retried automatically.
When `canEscalateToAgent` is false (a `COMPLETED` execution), the dialog shows no agent button and explains why.
The prompt tells the agent to rebase onto `origin/<target>`.
The agent must resolve conflicts and re-run tests.

## Auto CI mode

`ChatEntity.autoSteerCiFailures` (the **Auto CI** toggle, `PATCH /api/v1/chats/{id}/ci-steering`)
closes the publish loop for a topic. `CiAutomationService` owns both halves.

**Trigger.** Every settled agent turn — `SandboxExecutionService.completeAcpPrompt` and
`settleExecutionIdle` chain `CiAutomationService.handleTurnSettled(executionId)` after commit on
`dispatchExecutor` — is an auto-publish opportunity. `completeAcpPrompt` drains queued system
steering and then settles Auto CI inside one dispatch task, so a prompt queued during the turn is
delivered before the workspace is observed. A per-execution `ConcurrentHashMap.newKeySet()` latch
(same shape as `reconcileInFlight`) keeps two settles of the same execution from publishing twice;
the poller never publishes, it only steers.

> The agent-facing instruction is feature-agnostic on purpose: it lives in the `## PUBLISH (platform, immutable)`
> section of the sandbox task file (`ActiveTaskPrompt`) and in `control-plane/skills/sandbox-pr-investigation/SKILL.md`.
> Both say only that publishing is not a command and happens after the turn completes. Neither names Auto CI,
> because the agent cannot see the switch and the switch can change mid-execution. This page stays the place where
> the switch and its guard rails are documented.

**Guard rails.** The settle is a silent no-op unless all hold:

- the topic has Auto CI on;
- the execution is `IDLE` and its environment is `CONNECTED`;
- `execution.repository` is set (Auto CI never creates a remote repository, so new-repo
  executions stay user-driven).

**Decision.** `getPublishCapabilities` observes the workspace first. `hasChanges == false` ends
the settle silently. When `rebaseVerdict() != NOT_NEEDED` Auto CI always rebases before pushing —
it never pushes over a stale base and never surfaces the rebase gate to the user. `rebase` returns a fresh
observation, so the post-rebase title, body, and digest come from it without observing again (a
stale digest would raise a spurious `PLAN_CHANGED`). `publishPullRequest` then runs with the
latest open change set's branch (otherwise the suggested branch pre-fill), the LLM title/body
(falling back to the branch name when the LLM summary comes back blank, and to a fixed
`Kratis execution updates` title when no branch name is available either), `squash` when the
observation reports more than one unpushed commit or uncommitted changes, and the freshly observed
digest. After a successful push `PrStatusPoller.refresh` runs immediately instead of waiting for
the next 60s tick.

**Rebase conflict.** `PublishException(REBASE_CONFLICT)` never force-pushes. The agent is steered
through `dispatchSystemSteering` with the same "rebase onto `origin/<target>`, resolve conflicts,
re-run tests" prompt the publish dialog escalates with, one attempt is consumed from the same
`ChangeSet.ciAutoSteerCount` counter that bounds CI steering, and a warning activity records the
stop.

**Steering outcomes.** `dispatchSystemSteering` reports a `SteerOutcome`: `DISPATCHED` and `QUEUED`
keep the consumed attempt (a queued prompt is committed on the execution and is delivered on the
next wake, so the attempt was spent reaching the agent). `WAKE_FAILED` means the prompt was
queued but the environment could not be woken — the agent was not asked — so the attempt is
refunded and, on the CI failure path, the checks latch is re-armed so a later poll retries.
`SKIPPED` — the execution or its environment cannot accept a prompt — is handled per path: on the
rebase path the attempt is refunded and the warning says the agent was not asked; on the CI
failure path the attempt is kept and the FAILED latch is left alone so a permanently
unavailable execution is not retried forever. At the cap only the warning is recorded.

**Attempt cap.** `kratis.pull-request-status.max-auto-steer-attempts` (default 3) bounds the whole
loop — CI steer attempts and rebase-conflict steers share the counter, so neither can spin
forever. The loop ends at `PrChecksState.PASSED` or the cap. A later settled turn with new changes
publishes again; the hook is capability-driven per turn, not one-shot per PR episode.

**Transient failures.** `DataAccessException` during the settle re-arms the checks latch
(`rearmPrChecksState(FAILED→PENDING)`) so a later poll or turn retries. Product errors
(`PublishException`, `ResponseStatusException`) record a warning activity and never retry inside
the same settle. A failure of the post-publish refresh is reported separately: the push already
happened, so it only warns and never re-arms a latch.

**Auto CI off.** Nothing changes: failed checks record a warning activity, the steering prompt
tells the agent that fixes stay local, and no automatic publish or rebase happens anywhere.

## Protocol

`env.git_observe_publish` returns `rebaseVerdict` (`NOT_NEEDED | MECHANICAL | AGENT | UNKNOWN`),
`rebaseConflictPaths` (empty unless the verdict is `AGENT`), and `localCommitCount`.
Keep these fields in `protocol/environment/schemas/results/git_observe_publish.schema.yaml`,
the Go result struct, the Java record, and the fixtures in sync.

`env.git_push` includes `targetBranch`.
See `protocol/environment/schemas/requests/git_push.schema.yaml`.
It returns `requestedBranch`, `branchCreated`, and `previousBranchMerged` with the commit data.

`env.git_set_remote` takes `remoteUrl`, `defaultBranch`, and `executionId`.
It returns `status`, `defaultBranch`, and `seedCommit`.

Keep the schema, the Go structs, and the Java records in sync.
`TestEnvironmentProtocolParamsMatchSchema` enforces this.
