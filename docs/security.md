# Security model

## Required invariants

- No `VpnService`, WebView, iframe, public DSH listener, arbitrary port scan, or
  arbitrary remote bootstrap command is present.
- A Tailnet stable node id and an explicitly accepted SSH SHA256 host fingerprint
  are both required for a Tailnet Host. Fingerprint changes are hard failures.
- Agent forwarding is disabled by default. DSH approvals are never answered
  automatically.
- SSH secrets and tsnet state are protected by Android Keystore-backed encryption
  and excluded from Android backup.
- Tailnet logout closes Tailnet-backed SSH channels before deleting node state.

## Loopback and routing

Android loopback is not treated as an authorization boundary. A local forward is
owned by exactly one Host runtime and targets only that Host's remote
`127.0.0.1:<validated-port>`. Every API operation validates its compound Host
reference before selecting the tunnel. No generic proxy or browser surface is
exposed.

The only automatic remote command is constructed from fixed arguments:

```text
dsh web-background --host 127.0.0.1 --port <validated-port>
```

The client does not stop that process when a tunnel, App, or phone disconnects.

## Human interaction and logging

SSH host keys require human confirmation on first use and hard-fail on change.
Approvals and questions display their Host and session context; duplicate
responses remain rejected by DSH. Lock-screen notifications must not contain
conversation text or sensitive tool arguments.

Upstream tsnet may upload operational logs to Tailscale, which is disclosed
before startup. App logs must redact authorization URLs, proxy credentials, SSH
identities and addresses, commands, prompts, conversation bodies, keys, and
cookies.
