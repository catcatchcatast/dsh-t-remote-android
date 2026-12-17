<p align="center">
  <img src="docs/images/banner.jpg" alt="DSH T-remote Android — DeepSeek Harness multi-host mobile client" width="100%">
</p>

<h1 align="center">DSH T-remote Android</h1>

<p align="center">
  A native Android client with built-in Tailscale (<code>tsnet</code>) multi-host aggregation for driving <a href="https://github.com/deepseek-ai/deepseek-harness">DeepSeek Harness</a> instances across your computers from your phone.
</p>

<p align="center">
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/catcatchcatast/dsh-t-remote-android?style=flat-square"></a>
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk"><img alt="Download APK" src="https://img.shields.io/badge/APK-Direct%20Download-2EA44F?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <a href="LICENSE"><img alt="MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square"></a>
</p>

<p align="center">
  <b>English</b> ·
  <a href="README.zh-CN.md">简体中文</a>
</p>

**DSH T-remote Android** is a customized downstream fork of [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile) tailored for multi-host Tailscale (`dsh-remote-hosts`) workflows, real-time notifications, rich inline rendering, and self-hosted GitHub releases.

## Key Enhancements over Upstream

- **Built-in Tailscale (`tsnet`) Multi-Host Mesh (`PeerMesh`)**:
  - Runs an embedded userspace Tailscale stack directly inside the app — **no Android system VPN slot required**, so it coexists cleanly with other VPN/proxy apps.
  - Aggregates sessions across multiple computers (Windows / Linux) in one drawer, with per-host tabs, project grouping ordered by latest session activity, and streaming session-list fan-out hardened for large hosts (1,500+ sessions).
- **Inline Workspace Images & Windows File Links**:
  - Renders local workspace Markdown images (`![alt](D:/.../pic.png)`, `![alt](file:///...)`) directly inside chat paragraphs, lists, blockquotes, and tables with pinch-to-zoom full-screen viewer and automatic retry on reconnect.
  - Preserves regular `[file](file:///D:/...)` links as tappable pills with proper Windows drive normalization, UTF-8 Chinese/space decoding, `#L...` anchor stripping, and full-resolution workspace preview (including 2 MB+ images).
- **DSH 0.3.0 & A2UI 0.5.18 Support**:
  - Updated protocol endpoints, immediate optimistic send/compaction feedback, and bundled `dsh-genui-a2ui@0.5.18` streaming WebView cards (interactive forms, charts, Mermaid diagrams, and approvals).
- **Low-Power Background Keep-Alive & Actionable Notifications**:
  - Smooth network-flap recovery without noisy non-actionable popups, plus timely push notifications for approvals, questions, and turn completion.
- **Self-Hosted In-App Updates**:
  - Built-in updater (`Settings -> About`) checks releases directly from [`catcatchcatast/dsh-t-remote-android`](https://github.com/catcatchcatast/dsh-t-remote-android/releases), verifies `SHA256SUMS.txt` and signing certificate continuity, and hands the APK to Android's installer.

## Quick Start

### 1. Download & Install

- Download the latest signed APK directly from [Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest) (`app-release.apk`).
- Requires **Android 8.0 (API 26)** or newer (64-bit).
- All official releases from `v0.25.0` onward share the same permanent release signing key and support seamless in-place upgrades.

### 2. Connect to Your Hosts

1. Open the app, start **Built-in Tailscale**, and sign in to your tailnet once.
2. Pair each computer running DeepSeek Harness (`dsh-remote-hosts` standard gateway on port `58942`) by scanning its pairing QR code.
3. Tap **Connect all computers** to aggregate all online hosts into a single session drawer.

Local Wi-Fi (`dsh web --host <ip>`), reverse proxy, and on-device built-in harness modes from upstream remain supported as well.

## Screenshots

| Connect | Chat | Trajectory | Details |
|:--:|:--:|:--:|:--:|
| <img src="docs/images/home.png" width="200" alt="Connect screen"> | <img src="docs/images/chat.png" width="200" alt="Chat view"> | <img src="docs/images/trajectory.png" width="200" alt="Trajectory view"> | <img src="docs/images/session-info.png" width="200" alt="Session details"> |

| Subagents | Terminal | Sessions | Preview |
|:--:|:--:|:--:|:--:|
| <img src="docs/images/subagent.png" width="200" alt="Subagent transcript"> | <img src="docs/images/terminal.png" width="200" alt="Remote terminal"> | <img src="docs/images/sessions.png" width="200" alt="Sessions drawer"> | <img src="docs/images/preview.png" width="200" alt="File preview"> |

## Building from Source

```sh
# Run unit tests
./gradlew :core:jvmTest :sharedUi:testDebugUnitTest :app:testDebugUnitTest

# Build debug APK (packageId: com.labteto.dshmobile.debug)
./gradlew :app:assembleDebug

# Build signed release APK (packageId: com.labteto.dshmobile)
DSH_VERSION_NAME=0.25.2 \
DSH_KEYSTORE=/path/to/release.keystore \
DSH_KEYSTORE_PASSWORD=... \
DSH_KEY_ALIAS=... \
DSH_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

### Repository Structure

| Path | Contents |
|---|---|
| `app/` | Android app, built-in `tsnet` Tailscale manager, workspace preview, in-app updater, notifications |
| `core/` | Pure Kotlin protocol client, `PeerMesh` multi-host fan-out, stream mux, event fold |
| `sharedUi/` | Compose Multiplatform UI, Markdown renderer, session drawer, A2UI & composer components |
| `conformance/` | Protocol conformance tests against a live DeepSeek Harness |
| `mock-harness/` | Fake harness server for automated tests |

## Upstream & License

- Upstream project: [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile)
- License: [MIT](LICENSE) (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for bundled third-party notices)
