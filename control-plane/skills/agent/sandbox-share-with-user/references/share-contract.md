# Share CLI and control-plane contract

Reference for `sandbox-share-with-user`. The agent runs `kratis-share`; the CLI talks to the sidecar over a private Unix domain socket; the sidecar forwards `env.preview` or `env.attachment` to the control plane over the environment WebSocket. The control plane owns sandbox-to-user address translation and storage.

## Transport and invocation

- On startup, the sidecar binds a `0600` Unix socket in a process-private temporary directory and writes a `kratis-share` shim in its state `bin/` directory.
- The sidecar prepends that `bin/` directory to `PATH` for the ACP agent process and ACP terminals, so `kratis-share` works in both Docker sandboxes and `--mode=daemon` workspaces.
- Each `kratis-share` call is synchronous: the CLI exits `0` and prints the control-plane URL only after the control plane confirms persistence, or exits `1` with the error on `stderr`.

## Preview command (`kratis-share preview`)

```bash
kratis-share preview --port 3000 --label "Web app" --path /health --description "optional note"
```

- `--port` (required, 1-65535) and `--label` (required) are validated locally before sending.
- The sidecar fills the current `executionId` and sends `env.preview { executionId, port, label, path, description }`.
- The control plane records a `PUBLISH` activity with `previewUrl` and `previewLabel` in the detail, broadcasts it, and returns `{ type: "env_preview", status: "published", previewUrl }`.
- The preview URL is control-plane-relative: `/preview/<environmentId>/<port>/<path>`. The control plane proxies `/preview/<environmentId>/<port>/**` to the sandbox-local port, so the user only ever sees the control-plane origin.

## Serving under the preview base

The app must be built and served with `/preview/<environmentId>/<port>/` as its base path; the sandbox exposes `KRATIS_ENVIRONMENT_ID`. Root-absolute asset URLs (`/assets/...`) that omit the base load from the control-plane origin and 404. Use the framework base/asset-prefix setting (for Vite, the project reads `VITE_BASE_PATH`).

The proxy inspects the first served HTML document and remembers whether the app advertises the preview prefix. Base-aware apps receive the full `/preview/<environmentId>/<port>/...` path; root-mounted apps receive the path with the prefix stripped. Simple root-mounted services still work, but their own router and root-absolute assets still need the base path to navigate inside the preview.

## Attachment command (`kratis-share attachment`)

```bash
kratis-share attachment \
  --file .kratis/test-results/shot-1.png \
  --title "Checkout screenshot" \
  --id shot-1 \
  --summary "optional one-liner"
```

- `--file` (required): regular file under 6 MB. The CLI resolves the absolute path before calling the sidecar.
- `--kind` (optional for standard extensions): `image` or `markdown`. Anything else is rejected before upload.
- `--title` (required): shown in the activity log.
- `--content-type` (optional for standard extensions): `image/png`, `image/jpeg`, `image/webp`, `image/gif`, `image/svg+xml`, or `text/markdown`. The control plane rejects anything else.
- `--id` (optional): defaults to the payload filename stem. Must be unique and a single path-safe token (`[A-Za-z0-9][A-Za-z0-9._-]{0,127}`); `..` and path separators are rejected. It becomes part of the blob path and the view URL.
- The sidecar fills `executionId`, reads the file, base64-encodes it, and sends `env.attachment { executionId, attachmentId, kind, title, contentType, contentBase64, summary }`.
- Size: the file must be under 6 MB. Base64 inflates it by 4/3, so the encoded frame stays well under the 12 MB WebSocket frame limit.
- The control plane stores the bytes in blob storage under `attachments/<environmentId>/<attachmentId>`, writes a `.content-type` sidecar, records an `ATTACHMENT` activity whose detail carries the `attachment` metadata, broadcasts it, and returns `{ type: "env_attachment", status: "published", attachmentId, viewUrl }`.
- The view URL is `/attachments/<environmentId>/<attachmentId>`, served inline by the control plane. It is a capability URL: the environment id and attachment id are unguessable tokens, so the web UI can render the thumbnail with a plain `<img src>` without an auth header.

## Control-plane address translation

The user-facing URL is always control-plane-origin. The control plane resolves the sandbox-local upstream itself: it discovers the runner container address on `kratis-net-<environmentId>` and, when the control plane runs in a container, joins that network before proxying. The sandbox address never appears in the activity log or the URL the user opens.

## What the web UI renders

- Preview: an activity-log row with the label and an "Open preview" link.
- Attachment: an activity-log row with the title and an inline thumbnail for images; clicking expands to the full image, or fetches and renders the markdown.

## Supported types and extension path

Only images and markdown ship initially. Both the CLI/sidecar and the control plane validate `kind` and `contentType`, so unsupported types fail with a clear error rather than being stored. Add new kinds by extending the `kind` enum and content-type allowlist in one place each.
