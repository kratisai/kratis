---
name: sandbox-share-with-user
description: Share sandbox results with the user through the Kratis control plane. Use when an agent has a user-facing result to expose, such as a running application preview URL, a screenshot, a chart, or a markdown report. Covers the kratis-share CLI, image and markdown attachments, preview URLs, and verification in the task activity log.
---

# Share sandbox results with the user

The user cannot reach the sandbox network. To show a result, share it through the control plane with `kratis-share`. The CLI sends the request to the sidecar over a local Unix socket. The control plane stores attachment bytes, translates preview addresses, and writes an entry into the task activity log. Nothing written or shared through `kratis-share` enters the git diff.

## 1. Share a running application preview

When `sandbox-run-application` has a service up on a sandbox-local port, run:

```
kratis-share preview --port 3000 --label "Web app" --path /
```

Build and serve the app under the preview base (`/preview/<environmentId>/<port>/`), as described in `sandbox-run-application`. Otherwise its root-absolute assets load from the control-plane origin and 404.

Flags:
- `--port` (required, 1-65535)
- `--label` (required, shown in the activity log)
- `--path` (optional, appended to the preview base)
- `--description` (optional)

On success, `kratis-share` exits `0` and prints the control-plane-origin URL, for example `/preview/<environmentId>/3000/`. Never hand the user a raw sandbox IP or port.

## 2. Share an attachment (image or markdown)

Only images (`image/png`, `image/jpeg`, `image/webp`, `image/gif`, `image/svg+xml`) and markdown (`text/markdown`) are supported.

```
kratis-share attachment \
  --file .kratis/test-results/shot-1.png \
  --title "Checkout screenshot"
```

For a markdown report:

```
kratis-share attachment \
  --file .kratis/test-results/report.md \
  --title "Run report"
```

Flags:
- `--file` (required, path to an existing file under 6 MB)
- `--title` (required, shown in the activity log)
- `--kind` (optional when extension is standard, `image` or `markdown`)
- `--content-type` (optional when extension is standard)
- `--id` (optional, defaults to the filename stem; must be unique and match `[A-Za-z0-9][A-Za-z0-9._-]{0,127}`)
- `--summary` (optional)

## 3. Verify before reporting success

Every `kratis-share` command is synchronous. Do not claim a preview or attachment was shared unless:
1. `kratis-share` exited `0`.
2. `kratis-share` printed the control-plane URL (`/preview/...` or `/attachments/...`).

If you share multiple screenshots (for example collapsed and expanded UI states), verify that the files differ (`sha256sum`) and capture distinct states before sharing both.

## 4. Playwright screenshots

`sandbox-playwright-e2e` writes artifacts under `.kratis/test-results/` (git-excluded). Pass the screenshot path directly to `kratis-share attachment`. Do not `git add` test artifacts.

## 5. Failures

If `kratis-share` fails, it exits non-zero and prints the error on `stderr`:
- `unsupported attachment kind` - only `image` and `markdown` are supported.
- `attachment exceeds` - the file is over 6 MB. Resize the image or split the report.
- `no active execution` - the sidecar has no active execution. Run `kratis-share` while a task turn is active.
- `connect` / `socket` error - check `/kratis/logs/sidecar.log` (`tail -n 40 /kratis/logs/sidecar.log`).

The full contract and control-plane proxy/storage design live in `references/share-contract.md`.
