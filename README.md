# DSH T-remote

[简体中文](README.zh.md)

> **Current release: DSH 0.1.2 Preview**
>
> Compatible with DeepSeek Harness `0.1.2-rc.1`. DSH 0.1.5 adaptation is in progress; it is not supported yet, and no release date is promised.

DSH T-remote is a native Android 8+ client for operating DeepSeek Harness (DSH) across multiple computers. It combines a DSH conversation client, an SSH terminal, and an embedded userspace Tailscale connection in one app. Each computer keeps its own DSH runtime, account, workspaces, sessions, and tasks.

[Download the preview APK](https://github.com/catcatchcatast/dsh-t-remote-android/releases/tag/v0.1.2-preview) · [Host setup](docs/host-setup.zh.md) · [Architecture](docs/architecture.md) · [Remote plugins](https://github.com/catcatchcatast/dsh-remote-hosts)

The published APK is an OSS debug-signed preview for testing. Its package name is `com.dsh.t.remote.debug`, and it is distributed outside app stores.

## Project advantages

- **Native Android interface.** Conversations, project navigation, approvals, questions, model selection, notifications, and terminals are rendered locally with Jetpack Compose rather than a remote Web page.
- **Multiple independent hosts.** Windows and Linux computers keep separate connection state, projects, sessions, drafts, caches, and terminals.
- **Private network path.** The app can reach hosts through embedded userspace `tsnet` or a normal SSH route while DSH remains on the computer's loopback address.
- **Fast conversation reopening.** Encrypted local previews provide readable cached content first, then recent history and network updates are merged in sequence.
- **Lower default transfer cost.** Tool cards load a safe summary by default; complete parameters, output, and diffs are fetched only when the user opens the details.
- **Task continuity.** Closing the app or losing the phone connection does not stop a task running on the host. Reconnection resumes from the persisted event sequence.
- **Failure isolation.** One offline host, broken session, or failed detail page does not invalidate other hosts or conversations.
- **Integrated SSH terminal.** The same host identity and route can open real terminal sessions without mixing terminal ownership between computers.

## Feature list

| Feature | What the user gets | 0.1.2 Preview |
| --- | --- | --- |
| Host management | Add, edit, connect, disconnect, and distinguish multiple SSH/DSH hosts. | Available |
| Embedded Tailnet | Sign in to a userspace Tailscale node without Android `VpnService` or taking over other app traffic. | Available |
| SSH authentication | Ed25519 key generation, Android Keystore protection, host fingerprint confirmation, and per-host authentication. | Available |
| Workspace and session browser | Browse host-owned projects and sessions, group by project or time, search, rename, branch, archive, and create sessions. | Available |
| Native conversation timeline | Display user/assistant text, reasoning, Markdown, tool summaries, goals, todos, and sub-agent attribution. | Available |
| Sending and intervention | Send, queue, steer, edit queued input, remove queued input, and cancel an active run. | Available |
| Approvals | Show the context required for a decision and handle approve/deny state consistently across clients. | Available |
| Structured questions | Answer step by step, skip a question, use free text, and retain sending/success/failure feedback. | Available |
| Model selection | Read the host model catalog and preserve selection state per session using the compatible rc.1 contract. | Available |
| Tool details on demand | Keep tool cards collapsed; fetch only the selected parameters, result, output, or diff page. | Available |
| Encrypted local cache | Cache conversation history, first-screen previews, drafts, and bounded tool-detail pages without inserting secrets into logs. | Available |
| Incremental synchronization | Listen for new host events globally, recover confirmed sequence gaps, deduplicate events, and avoid eager cold-history loading. | Available |
| Background updates | Continue permitted synchronization and notifications for active, non-archived work while respecting the app's background setting. | Available |
| Notifications | Separate historical catch-up from live notifications, redact lock-screen content, and open the owning host/session. | Available |
| SSH terminals | Run multiple real PTY sessions across multiple hosts with stable host and terminal identity. | Available |
| Attachments and transfers | Keep draft and historical attachments separate and support resumable, verified transfers where the host capability is available. | Available |
| Offline behavior | Read cached conversation and tool-detail pages; report unavailable uncached content instead of showing an empty success state. | Available |

## Connection architecture

```text
DSH T-remote (Android)
       |
       +---- embedded userspace Tailnet ----+
       |                                     |
       +---- direct network route -----------+--> SSH host verification
                                                   |
                                                   +--> real SSH terminal
                                                   |
                                                   +--> loopback forward
                                                        127.0.0.1:<dshPort>
                                                               |
                                                               v
                                                        DSH 0.1.2-rc.1
```

The app is an API client. It contains no WebView, iframe, remote DSH page, or Web-mode switch. If a configured DSH endpoint is absent, the client may run only the fixed `dsh web-background --host 127.0.0.1 --port <validated-port>` bootstrap command over the authenticated host connection.

## Current release

| Item | Value |
| --- | --- |
| Release | `v0.1.2-preview` |
| Compatible DSH runtime | `0.1.2-rc.1` |
| Minimum Android | Android 8 / API 26 |
| APK version | `1.10.7-121-publication-oss` |
| APK package | `com.dsh.t.remote.debug` |
| Signing | Standard Android debug certificate, APK Signature Scheme v2 |
| Native ABIs | `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64` |
| License | Apache-2.0 with retained ConnectBot and third-party notices |

The preview APK is intended for sideloaded testing. Production signing material is external and is not part of this repository.

## Next release work

The next published work focuses on DSH 0.1.5 compatibility:

- adapt session events, history, interactions, approvals, questions, model selection, and host capability discovery to confirmed 0.1.5 interfaces;
- update the embedded compatibility packages after the matching remote-host release is validated;
- retain the current native interface, encrypted-cache behavior, host isolation, and tool-detail-on-demand boundary;
- publish a new tested APK, third-party license archive, source provenance, and SHA-256 checksums.

The current app does not support DSH 0.1.5. No additional product features or release date are announced.

## Quick start

### Requirements

- Android 8 or later
- a target Windows or Linux computer with OpenSSH Server
- DSH `0.1.2-rc.1` installed and authenticated on each target computer
- a verified SSH host fingerprint and public-key login
- Tailscale on the target computers when using the embedded Tailnet route

### Install and connect

1. Download the APK and `.sha256` sidecar from the current Release.
2. Verify the APK checksum before sideloading it.
3. Start the embedded Tailnet or choose an existing direct SSH route.
4. Generate an Ed25519 key in the app and install only its public key on each target host.
5. Add the host with its SSH route and DSH loopback port.
6. Open a terminal first and confirm the expected host identity.
7. Connect DSH, choose that host on the Sessions screen, and open a project.

The full Windows and Ubuntu walkthrough is in [docs/host-setup.zh.md](docs/host-setup.zh.md).

## Build and test

The repository includes the Gradle Wrapper and pinned Go bridge dependencies. See [docs/development.md](docs/development.md) for the Android SDK, JDK, Go, gomobile, and signing setup.

```powershell
.\gradlew.bat :app:assembleOssDebug
```

Release signing is supplied through external Gradle properties. Keystores, passwords, `local.properties`, APKs, logs, and machine-specific paths must stay outside Git history.

Important source areas:

| Path | Purpose |
| --- | --- |
| `app/src/main` | Android app, Compose UI, persistence, synchronization, DSH client, and terminal integration. |
| `tailscale-bridge` | Pinned Go/tsnet bridge and encrypted state store. |
| `tools/prepare-plugin-assets.ps1` | Verifies the pinned compatibility archive before placing it in the generated Android resource location. |
| `docs` | Architecture, setup, security, development, and third-party licenses. |
| `tools` | Build and host-setup helpers using example-only defaults. |

## Security and privacy

- DSH remains bound to the target host's loopback address.
- SSH host keys must be independently verified; a changed fingerprint is a hard failure.
- Private keys are protected by Android Keystore and are not exported by the documented flow.
- Cached DSH data and embedded Tailnet state use encrypted local storage.
- Public issues must not contain credentials, authorization URLs, real IP addresses, hostnames, device serial numbers, private logs, signing material, or conversation content.

Use [GitHub Issues](https://github.com/catcatchcatast/dsh-t-remote-android/issues) for ordinary support. Send private logs and security reports to `catcatchcatast@gmail.com`; see [SECURITY.md](SECURITY.md), [SUPPORT.md](SUPPORT.md), and [docs/security.md](docs/security.md).

## Contribution, release, and license

Contribution rules are in [CONTRIBUTING.md](CONTRIBUTING.md). APKs and license archives are published in [GitHub Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases) with SHA-256 checksums; see [RELEASES.md](RELEASES.md).

Project-owned code is Apache-2.0. ConnectBot and other third-party components retain their original copyright and license terms; see [LICENSE](LICENSE), [NOTICE](NOTICE), and [third-party licenses](docs/third-party-licenses.md).

Search terms: DeepSeek Harness, DSH, Android client, mobile client, remote hosts, remote plugin, multi-host, SSH, Tailscale; DSH 安卓客户端, DSH 手机端, 多主机客户端.