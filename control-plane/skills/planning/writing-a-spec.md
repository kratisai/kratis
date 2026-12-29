---
name: writing-a-spec
description: Writes and changes canvas SPEC and DOCUMENT documents for Kratis. Use when you write an execution plan, create or patch a canvas SPEC, record research or trade-offs in the canvas, or find unresolved options in a task.
---

# Write a Canvas SPEC or DOCUMENT

## The rule

A SPEC is an executable hand-off. It contains directions and decisions only. It has no options,
no alternatives, no open questions, and no approval requests.

## Where options and questions go

Resolve each decision first, with repository or wiki evidence. Keep an unresolved option in a
DOCUMENT canvas and discuss it with the user. Move only resolved decisions into the SPEC. Never
write "we could", "either", "TBD", or an open question in a SPEC.

## SPEC or DOCUMENT

| Type | Use |
| :--- | :--- |
| SPEC | Executable hand-off. Requires `repoName` or `newRepoName`. Launches with Run. |
| DOCUMENT | Research, architecture write-ups, option analysis, trade-offs, and open questions. Takes no repository. |

## Workflow

1. Call `list_canvas_documents` first to find existing documents.
2. Use `patch_canvas` to change an existing document. Use `write_canvas` for a new document.
3. Tell the user that the canvas panel shows the document. Tell the user that Run authorizes
   execution.

## Repository selection

Call `list_repositories` first. Use `repoName` for every task on an existing repository. Use
`newRepoName` only for greenfield work after the user confirms it.

## Structure of a SPEC

Use these sections in order: Goal, Decisions, Changes, Tests, Acceptance criteria, Verification.
Use exact file paths, symbol names, `- [ ]` checkboxes, and verification commands.

## Mermaid

Wrap each diagram in a fenced block whose language is `mermaid`. Follow the Kratis Mermaid subset
from the system prompt.

## UI and frontend work

For UI and frontend work, require headless Chromium screenshots through the
`sandbox-playwright-e2e` skill. Save screenshots under `.kratis/` and do not commit them to git.
Share them with `kratis-share attachment` from the `sandbox-share-with-user` skill. Add visual
verification checkpoints to the Definition of Done.

## Prose

Write in ASD-STE100 Simplified Technical English, per the `ste-writing` skill.
