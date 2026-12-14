# Protocol

Canonical JSON-RPC 2.0 schemas and fixtures for Kratis WebSockets. Java, Go, and TypeScript extract from this directory. Drift fails the build. The [Mermaid grammar contract](mermaid-grammar/README.md) defines the shared diagram subset and conformance cases.

See the [root README](../README.md) for product context.

## Endpoints

| Path | Peer | Auth |
|------|------|------|
| `/ws/client` | Web UI | JWT (`auth`) |
| `/ws/env` | `kratis-connector` | Environment token (`env.register`) |

Overview: [`docs/knowledge/websocket-api.md`](../docs/knowledge/websocket-api.md). New method: [`docs/skills/websocket-method.md`](../docs/skills/websocket-method.md).

## Layout

```
protocol/
├── common/                 # envelopes and error-codes.json
├── client/
│   ├── openrpc.yaml        # web → control plane
│   ├── schemas/
│   └── examples/
└── environment/
    ├── openrpc.yaml        # connector ↔ control plane
    ├── schemas/
    └── examples/
```

- `client/openrpc.yaml` — UI methods. `x-kratis-streaming: true` marks a streamed result. `x-kratis-notifications` lists server-push payloads (`id=null`).
- `environment/openrpc.yaml` — connector methods. `x-kratis-message-kind: notification` means no response (completion arrives on a later method).
- `schemas/results/*.schema.yaml` — one schema per result `type`, pinned with `const`.

## Conformance

Each implementation models methods and payloads as a closed set:

- **Control plane:** sealed records in `com.kratisai.controlplane.api.wsdto`. `ProtocolConformanceTest` (`./mvnw test`).
- **Web:** `CLIENT_METHODS` and `CLIENT_RESULTS` in `web/src/protocol/`. `protocol-conformance.test.ts` (`npm test`).
- **Sidecar:** `EnvironmentMethods` in `sidecar/rpc/protocol_methods.go`. `protocol_conformance_test.go` (`go test ./...`).

Java DTO validation uses record compact constructors (`Objects.requireNonNull`). That stays GraalVM AOT-safe without extra reflection hints.

## Strictness and deploy compatibility

Environment payload parsing is strict (`FAIL_ON_UNKNOWN_PROPERTIES=true`): schemas and sidecar structs carry
`additionalProperties: false` and both ends are expected to match exactly. The benefits are drift failing the build
and undecodable frames failing loudly — but there is no negotiated capability handshake on these notifications (they
have no `id`), so removing, renaming, or adding any `env.*` field (even optional `omitempty` fields on the sidecar,
which old control planes reject with `-32602`) requires a **lockstep deployment** of the control plane first and
the sidecar binary second. In a mixed window an old sidecar sending a removed field gets its notification warn-logged and
dropped by the control plane while the sidecar considers it delivered; for completion-like notifications (e.g.
`env.acp_prompt_complete`) that means an execution can stay `RUNNING` until the sidecar is upgraded. Never rely on
an old-sidecar tolerance shim (e.g. `@JsonIgnoreProperties` whitelists) to paper over a field change.
