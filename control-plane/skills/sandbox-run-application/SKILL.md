---
name: sandbox-run-application
description: Start or deploy an application in the Kratis sandbox, keep it alive across agent turns, prove it is up, and share a user-openable preview URL. Use when deploying a live preview, dev-testing a server, a web app, or any long-running process, when a task needs a running service, or when the user asks to deploy, run, or preview the app.
---

# Run or deploy an application in the sandbox

The sandbox is a non-root container with no published ports. A user cannot open a sandbox
service in a browser directly. When the user asks to deploy or preview the app, start it in the
sandbox and share a live preview URL through the control plane so the user gets a working link
(see `sandbox-share-with-user`). Read `references/reachability.md` before you rely on any address.

## Serve under the preview base path

The user-facing URL is `/preview/<environmentId>/<port>/`, so build and serve the app with that
path as its base. An app built with the default `/` base emits root-absolute asset URLs
(`/assets/...`); those load from the control-plane origin instead of the preview and 404. The
sandbox exposes the environment id as `KRATIS_ENVIRONMENT_ID`.

For Vite, set the base through the project's `VITE_BASE_PATH` hook:

```
PREVIEW_BASE="/preview/${KRATIS_ENVIRONMENT_ID}/4173/"
VITE_BASE_PATH="$PREVIEW_BASE" npm run build
VITE_BASE_PATH="$PREVIEW_BASE" setsid npx vite preview --host 0.0.0.0 --port 4173 > /tmp/app.log 2>&1 < /dev/null
```

Use the same base for a dev server if you run one. For other frameworks set the equivalent
base/asset prefix (Next.js `basePath`, Angular `--base-href`, Django `FORCE_SCRIPT_NAME`, or a
router mount path). The `--path` flag is relative to that base: `--path /repos` opens
`/preview/<environmentId>/4173/repos`, which the app routes as `/repos`.

If the app cannot be mounted under a path, share screenshots instead of a broken preview.

## 1. Start so the process survives

A plain `cmd &` and `nohup cmd &` die between turns, because each command runs in its own
process group that is torn down. Use `setsid` to start a new session:

```
setsid <command> > /tmp/<app>.log 2>&1 < /dev/null
```

- Bind to `0.0.0.0` so the sandbox-net IP and inner containers can reach the service.
- Use a port of 1024 or higher. That is the portable rule even though this image allows
  lower ports.

## 2. Poll until it is up

`curl` has no wait flag. Poll the preview base path with a bounded loop. Each command runs in a
fresh shell, so set the base in the same command:

```
PREVIEW_BASE="/preview/${KRATIS_ENVIRONMENT_ID}/4173/"
for i in 1 2 3 4 5 6 7 8 9 10; do curl -sf -m 2 "http://127.0.0.1:4173$PREVIEW_BASE" >/dev/null && break; sleep 1; done
```

If the loop ends without a hit, read the log tail and stop with a clear message:

```
tail -n 40 /tmp/<app>.log
```

## 3. Verify from inside

```
PREVIEW_BASE="/preview/${KRATIS_ENVIRONMENT_ID}/4173/"
curl -sS -m 3 "http://127.0.0.1:4173$PREVIEW_BASE"
curl -sS -m 3 "http://$(hostname -I | awk '{print $1}'):4173$PREVIEW_BASE"
curl -sS http://host.docker.internal:8080/actuator/health
```

The first two are the runner loopback and sandbox-net IP; the last is the control plane.

## 4. Share a preview URL with the user

Once the app answers, share it so the user can open it. Run `kratis-share preview`; the sidecar
forwards the request to the control plane, which owns the address translation and records the URL
in the task activity log:

```
kratis-share preview --port 4173 --label "Web app" --path /
```

The command prints a URL like `/preview/<environmentId>/4173/` on the control-plane origin. Do not
hand the user a raw sandbox IP or port — those are not reachable from the user's browser. See
`sandbox-share-with-user` for the full contract.

## Document preview setup in `.kratis/PREVIEWS.md`

After each successful `kratis-share preview`, write or append an entry to
`workspace/.kratis/PREVIEWS.md` using `references/previews.md`. Record the port, preview label,
working directory, launch command, required environment variables, and test or health-check
command. Update an existing entry when its setup changes. The sandbox stays awake while a preview
is active, for up to 4 hours; the deadline can be extended or the preview can be stopped from the
activity log. The application process remains under agent control and is not relaunched automatically.

## 5. Stop cleanly

Find and kill the process, then confirm the port is released:

```
PREVIEW_BASE="/preview/${KRATIS_ENVIRONMENT_ID}/4173/"
pkill -f '<command>' ; sleep 1 ; curl -sS -m 2 "http://127.0.0.1:4173$PREVIEW_BASE" ; echo "exit=$?"
```

`curl` exit 7 means the port is released. Do this between runs so no orphan holds the port.

## 6. Keep evidence out of the diff

Write transient artifacts (logs, HAR, coverage, test output) under `.kratis/`, for example
`.kratis/evidence/`. That directory is git-excluded, so the artifacts survive the suspend snapshot
but never enter the execution diff. Only intent-add an artifact (`git add -N <path>`) when the user
wants it as a deliverable in the change set. The sandbox suspends after 20 minutes idle and a
runtime server dies with the runtime; only files in the snapshot survive.

## Common failures

- `GET /assets/... 404` on the control-plane origin - the app was built with base `/` instead of
  the preview base. Rebuild with `VITE_BASE_PATH="/preview/${KRATIS_ENVIRONMENT_ID}/4173/"`
  (or the framework equivalent).
- `curl: (7) Failed to connect` after `cmd &` - the process died with the turn. Use `setsid`.
- `curl: (28)` timeout to a container IP - use `$TESTCONTAINERS_HOST_OVERRIDE` with the
  published port, never the container IP.
- An inner container cannot reach the runner by `host.docker.internal` - that points at the
  control plane. Use the runner's sandbox-net IP.
- `pkill` or `ps` missing - install `procps` first (see `sandbox-package-install`).

Address rules and the reachability matrix: `references/reachability.md`.
