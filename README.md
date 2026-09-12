# DSH T-remote

> **DSH 0.1.2 Preview** — compatible with DeepSeek Harness `0.1.2-rc.1`.
> DSH 0.1.5 adaptation is in progress; it is not supported yet and has no
> announced release date.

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

## Support and related project

The companion remote plugin repository is
[DSH Remote Hosts](https://github.com/catcatchcatast/dsh-remote-hosts).
Use [GitHub Issues](https://github.com/catcatchcatast/dsh-t-remote-android/issues)
for ordinary questions, [SUPPORT.md](SUPPORT.md) for support guidance, and
[SECURITY.md](SECURITY.md) for private reports. Downloads are on
[GitHub Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases).

Search terms: DeepSeek Harness, DSH, Android client, mobile client, remote
hosts, remote plugin, multi-host, SSH, Tailscale; DSH 安卓客户端, DSH 手机端,
多主机客户端.

## License

The project is licensed under Apache-2.0. ConnectBot and other third-party
copyrights remain under their original licenses; see [LICENSE](LICENSE),
[NOTICE](NOTICE), and [third-party licenses](docs/third-party-licenses.md).
