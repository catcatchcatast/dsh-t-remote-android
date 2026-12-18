<p align="center">
  <img src="docs/images/banner.png" alt="DSH T-remote Android — Multi-Host Tailnet DeepSeek Harness Mobile Client" width="100%">
</p>

<h1 align="center">DSH T-remote Android</h1>

<p align="center">
  A native Android client with an embedded userspace Tailscale (<code>tsnet</code>) stack for connecting to and controlling multiple <a href="https://github.com/deepseek-ai/deepseek-harness">DeepSeek Harness</a> hosts from a single mobile workspace.
</p>

<p align="center">
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest"><img alt="Latest Release" src="https://img.shields.io/github/v/release/catcatchcatast/dsh-t-remote-android?style=flat-square&color=D95D39"></a>
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk"><img alt="Download APK" src="https://img.shields.io/badge/APK-Direct%20Download-2A9D8F?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B%20(64--bit)-3DDC84?style=flat-square">
  <a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/license-MIT-4A5568?style=flat-square"></a>
</p>

<p align="center">
  <a href="README.md">简体中文</a> · <b>English</b>
</p>

---

## Overview

**DSH T-remote Android** is a customized fork of [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile) built for multi-host Tailnet (`dsh-remote-hosts`) remote development. It aggregates sessions across multiple paired computers into one interface without claiming Android's system VPN slot.

```mermaid
flowchart LR
    Phone["Android Phone<br/>Embedded tsnet + PeerMesh"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostA["Host A<br/>dsh-remote-hosts"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostB["Host B<br/>dsh-remote-hosts"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostN["Host N<br/>dsh-remote-hosts"]
```

---

## Key Features

### 1. Embedded Tailscale (`tsnet`) Multi-Host Aggregation
- **No system VPN conflict**: Runs a userspace Tailscale SOCKS5 loopback proxy directly inside the app — zero Android VPN permission required.
- **Unified multi-host drawer (`PeerMesh`)**: Connects to multiple paired hosts simultaneously, supports per-host tabs and project sorting by most recent session activity, and handles large hosts (1,500+ sessions) with single-pass streaming parsing and transient retries.

### 2. Inline Workspace Images & Windows File Links
- **Inline rendering by default**: Local Markdown images (`![alt](D:/.../img.png)`, `![alt](file:///...)`) inside paragraphs, lists, blockquotes, tables, and headings render directly in chat with pinch-to-zoom full-screen viewer and automatic reconnect retry.
- **Preserved file link pills**: Regular `[file](file:///D:/...)` links remain clickable pills with full Windows drive normalization, UTF-8 / space decoding, `#L...` anchor stripping, and full-resolution workspace preview (including 2 MB+ images, code, PDF, CSV, and Markdown).

### 3. DSH 0.3.0 & A2UI 0.5.18 Streaming Cards
- Compatible with DSH 0.3.0 endpoints with immediate optimistic send and compaction feedback.
- Bundles `dsh-genui-a2ui@0.5.18` streaming WebView cards for interactive approvals, diff reviews, ECharts visualizations, and Mermaid diagrams.

### 4. Low-Power Background Keep-Alive & Quiet Recovery
- Recovers smoothly from backgrounding and network flaps without popping non-actionable error dialogs, while pushing real-time notifications for approvals, questions, and completed turns.

### 5. Self-Hosted In-App Updates
- `Settings -> About` checks [`catcatchcatast/dsh-t-remote-android`](https://github.com/catcatchcatast/dsh-t-remote-android/releases) directly, verifies `SHA256SUMS.txt` and signing certificate continuity, and hands the APK to Android's package installer.

---

## UI Preview

| Multi-Host & Built-in Tailscale | Multi-Host Drawer | Inline Images & File Links |
| :---: | :---: | :---: |
| <img src="docs/images/01-connect-tailnet.png" width="240" alt="Built-in Tailscale and paired hosts"> | <img src="docs/images/02-multihost-drawer.png" width="240" alt="Multi-host session drawer"> | <img src="docs/images/03-inline-images.png" width="240" alt="Inline workspace images and file links in chat"> |
| Built-in Tailscale without system VPN; one-tap connect all | `3/3 online` with host tabs and activity-sorted projects | Workspace images render inline while file links stay clickable pills |

| Workspace Image Preview | A2UI 0.5.18 Charts & Mermaid | A2UI 0.5.18 Approval Card |
| :---: | :---: | :---: |
| <img src="docs/images/04-workspace-preview.png" width="240" alt="Workspace image preview"> | <img src="docs/images/05-a2ui-charts.png" width="240" alt="A2UI charts and Mermaid"> | <img src="docs/images/06-a2ui-ask.png" width="240" alt="A2UI interactive approval card"> |
| Tapping file links opens full-resolution workspace preview | Streaming KPI cards, ECharts plots, and Mermaid graphs | Review diffs and confirm actions directly on mobile |

---

## Quick Start

### 1. Download & Install

- Direct APK download: [**app-release.apk**](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk) (or visit [Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest) for release notes and `SHA256SUMS.txt`).
- Requires **Android 8.0+ (64-bit)**.
- All releases from `v0.25.0` onward share the same permanent signing key and support seamless in-place upgrades.

### 2. Pair Your Computers

1. Start **Built-in Tailscale** inside the app and sign in to your tailnet.
2. Scan the pairing QR code from each computer running DeepSeek Harness (`dsh-remote-hosts` gateway on port `58942`).
3. Tap **Connect all computers** to aggregate all online hosts in one drawer.

> **Networking tip**: If a host runs a TUN-mode proxy (such as FlClash or Clash Verge), add `100.64.0.0/10`, `fd7a:115c:a1e0::/48`, private LAN ranges, and any custom DERP/relay IP to the proxy's global `tun.route-exclude-address` so Tailscale traffic bypasses the TUN adapter.

---

## Building from Source

```bash
# Run unit tests
./gradlew :core:jvmTest :sharedUi:testDebugUnitTest
./gradlew :app:testDebugUnitTest --tests "com.labteto.dshmobile.update.*"

# Assemble debug APK (com.labteto.dshmobile.debug)
./gradlew :app:assembleDebug

# Assemble signed release APK (com.labteto.dshmobile)
DSH_VERSION_NAME=0.25.4 \
DSH_KEYSTORE=/path/to/release.keystore \
DSH_KEYSTORE_PASSWORD=... \
DSH_KEY_ALIAS=... \
DSH_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

### Module Layout

| Module | Description |
| --- | --- |
| `app/` | Android app shell, embedded `tsnet` manager, workspace preview, in-app updater, notifications |
| `core/` | Pure Kotlin wire client, `PeerMesh` multi-host fan-out, stream mux, Markdown & event fold |
| `sharedUi/` | Compose Multiplatform UI, session drawer, A2UI cards, Markdown & composer components |
| `conformance/` | Protocol conformance suite against a live DeepSeek Harness |
| `mock-harness/` | Fake harness server for automated tests |
| `docs/` | Architecture, protocol, security, compatibility docs, and README screenshots |

---

## Credits & License

- Upstream project: [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile)
- License: [MIT License](LICENSE) (see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party notices)
