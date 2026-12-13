# Sandbox Provisioning

A sandbox is an isolated execution environment that runs a single `kratis-connector`
process. The control plane provisions the sandbox, then drives everything else over the
connector's `/ws/env` WebSocket using the `env.*` methods in
[`protocol/environment/openrpc.yaml`](../../protocol/environment/openrpc.yaml). The
connector, in turn, supervises one ACP agent (see [`acp-lifecycle.md`](acp-lifecycle.md)).

## Provider model

The control plane talks to sandboxes only through the
[`SandboxProvider`](../../control-plane/src/main/java/com/kratisai/controlplane/service/SandboxProvider.java)
interface. Every method takes or returns an environment id. The provider owns all Docker
detail: container, network and image names, labels, and ownership checks. Callers never see
them. The interface has these operations:

- `spawnSandbox`, `initializeWorkspace`, `resume`: start a runtime.
- `isSandboxRunning`, `isRetained`: report state.
- `suspend`: snapshot the runtime, then remove compute.
- `terminateSandbox`: remove compute only. Idempotent. Throws if any compute remains.
- `destroy`: `terminateSandbox`, then remove the snapshot.
- `removeSnapshot`: remove the snapshot if this instance owns it.
- `listActiveEnvIds`: environments with compute. `listRetainedEnvIds`: environments with a
  retained snapshot, whatever their row status.
- `captureSidecarLogs`, plus a provider `type`.

Beans implement the interface and are resolved by type in
[`SandboxOrchestratorService`](../../control-plane/src/main/java/com/kratisai/controlplane/service/SandboxOrchestratorService.java).
`ExecutionProviderType` currently has one value, `DOCKER`. Teams name providers in the
`environment_providers` table (`EnvironmentProvider`), each with an optional
`dockerImage`.

Every infrastructure handle — container ids, resource names, snapshot images — stays
inside the provider. The control plane stores no container identity: the provider
resolves resources from the environment id (deterministic names, with container labels as
the discovery mechanism), which is what lets lifecycle reconciliation survive control
plane restarts.

This split is the extension point for new providers: a future provider is a new
`SandboxProvider` bean with a new `ExecutionProviderType`. Everything below under
"Provisioning contract" and "Security boundary" is provider-agnostic.

## Provisioning contract

[`SandboxProvisioningService`](../../control-plane/src/main/java/com/kratisai/controlplane/service/SandboxProvisioningService.java)
drives every sandbox the same way, independent of provider:

1. Resolve the provider by type; `spawnSandbox` creates the runtime resources for the
   environment.
2. `initializeWorkspace` injects and starts the connector with the environment's
   registration token.
3. The connector connects to `/ws/env` and registers (`env.register`).
4. Register the git author identity (`env.registerGitIdentity`) — always, with or
   without a credential. The connector persists `user.name`/`user.email` to
   `$HOME/.gitconfig`, so every git call in the sandbox sees it and it survives
   connector restarts.
5. Deploy Git auth when the repository carries a credential (`env.registerGitAuth`)
   — PAT credential-helper or in-memory `ssh-agent`, exported process-wide. The
   generated credential gitconfig includes `$HOME/.gitconfig`, so the identity
   stays visible while `GIT_CONFIG_GLOBAL` is active.
6. Prepare the workspace: `env.checkout` for an existing repository, or `env.exec`
   `git init` for a new repository; both verify `git rev-parse --verify HEAD`.
7. Write the canonical task file once: probe `workspace/.kratis/ACTIVE_TASK.md`
   (`env.exec`); on a miss write the skeleton (chunked base64, git-ignored). The
   skeleton carries the user task, the guidance section, and the skills marker pair;
   the agent-owned scratch area starts at `## Agent scratch (agent owns below this line)`.
   Then refresh only the skills block with `env.apply_skills` on every launch (the
   sidecar renders the table and splices between the markers atomically), and deliver
   steering with `env.steer`: the sidecar logs a content-keyed guidance entry at the
   bottom of the guidance section — the first entry replaces the `_None yet_`
   placeholder, later entries stack above the skills section heading, so no steering
   bullet ever lands inside the skills section — and then interrupts and queues the
   follow-up turn. All patch anchors are scoped to the platform-owned region above
   the agent-scratch heading.
8. Run harness setup commands (`env.exec` ×N).
9. Launch the ACP agent (`env.launch_acp_agent`). For a sandbox, the environment stays
   `PENDING_CONNECT` until this succeeds; the control plane then promotes it to `CONNECTED`
   and dispatches the initial prompt. If the launch fails, the control plane settles the
   execution to `IDLE`, records an `ERROR` activity, and suspends the sandbox to `SLEEPING` so the
   workspace snapshot is preserved for a later resume.

Steps 3–8 are connector-side behaviour; see [`acp-lifecycle.md`](acp-lifecycle.md) and
[`e2e-agent-orchestration.md`](e2e-agent-orchestration.md) for the full sequence.

## Security boundary

These invariants hold for every provider:

- The image/environment carries no credentials at launch.
- All sensitive material (Git credentials, the LiteLLM virtual key, the connector
  token) is delivered after the connector's WebSocket handshake.
- Git credentials live only in connector memory (credential-helper socket /
  `ssh-agent`), never on the sandbox filesystem or in the agent's environment.
- The agent reaches the model provider only through a session-scoped LiteLLM virtual
  key — real provider keys never enter the sandbox.
- The sandbox has no path to the host Docker daemon or the host filesystem.

## LiteLLM gateway

The control plane registers models at runtime and mints a transient virtual key per
execution (scoped to the execution's models and duration). The connector injects
`${LLM_BASE_URL}`, `${VIRTUAL_KEY}`, and `${LLM_MODEL}` into the harness. LiteLLM records
usage and spend in PostgreSQL (Redis-free) and the key is revoked on termination.

Each key lives inside a `sandbox_execution_usage` segment. A segment opens when the
agent launches (`SandboxProvisioningService.launchAgent` reuses an active key when one
exists, else it mints a key and calls `startUsage`). Sealing a segment sets `revokedAt`
on the usage row. The execution totals are the sum of all segments. A resume opens a new
segment with a fresh key, because sleep seals the old one.

Sleep seals through `SandboxExecutionSuspendedEvent`, not through the complete event.
`sleepEnvironmentInternal` publishes it for the latest execution after the `SLEEPING`
commit. `suspendAfterLostRuntime` settles an interrupted `RUNNING` execution to `IDLE`
and publishes it for the latest execution that stays resumable.
`SandboxExecutionService` handles the event `AFTER_COMMIT` on a worker thread, sealing
both the event's execution and any prior executions on that environment that still hold
active keys. It seals the segment first, waits `usageFinalizeDelay`, fetches final usage
from LiteLLM, applies the totals, publishes `ExecutionStatusChangedEvent`, and revokes
the key. A fast resume inside the delay mints a fresh key because the old segment is
already sealed. The usage refresher cancels its trailing refresh on suspend, so no
refresh races the revoke.

The sleep transaction already sends `TeamEntityChangedEvent(ENVIRONMENTS)` and
`ExecutionStatusChangedEvent`, which refresh the environment list and the chat executions. The
async finalize sends a second `ExecutionStatusChangedEvent` when the totals land.

## Cleanup and reconnect

On completion, termination, or reconnect-lease expiry the control plane:

1. Sends `env.cancel_agent` (connector cancels and stops the agent, deliberately leaving the ACP
   session on disk so a later resume can re-attach).
   The resulting `env.complete` is marked `terminated: true`, so a deliberate stop (including
   the idle-sleeper's gentle pause) is not recorded as an agent failure; the execution settles to
   `IDLE`, not `COMPLETED`.
2. Revokes the active transient LiteLLM virtual key and seals its usage segment.
3. Calls `destroy` on the provider (or `terminateSandbox` to keep a suspend snapshot) —
   idempotent, even if an earlier step fails.

A user **halt** is the single terminate action: `POST /api/v1/chats/{chatId}/executions/{executionId}/halt`.
- Sandbox: marks the execution `COMPLETED`, sets the environment `TERMINATED`, then calls
  `destroy`. It needs no WebSocket session, so a sleeping or disconnected sandbox can always
  be purged. If `destroy` fails, the sweep retries.
- Workspace connector: marks the execution `COMPLETED` and best-effort sends `env.cancel_agent`.
  The connector stays `CONNECTED`.

A transient `/ws/env` disconnect does not terminate the agent or discard its session; the
connector reconnects and re-registers within the lease. The lost-runtime rule gives it the
same `connect-timeout` budget to re-register as a fresh spawn gets: nothing is suspended or
removed while the heartbeat is inside its window, and a heartbeat-fresh row is healthy by
definition. See
[`acp-lifecycle.md`](acp-lifecycle.md) for reconnect and lease behaviour.

## Environment registration

Initial registration and reconnect follow the same `env.register` path:

- Every registration replaces any prior session mapping and reconciles pending HITL requests
  against the sidecar's `pendingHitlIds`.
- If the connector already has an active agent (`hasActiveAgent: true`) or the environment is a
  `CONNECTOR` daemon, registration marks it `CONNECTED`. Otherwise a `SANDBOX` stays
  `PENDING_CONNECT` until its checkout and `env.launch_acp_agent` finish.
- Registration without an active agent publishes `EnvironmentRegisteredEvent`, which redeploys git
  identity/auth and launches the agent for any `RUNNING` or `IDLE` execution (never starting an
  agent turn on resume). The connector's `hasActiveAgent` flag is authoritative; a stale prior
  session mapping never suppresses the launch.

## Suspend and resume

Suspend commits the runner container to a snapshot image and tears the runtime down;
resume restores that snapshot as a fresh container and starts a **new** connector process.
`SandboxProvisioningService.reprovisionEnvironment` reuses steps 1–2 (`resume` +
`initializeWorkspace`) of `provisionEnvironment`.

`ExecutionEnvironmentService.resumeEnvironment` commits `PENDING_CONNECT` in a separate
`REQUIRES_NEW` transaction **before** the Docker spawn. The connector can register while the
resume transaction is still open; if that intent were part of the outer transaction, its late
commit would overwrite the connector's `CONNECTED` status. The response is read in another new
transaction so it reflects the committed status rather than the outer transaction's cached entity.

Because git credentials live only in connector memory, a resumed connector starts
without them. On every fresh `env.register` — spawn or resume — the control plane
re-deploys the git identity and auth for the environment's active execution (steps 4–5)
before dispatching any execution, so publishing works after a sandbox wakes. Transient
reconnects keep the original connector process and its credentials, so they are left
untouched.

A resume never re-dispatches `env.checkout`, so the connector's in-memory diff base
branch is gone. The connector persists the checked-out branch to
`<credentials-dir>/diff_base_branch` at checkout and reloads it on start; when it is
absent, `origin/HEAD` (git's own default branch) is used. A workspace with an origin
remote is therefore never treated as new and never reports the whole tree in the diff.
See [`publish-rebase-flow.md`](publish-rebase-flow.md).

When the latest execution for a resumed environment is `IDLE`, `env.register` launches the
agent after redeploying the git identity and auth (the new connector holds no credentials). The
launch is not a turn: `env.launch_acp_agent` starts the agent and re-attaches the session the
connector persisted at `<credentials-dir>/acp_session_id` (inside the sandbox, so it survives
the snapshot and is never seen by the control plane), using `session/resume` when the agent
advertises `sessionCapabilities.resume`, else `session/load` when it advertises `loadSession`,
else `session/new`. The control plane promotes the environment to `CONNECTED` only after the agent
launch succeeds and does not dispatch a prompt. If that launch fails, the control plane settles
the execution to `IDLE`, records an `ERROR` activity, and suspends the sandbox to `SLEEPING`.

The agent command is owned by the control plane and supplied on every `env.launch_acp_agent`.
`env.acp_prompt` only prompts an already-live session; it never launches or relaunches the
agent. If an already-`CONNECTED` agent exits unexpectedly (`!terminated`), the control plane
records an `ERROR` activity, leaves the execution `IDLE`, moves the environment to
`PENDING_CONNECT`, and triggers one fresh `env.launch_acp_agent`; if that launch fails, a
`SANDBOX` suspends cleanly to `SLEEPING`.

A resume mints a **fresh** LiteLLM virtual key (the previous one was revoked on sleep) and opens
a new `sandbox_execution_usage` segment for it. The execution's reported totals are the sum of all
segments, so usage from every run lifetime aggregates rather than resetting. Each segment records
its own model name, which also leaves room for per-segment model changes later.

Execution duration is tracked as **active time**: `previous_active_ms` holds the total of closed
`RUNNING` segments and `active_since` marks the start of the open segment, so the live total is
`previous_active_ms + (now - active_since)`. Time spent `IDLE` (between turns, or paused while the
sandbox sleeps) is excluded, so the duration shown for a resumed execution reflects work actually
done rather than wall-clock elapsed time. Clients tick this count locally from the two fields (as
`previousActiveSeconds` + `activeSince` in the DTO); the server never republishes per second.
`completedAt` is no longer used as a duration anchor and is left unset on a pause.

## Lifecycle

`EnvironmentLifecycleService` changes environment status. `ExecutionLifecycleService`
changes execution status. Neither writes the other's rows.

### Environment states

| `CONNECTED` | Present | Present only after a prior suspend | Runtime live; an agent launch failure is recorded but does not block the workspace |
| `SLEEPING` | Absent | Present | Resumable |
| `TERMINATED` | Absent | Absent | Final |

The API returns the stored status unchanged. Connection is a separate `connected` flag: true when
the status is `CONNECTED` and the heartbeat is at most 60 seconds old. The UI shows it only while an
execution is `RUNNING` or `IDLE`.

```mermaid
stateDiagram-v2
    [*] --> PENDING_CONNECT : create / spawn
    PENDING_CONNECT --> CONNECTED : connector registers and agent launch attempt finishes
    SLEEPING --> PENDING_CONNECT : user resume
    CONNECTED --> SLEEPING : idle 20m, quiet, no pending HITL
    SLEEPING --> TERMINATED : retention 30d
    PENDING_CONNECT --> SLEEPING : stuck connect, suspend preserved state
    PENDING_CONNECT --> TERMINATED : stuck connect, nothing left
    CONNECTED --> SLEEPING : lost runtime or wedged connector, suspend preserved state
    CONNECTED --> TERMINATED : lost runtime, nothing left past reconnect window
    TERMINATED --> [*]
```

### Clocks

Each transition sets `last_activity_at`. The sweep uses this column as its main clock, and
throttled user read-path touches (publish capability checks, rebase, diff reads, steering;
60-second throttle, no event published) move it too:

- `CONNECTED`: the most recent of the last `RUNNING` execution stopping and the last
  throttled user touch, against `idle-timeout` (20 minutes).
- `PENDING_CONNECT`: entry stamp (`last_activity_at`) on spawn, resume, or registration. While
  no heartbeat has arrived since entry, checked against `connect-timeout` (5 minutes); once the
  connector is heartbeating, checked against `connect-timeout` on `last_heartbeat` plus a `3x`
  `connect-timeout` provisioning ceiling on `last_activity_at` (so long installs are not reaped
  mid-flight, while hung installs still time out). `env.heartbeat` never mutates
  `last_activity_at`.
- `SLEEPING`: time since suspend, against `retention-period` (30 days). Each resume
  restarts it.

A `CONNECTED` row additionally answers to its heartbeat (`last_heartbeat`, refreshed by
`env.heartbeat`): a runner that is up while the heartbeat has been absent for
`connect-timeout` is a wedged connector and is suspended. The idle suspend takes its
`SLEEPING` edge through a compare-and-set on the activity clock *after* `suspend` returns —
never holding the row across provider I/O — so a touch that committed since the sweep's
snapshot leaves the row awake and the sweep retries it later. Two in-memory clocks cover
rows whose `last_activity_at` cannot move (orphans, and a `CONNECTED` row with no
resources at all): they wait out one grace window before the destructive step, so a docker
listing glitch or a connector mid-reconnect can never masquerade as absence.

Teardown always goes through `suspend`, which commits any runner still on disk — including
a stopped corpse whose workspace layer is otherwise unreachable — before removing compute.
A row only becomes `TERMINATED` through the lost-runtime rule when a full reconnect window
confirms nothing remains to preserve.

### Execution states

- `RUNNING` → `IDLE`: the agent finishes a turn for any reason — normal completion, a
  tool or model error, a refusal, a non-zero process exit, or the connector going away.
- Only a new user prompt returns `IDLE` to `RUNNING`. Sidecar activity does not.
- Sleep does not change execution status. A sleep that interrupts a `RUNNING` turn settles
  it to `IDLE`.
- `COMPLETED` is entered only by an explicit user halt. There is no failure or unknown
  execution state; errors live in the activity log and the execution remains steerable.

### Pending human answers

`PendingHitlRegistry` holds approval and question requests that wait for a user answer.
It answers one question: does an execution still wait for a human.
`ExecutionLifecycleService.hasPendingHitl` checks every `RUNNING` and `IDLE` execution
of an environment. The idle sweep skips an environment with a pending request, so sleep
never strands a turn that waits for the user.

### Lost runtime

A runtime is lost when a `PENDING_CONNECT` environment does not register within
`connect-timeout`, or a `CONNECTED` environment has no runner past `startup-grace`
(30 seconds). A running container does not make a `PENDING_CONNECT` environment healthy:
the connector never registered, so the sweep removes it after the timeout. The sweep:

1. Calls `terminateSandbox`. It never commits a snapshot.
2. Transitions to `SLEEPING` if a snapshot exists, otherwise `TERMINATED`, using a
   conditional update that fails if the connector registered in the meantime. A late
   registration is never overwritten with `TERMINATED`; the lost-runtime rule reconciles
   the now-missing runtime.
3. Sets `RUNNING` executions to `IDLE`. `IDLE` executions stay `IDLE` for `SLEEPING`.

### Reaping

The sweep keys all cleanup on the environment row:

| Row | Compute | Snapshot |
|-----|---------|----------|
| `PENDING_CONNECT`, `CONNECTED` | Kept until the lost runtime rule fires, even when the container is still running. | Kept |
| `SLEEPING` | Owned leftovers removed. Status unchanged. | Kept |
| `TERMINATED` | Owned resources removed | Owned snapshot removed |
| No row | Owned resources removed after `startup-grace` | Owned snapshot removed after `startup-grace` |

The sweep never deletes an environment row. Only the user delete action does, and it is allowed
only for a `TERMINATED` sandbox or for a connector that is not connected and has no active
execution. Any other row returns `409 Conflict`. A snapshot
without the `kratis.instance.id` label predates ownership tracking, so the sweep keeps it.
The sweep waits 2 minutes after boot so sidecars can reconnect.

## Current provider: Local Docker

[`LocalDockerSandboxProvider`](../../control-plane/src/main/java/com/kratisai/controlplane/service/LocalDockerSandboxProvider.java)
(`ExecutionProviderType.DOCKER`) manages sandboxes on the local Docker daemon. Per
sandbox it creates three labelled resources:

1. A Docker network (`kratis-net-<envId>`). Its /24 subnet is the first free one in
   `10.210.0.0/16` according to the daemon's live network list, so a control-plane restart,
   a leaked network, or a second instance on the same daemon cannot collide with it. If a
   concurrent process claims the same /24 between listing and creating, the provider retries
   the next free one.
2. A rootless Docker-in-Docker sibling (`kratis-dind-<envId>`, `docker:dind-rootless`,
   `seccomp=unconfined`, `systempaths=unconfined`) with `/dev/net/tun` and unprivileged
   user namespaces.
3. The runner container (`kratis-sandbox-<envId>`) with
   `DOCKER_HOST=tcp://<dind>:2375` so the agent can run Docker/Testcontainers against the
   rootless daemon, isolated from the host.

Every resource carries `kratis.instance.id` and `kratis.sandbox.id` labels. Cleanup
checks the instance label before it removes anything. See [Reaping](#reaping).

**DinD security flags:** the sibling needs `systempaths=unconfined`. Docker's default
masked paths leave non-empty, writable child mounts under `/proc`; the kernel then refuses
a nested procfs mount over them (`fs_fully_visible`), runc inside rootlesskit fails with
`error mounting "proc" to rootfs at "/proc": operation not permitted`, and no inner
container can start. Removing the masks is the only relaxation: the sibling still runs as
uid 1000 with `CapEff: 0` in the host user namespace, sees no host devices, and holds no
host socket. It is never `--privileged` — privilege would expose host block devices to the
agent through the sibling's unauthenticated Docker API. Capabilities are also never
dropped, because rootlesskit's setuid `newuidmap` needs `SETUID`/`SETGID` left in the
bounding set. On kernels where AppArmor gates unprivileged user namespaces
(`kernel.apparmor_restrict_unprivileged_userns=1`) the sibling additionally gets
`apparmor=rootlesskit`.

**Image resolution:** `kratis-runner-base:latest` by default, or the team provider's
`dockerImage` (e.g. a DevContainer image) when set.

**Runner security flags:** `--cap-drop=ALL` re-grants only
`CHOWN`, `DAC_OVERRIDE`, `FOWNER`, `FSETID`, `KILL`, `SETGID`, `SETUID`, `AUDIT_WRITE`
(the package-management minimum) and runs as the non-root user (`--user=1000`). The host
Docker socket is never mounted. Testcontainers needs no capability in the runner: it is a
plain API client of the sibling daemon, so `CAP_SYS_ADMIN` there would buy nothing and
weaken the boundary.

**Testcontainers reachability:** inner containers live in rootlesskit's private network
namespace, so their own IPs are not routable from the runner. Published ports are:
rootlesskit's port driver forwards them into the sibling's namespace, which is why the
runner gets `TESTCONTAINERS_HOST_OVERRIDE=<dind>` and connects to `<dind>:<mappedPort>`.
The sibling's dockerd is also started with
`--host-gateway-ip=<sandbox host>`, so `host.docker.internal` inside the sibling's containers —
including nested sandboxes — resolves to the control plane. The docker default (gateway of the
sibling's own bridge) points at the sibling's daemon instead, which nothing outside the sibling
listens on. The same value is written to the runner's `--add-host` entry.

The sandbox host is the **sandbox network gateway** when the control plane uses the host daemon,
including when the control plane itself runs in a compose container: the gateway is the host, and
the published port reaches the control-plane container. It is **the control plane's own address**
only when the control plane runs inside a sandbox and its `DOCKER_HOST` points at the sibling dind
over TCP; that gateway is the dind, not the host. The connector's `--server-url` and the sandbox's
LiteLLM/registry URLs continue to use `host.docker.internal`, so one mapping serves every consumer.

**Container-to-container addressing:** three consumers, three different addresses, published by
`PostgresTestInitializer` for the test suite.

- *Inner container → inner container* (LiteLLM reaching Postgres) resolves peers by alias on a
  fixed-name user network (`kratis-test-net`): `postgresql://test:test@postgres:5432/litellm`.
  Do not replace this with the bridge gateway plus published port (`172.17.0.1:<mapped>`): that
  listener exists only in the sibling's parent namespace, so from inside LiteLLM it refuses the
  connection and Prisma dies with `httpx.ConnectError`, which surfaces as
  `Container startup failed for image ghcr.io/berriai/litellm`, then a
  class-initialization error in `PostgresTestInitializer`, then cascading Spring context
  failures. The network name is fixed so the container reuse hash stays stable across runs.
- *Test JVM → LiteLLM* (`kratis.litellm.base-url`) must be reachable from the JVM's own
  namespace: `getHost()`, which honours `TESTCONTAINERS_HOST_OVERRIDE` (the sibling name in a
  sandbox, localhost on a developer host).
- *Container → the test JVM* (LiteLLM reaching a `WireMockLlmServer` in the runner) must use
  the **runner's own address**, not the inner gateway and not `host.docker.internal`.
  `kratis.litellm.container-host` carries it: the bridge gateway when the daemon is the host's
  (on a developer host or in a compose container), the JVM's own address only when it runs in a
  sandbox and `DOCKER_HOST` points at the sibling dind. `WireMockLlmServer.getBaseUrl(...)` reads it.
- *Spawned sandbox agent → LiteLLM* (`kratis.litellm.sandbox-base-url`) must be reachable from
  inside a sandbox. Spawned sandboxes sit on the same network as the sibling, so they address
  LiteLLM through its published port on the sibling — the gateway plus published port when the
  daemon is the host's (on a developer host or in a compose container), and `getHost()` only when
  the control plane itself runs in a sandbox. Do not use a container IP: Docker isolates traffic
  between different bridge networks,
  so a peer IP is unreachable from a container on another network.

**Testcontainer lifecycle:** `TESTCONTAINERS_RYUK_DISABLED=true` because Ryuk cannot reach
the sibling daemon. With no reaper, every test JVM would leave its Postgres and LiteLLM
containers behind inside the dind, so the runner also gets
`TESTCONTAINERS_REUSE_ENABLE=true`. That satisfies the `testcontainers.reuse.enable` gate
that `PostgresTestInitializer`'s `withReuse(true)` call requires — without it, reuse is
silently disabled (a log warning, not an error) and the containers accumulate.

**Registry cache:** the sibling is started with `--registry-mirror` from
`kratis.sandbox.docker.registry-mirror`. The dev compose stack publishes its cache on 5002 and deploy
on 5001, so each profile must point at the port its stack actually publishes — the provider
warns at spawn time when the mirror refuses connections, and dockerd otherwise silently falls
back to docker.io, so a stale port looks like slow pulls rather than an error.

**Volume cleanup:** `docker:dind-rootless` declares `VOLUME /home/rootless/.local/share/docker`
and `VOLUME /var/lib/docker`, so Docker creates two anonymous volumes per sibling holding
the dind image store (hundreds of MB to GB). Teardown must use `docker rm -f -v`; without
`-v` every provisioned sandbox leaks those volumes permanently.

**Image contract:** `/kratis/workspace` and `/kratis/logs` must exist and be writable by
the sandbox's non-root user at image build time; ownership is never fixed up at runtime
(see `build/Dockerfile.runner-base`). The control plane derives every sandbox path from
`kratis.sandbox.workspace` (default `/kratis/workspace`): `.kratis/` and `.kratis/skills/`
sit inside the workspace so harnesses restricted to the workspace can read them, while
logs and sidecar state derive from the workspace parent. The sidecar derives its state
root the same way, so an alternate workspace cannot drift from the sidecar.

**Connector injection:** the provider resolves the host binary
(`KRATIS_CONNECTOR_PATH` → `kratis.connector.path` → `sidecar/kratis-connector`),
`docker cp`s it into the runner, then starts it with `docker exec` (`--mode=sidecar`,
`--server-url`, `--token`, `--log-file /kratis/logs/sidecar.log`).

**Teardown:** copy the connector log only when the sidecar never streamed its output
(never connected, or crashed/disconnected) or sandbox debug mode is on. Teardown then
verifies that no owned element remains. If one remains, the call fails and the sweep retries.
