# DSH T-remote

DSH T-remote is an Android 8+ native multi-host DSH client and SSH terminal. It
is maintained as an independent fork of [ConnectBot](https://github.com/connectbot/connectbot)
and retains its Apache-2.0 licensed host, key, PTY, and foreground-service
foundation.

## Native V1

- Application id: `com.dsh.t.remote`
- Direct SSH and embedded userspace `tsnet` routes
- One isolated DSH runtime per Host, reached through an SSH loopback forward
- Native workspace/session aggregation, history, prompt/steer/cancel, model
  selection, approvals, and structured questions
- Multiple SSH terminals across multiple Hosts
- No WebView, iframe, remote Web page, or Web-mode switch

```text
Jetpack Compose -> SSH/Tailnet -> SSH loopback forward
                -> remote 127.0.0.1:<dshPort> HTTP + WebSocket/SSE API
```

The remote listener stays on loopback. If it is absent, the client may execute
only `dsh web-background --host 127.0.0.1 --port <validated-port>`. Closing the
app closes client connections but does not stop the remote DSH service.

See [`docs/architecture.md`](docs/architecture.md),
[`docs/security.md`](docs/security.md), and
[`docs/spike-status.md`](docs/spike-status.md).

## Build

Prerequisites are documented in [`docs/development.md`](docs/development.md).
Build the OSS debug APK with:

```powershell
.\gradlew.bat :app:assembleOssDebug
```

The Android app is isolated in this repository. The sibling `dsh-core`
repository is not modified by this client.

Release signing is supplied through external Gradle properties; see
[`docs/development.md`](docs/development.md). APK and AAB files belong in GitHub
Releases with SHA-256 checksums as described in [`RELEASES.md`](RELEASES.md).
