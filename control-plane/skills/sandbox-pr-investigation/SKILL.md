---
name: sandbox-pr-investigation
description: Inspect pull or merge request review comments and CI failures through the Kratis control plane with the kratis-pr CLI, then ask the user how to act on feedback. Use when a review comment, unresolved thread, failed check, or CI failure must be evaluated before code changes.
---

# Investigate a pull or merge request

`kratis-pr` sends requests to the sidecar over a local Unix socket. The control plane holds the git credential and queries the provider. No token enters the sandbox. Payloads are bounded, so request the narrowest view you need.

## Commands

```
kratis-pr status [--pr N] [--json]
kratis-pr activity [--pr N] [--unresolved] [--include-outdated] [--failed-only] [--limit N] [--cursor CURSOR] [--json]
kratis-pr show <id> --save-logs [--save PATH] [--json]
kratis-pr consult --message TEXT --form-file FORM.json [--body TEXT] [--pr N] [--json]
```

- `status` shows the head SHA, `checksState` and `totalItems`. `checksState` aggregates CI check/status execution outcomes only; it is not a review verdict and does not reflect review findings.
- `activity` prints the pull request feed, most recently updated first: review threads (file, line, outdated flag, replies), top-level discussion comments, review bodies, and CI checks/statuses, all as one homogeneous list. Entries carry `id`, `author`, `updatedAt`, `state`, `preview`, `bodyLength`, `url`, and reply metadata when replyable. List entries omit the full body; bodies, replies, annotations, and log tails come from `show`. Results are paginated: pass `--limit` (default 25, max 100) and follow `nextCursor`. Use `--unresolved` to drop resolved threads (supported on GitHub via GraphQL as well as GitLab, Azure DevOps, and Bitbucket; falls back gracefully if GraphQL resolution data is unavailable), `--include-outdated` to keep outdated threads, and `--failed-only` to show only failing checks.
- A check/status item's `state` is its **execution outcome**: `SUCCESS` means the job ran successfully, not that its subject was approved. Review bots (for example "Kilo Code Review") commonly conclude `SUCCESS` when a review completes even though it reports findings. The review verdict is the bot's own comment/thread items — open them with `show <id>` and quote their content. Never summarize a review bot's check as "review passed"; report the review item instead.
- `show <id>` prints one entry with its full `body` (e.g. a review bot's summary posted as a comment), its `replies`, and check `annotations` (up to 100 findings with `level`, `path`, `line`, `title` and `message`).
- Failure logs never print into your context: add `--save-logs` and the **full** log file streams to `.kratis/ci-logs/<id>-logs.txt` in the workspace (`--save PATH` overrides the location). The reply contains the file path in `logPath`; no log bytes appear in the reply itself. For items without logs (non-failed checks, reviews, comments) the item is still returned with a warning on stderr and exit code 0. Errors surface on stderr as `no log is available for this check` (nothing hosted), `the token lacks permission to read this log` (reduce scope expectation), or `download token expired; rerun kratis-pr show` (grant TTL ~1 minute). Grep the file locally; use `grep -nE "ERROR|FAIL|Assert" <path>` style searches. `--logs` is an alias with the same behavior.
- `consult` responds to PR feedback: it asks the user how to reply across one or more feedback points and, where a question's answer is a `kind: "reply"` option, the control plane posts the approved reply directly. Pass `--message` (what the feedback asks and your assessment/evidence) and `--form-file`. It waits for the human decision and prints one consolidated JSON response containing all answers, reply outcomes, and any guidance. **This is the only way to post replies or comments to a pull request.** There is no `reply`, `comment`, or API-token command in the sandbox — never fetch provider tokens via `git credential fill` (the credential helper denies non-git processes) or call provider APIs from the sandbox. To respond to review threads, collect the thread/comment ids from `kratis-pr activity` or `show`, then run one `consult` covering every unanswered thread.

## Consultation form

`FORM.json` is an array of questions. Each question has an `id`, `title`, optional `description`, optional `replyTarget`, `required`, and at least one option with `id`, `label`, optional `description`, `kind` (`"decision"` or `"reply"`), and optional `reply` target/body. A custom free-text option is added automatically so the user can always type their own answer:

```json
[
  {
    "id": "null-check",
    "title": "How should I handle the null check comment?",
    "description": "Reviewer requested validation on input in src/App.java.",
    "required": true,
    "options": [
      {
        "id": "post",
        "label": "Post reply explaining caller contract",
        "kind": "reply",
        "reply": {"commentId": "9876", "body": "Callers guarantee non-null; documented on the interface."}
      },
      {"id": "fix", "label": "Apply null check locally", "kind": "decision", "description": "Add Objects.requireNonNull at boundary"},
      {"id": "stop", "label": "Leave as-is", "kind": "decision"}
    ]
  }
]
```

- Options with `kind: "reply"` cause the control plane to post the approved PR reply directly (with the user able to inspect or edit the reply text) without requiring another round-trip through the agent; the `consult` result reports `replyPosted`, `replyUrl`, or `replyError` per question. Each activity item that accepts a reply carries `replyThreadId` (GitLab discussions, Azure DevOps threads, Bitbucket threads), `replyCommentId` (GitHub review threads), or `replyGeneral: true` (top-level conversation comments, where a reply is posted as a new top-level comment). Map them onto the option's `reply` object as `replyThreadId` → `threadId`, `replyCommentId` → `commentId`, and `replyGeneral: true` → `generalComment: true`.
- An option for a custom free-text answer will always be added, you don't need to add this option.
- Keep question titles and option labels concise and self-explanatory. Do not add boilerplate descriptions that repeat the label or describe the mechanics of posting a reply (for example "Posts the drafted reply to the review thread."); use descriptions only for concrete evidence or differences between options.
- The user sees all questions in one form, one at a time, and submits them together.

## Evaluate before you edit

Read the full thread, the surrounding local code, the tests, and `.kratis/ACTIVE_TASK.md`. Then classify each item:

1. **Valid and in scope.** Fix it directly. Do not ask for extra approval. Run the relevant tests and record the evidence.
2. **Invalid, stale, or already fixed.** Do not make a harmful edit. Collect file, line, and test evidence.
3. **Ambiguous, an architectural trade-off, or scope expansion.** Stop and ask the user with `elicitation/create` or `kratis-pr consult` before editing code.
4. **External, infrastructure, or base-branch failure.** Do not delete tests or weaken assertions. Report the evidence.

Never accept a review comment merely because it exists. Verify the claim against the code.

## Replies and publishing

`kratis-pr consult` is how you reply to PR comments: it requires a human decision in the control plane, so you never post directly. Build one form covering all unanswered threads (one question per thread, `kind: "reply"` options from the item's reply metadata) and call `consult --message` describing the feedback and your evidence. Shell prefix rules and the topic allow-all mode cannot approve it. The control plane approves the `kratis-pr` command itself without a human. Wait for the answer to the consultation question, not for a command approval. If the user declines, the command exits non-zero. If the upstream credential is read-only, the provider returns an error.

When Auto CI is enabled for the topic, commit your fixes and keep the workspace ready—the platform pushes updates to the existing pull request when your turn settles. Otherwise, fixes stay local and pushing follows the normal Kratis publish flow. Either way, posting replies to review threads still goes through `kratis-pr consult`.

## Failures

- `not supported` means the repository uses SSH or a generic transport. Report it.
- `no active execution` means no task turn is active.
- Socket errors: read `/kratis/logs/sidecar.log`.
- `forbidden git subcommand/parameter 'credential'` from the credential helper means you tried to obtain a provider token (for example `git credential fill`) outside a git remote operation. Tokens never leave the control plane. Do not retry with `gh`, `curl`, or API calls: agents answer PR feedback with `kratis-pr consult`, which posts approved replies through the control plane.
