# Architecture

## Runtime boundary

The Compose UI never loads a remote DSH Web page. Every configured Host owns an
independent runtime:

```text
Direct profile  -> cbssh TCP transport ---------------------> OpenSSH
Tailnet profile -> cbssh SOCKS transport -> tsnet loopback -> OpenSSH
                                                           -> SSH local forward
                                                           -> 127.0.0.1:3080 DSH API
```

A Host runtime owns its SSH control connection, DSH loopback forward, HTTP
client, mux and host event streams, PTY set, reconnect generation, cancellation,
and error state. `HostSessionRef`, `HostWorkspaceRef`, `HostRpcRef`, and
`HostTerminalRef` always carry `hostId`; a global current Host is never a routing
input.

## Native DSH protocol

`DshMobileApiClient` consumes the existing DSH `/api/<method>` envelopes. V1
supports describe, directory/workspace/session operations, history,
prompt/steer/cancel, model selection, approval/question response, and mux/host
events. WebSocket is preferred for events and SSE is the bounded fallback. A new
generation is issued on reconnect, so events from an obsolete connection are
discarded before state mutation.

The remote API is reached only through a loopback-bound SSH local forward. When
the service probe is unavailable, the only permitted bootstrap is:

```text
dsh web-background --host 127.0.0.1 --port <validated-port>
```

No automatic install, upgrade, arbitrary command, port scan, or process kill is
implemented.

## Embedded Tailnet

The Go facade owns one userspace `tsnet.Server`. Kotlin can start or stop it,
read a sanitized status/peer snapshot, and obtain an authenticated SOCKS5
endpoint. It cannot obtain a raw `net.Conn`, auth key, or LocalAPI credentials.
The stable Tailnet peer id and SSH host key are independent identity checks.

## Deferred scope

V1 deliberately excludes file editing, Git UI, third-party plugin UI, and any
embedded Web surface. Remote DSH execution plugins still run in their own Host
runtime; unknown events are rendered only as inert summaries.
