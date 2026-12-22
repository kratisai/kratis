---
name: sandbox-team-skills
description: Author and persist team skills with the kratis-skill CLI. Use when an execution agent creates a reusable procedure for the team, such as a repeated multi-turn workflow, a cross-repo standard, or a specialized tool invocation. Covers staging under .kratis/staging/, validate, write, and verification after approval.
---

# Persist team skills with kratis-skill

The sandbox cannot modify the repository skill catalog. To make a procedure available to all agents of the team, persist it as a team skill with `kratis-skill`. The CLI sends the archive to the sidecar over a local Unix socket. The sidecar stages the archive and sends an approval request to the control plane. The control plane stores the skill and attaches it to your team only after the user approves the request. Team skills are not part of the git diff.

## 1. Decide if a team skill is warranted

Apply all three rules before you write anything:

- **The Non-Trivial Rule.** Do not create a skill when the correct procedure is easy to derive from standard documentation or from the code.
- **The Non-Unique Rule.** Do not create a skill for a one-off task. Skills are for procedures that recur across turns and sessions.
- **The Scope Rule.** Codebase-specific procedures belong in repository skills (`docs/skills/`). Team skills are for cross-repo standards, organization patterns, and specialized tools.

If any rule fails, stop. Do not create the skill.

## 2. Author the skill

A team skill is a directory with a `SKILL.md` and optional `references/` and `scripts/`.

- `name`: lowercase letters, digits, and single hyphens (`^[a-z0-9]+(-[a-z0-9]+)*$`, max 64 characters). The directory name must match `name`.
- `description`: required, one or two sentences, with "Use when..." trigger keywords. Max 255 characters.
- Body: markdown after the YAML frontmatter. Keep it concise, use imperative steps, and keep the file under 100 lines.
- `scripts/`: executable helper scripts only, `chmod 0755`.
- Archive limits: the packed `.tar.gz` archive (the gzipped size, not the unpacked total) must be at most 8 MiB (8,388,608 bytes). No symlinks, no absolute paths, no path traversal.

Write the prose in ASD-STE100 Simplified Technical English. See `references/guidelines.md` for trigger, STE, and layout details, and `references/example-skill/` for a minimal example.

## 3. Stage the skill

Stage every skill under `.kratis/staging/<skill-name>/`. The `.kratis/` directory is git-excluded, so staging never pollutes `git status` or the diff.

```
.kratis/staging/<skill-name>/
├── SKILL.md                 # YAML frontmatter + concise body
├── references/              # optional detailed guides
└── scripts/                 # optional executable helper scripts
```

## 4. Validate, write, verify

Run the commands in order:

1. `kratis-skill validate --dir .kratis/staging/<skill-name>`
2. `kratis-skill write --dir .kratis/staging/<skill-name>`
3. Read the output. The control plane approves the `kratis-skill write` command itself without a human. A successful call prints `approval requested for <name> (action <id>); the skill will be written only after approval`. This means the approval is pending. The control plane stores the staged write only after the user approves it. The skill is not persisted yet.
4. Continue your task. The control plane sends a system notice with the outcome of the approval.
5. Remove the staging directory after the outcome: `rm -rf .kratis/staging/<skill-name>`

`validate` exits `0` on success and prints `valid: <name>`. `write` packages `.kratis/staging/<skill-name>/` into a `.tar.gz` archive in memory, checks the name and description, stages the archive in the sidecar state root, and sends an approval request. The control plane stores the skill only after the user approves it. An existing skill with the same name is replaced in place.

## 5. Inspect team skills

- `kratis-skill list` — table of enabled team skills (`name<TAB>description`). Add `--json` for JSON.
- `kratis-skill show <name>` — name, description, enabled flag, and checksum. Add `--json` for timestamps too.

## 6. Failures

If a command fails, it exits non-zero and prints the error on `stderr`:

- `must match its location` — the frontmatter `name` does not match the staged directory name.
- `requires a description` — add a `description` to the frontmatter.
- `must be at most 255 characters` — shorten the `description`.
- `path traversal` / `must not contain links` — remove `..` segments, absolute paths, and symlinks from the staged directory.
- `no active execution` — run `kratis-skill write` during an active task turn.
- `connect` / `socket` error — check `/kratis/logs/sidecar.log`.

Do not claim a skill was persisted unless a system notice confirms the write, or until `kratis-skill show <name>` reports the skill. A `kratis-skill write` that exited `0` only requested approval.
