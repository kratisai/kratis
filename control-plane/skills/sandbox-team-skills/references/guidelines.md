# Team skill guidelines

This guide is the deep dive for the `sandbox-team-skills` skill. Read it when the trigger rules in `SKILL.md` are ambiguous or when you need the full authoring contract.

## Triggers in detail

### The Non-Trivial Rule

Create a skill only when the correct procedure cannot be derived from normal best practices or from the existing documentation. Typical non-trivial procedures:

- A specialized tool invocation with non-obvious flags, environment variables, or socket paths.
- An organization-specific convention that conflicts with the community default.
- A multi-step workflow where one wrong step breaks a later step.

Do not create a skill for "run the tests" or "read the README". Those are derivable.

### The Non-Unique Rule

A skill is a reusable asset. If the procedure applies to one task and never recurs, skip the skill. Ask: would another agent on another task in this team benefit from this? If the answer is no, stop.

### The Scope Rule

- Codebase-specific procedures belong in the repository under `docs/skills/`. Example: how this repository runs its ingestion tests.
- Team-wide procedures belong in team skills, written with `kratis-skill write` and persisted after approval. Example: how every repository of the organization writes its changelog.
- Personal preferences of one user do not belong in any team skill.

## Directory structure

```
.kratis/staging/<skill-name>/
├── SKILL.md                 # YAML frontmatter + concise body (<100 lines)
├── references/              # Detailed guides, contracts, long examples
└── scripts/                 # Executable helper scripts (chmod 0755)
```

- `SKILL.md` is mandatory. The frontmatter must carry `name` and `description`.
- `references/` is optional. Use it to keep `SKILL.md` short. Link to it with relative paths.
- `scripts/` is optional. Ship only scripts the agent cannot trivially inline. Mark them executable.
- The archive must not contain symlinks, absolute paths, or `..` segments. The packager rejects them.

## ASD-STE100 writing

- Use one name for one thing. Do not alternate between synonyms for the same concept.
- Use short common words: start, use, make sure, before, after, about, get, show.
- Use the active voice. "The script reads the file", not "the file is read by the script".
- One instruction per sentence. Maximum 20 words per instruction. Maximum 25 words per descriptive sentence.
- No contractions. Use a, an, the, this, these.
- Numbered lists for steps. One action per item. Imperative form.
- Put a condition before its command.
- American spelling. No marketing adjectives.

## Frontmatter contract

```yaml
---
name: conventional-commits
description: Write conventional commit messages for the organization. Use when committing changes that need a type, scope, and summary line validated by the commit hook.
---
```

- `name` must equal `^[a-z0-9]+(-[a-z0-9]+)*$`, maximum 64 characters.
- The directory name must equal `name` when you use `--dir`.
- `description` is required. Keep it under 255 characters. Include "Use when..." keywords so agents can discover the skill.
- Optional frontmatter keys are allowed, but tools read only `name` and `description`.

## Workflow detail

1. `kratis-skill validate --dir .kratis/staging/<skill-name>`
   - Parses the frontmatter offline. Exits non-zero with the reason on failure.
   - Use `--file <path>` to validate a single `SKILL.md`.
2. `kratis-skill write --dir .kratis/staging/<skill-name>`
   - Packs the directory into a `.tar.gz` archive in memory.
   - Sends the archive to the sidecar over `cli.sock`. The sidecar stages the archive in its state root and sends a HITL approval request to the control plane.
   - The command returns at once and does not wait for the user. The output is `approval requested for <name> (action <actionId>); the skill will be written only after approval`, with exit code `0`.
   - After approval, the control plane reads the staged archive, verifies its size and SHA-256 checksum against the approval snapshot, and stores it under `skills/teams/<teamId>/<name>.tar.gz`. It also records a PUBLISH activity.
   - If a team skill with the same name exists, the control plane replaces description, checksum, and archive in place.
3. Wait for the approval outcome. The control plane sends a system notice for each outcome: approved and saved, approved but not saved, declined, cancelled, or timed out.
4. Remove the staging directory after the outcome: `rm -rf .kratis/staging/<skill-name>`.

## Inspecting team skills

- `kratis-skill list` prints `name<TAB>description` for enabled skills of your team. `kratis-skill list --json` prints JSON.
- `kratis-skill show <name>` prints `name`, `description`, `enabled`, and `checksumSha256`. Add `--json` for `createdAt` and `updatedAt`.

## Verification

A skill is persisted only after the approval outcome. A `kratis-skill write` that exits `0` only requested approval, and a successful `validate` is not persistence. Confirm persistence with the system notice or with `kratis-skill show <name>`, which prints `checksumSha256`. After the outcome, remove `.kratis/staging/` so the next agent does not see a stale copy.
