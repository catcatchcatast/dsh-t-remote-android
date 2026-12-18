<p align="center">
  <img src="docs/images/banner.png" alt="DSH T-remote Android — 内置 Tailscale 的多主机 DeepSeek Harness 移动客户端" width="100%">
</p>

<h1 align="center">DSH T-remote Android</h1>

<p align="center">
  内置用户态 Tailscale（<code>tsnet</code>）的原生 Android 客户端，在手机上通过单一界面同时连接并操控多台电脑上的 <a href="https://github.com/deepseek-ai/deepseek-harness">DeepSeek Harness</a>。
</p>

<p align="center">
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest"><img alt="最新版本" src="https://img.shields.io/github/v/release/catcatchcatast/dsh-t-remote-android?style=flat-square&color=D95D39"></a>
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk"><img alt="直接下载 APK" src="https://img.shields.io/badge/APK-%E7%9B%B4%E6%8E%A5%E4%B8%8B%E8%BD%BD-2A9D8F?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B%20(64--bit)-3DDC84?style=flat-square">
  <a href="LICENSE"><img alt="MIT License" src="https://img.shields.io/badge/license-MIT-4A5568?style=flat-square"></a>
</p>

<p align="center">
  <b>简体中文</b> · <a href="README.en.md">English</a>
</p>

---

## 项目简介

**DSH T-remote Android** 基于上游开源项目 [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile) 深度定制，面向**多电脑跨网远程开发**场景持续演进：无需占用手机系统 VPN 槽位，即可将多台电脑上的 DeepSeek Harness 聚合到同一个对话与工作区视图中。

```mermaid
flowchart LR
    Phone["Android 手机<br/>内置 tsnet + PeerMesh"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostA["主机 A<br/>dsh-remote-hosts"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostB["主机 B<br/>dsh-remote-hosts"]
    Phone -- "Tailnet HTTPS / Mux :58942" --> HostN["主机 N<br/>dsh-remote-hosts"]
```

---

## 核心特性

### 1. 内置 Tailscale（`tsnet`）多主机聚合
- **零系统 VPN 冲突**：在应用进程内直接运行用户态 Tailscale（SOCKS5 回环代理），不申请 Android VPN 权限，可与手机其他代理/VPN 应用和平共存。
- **多机统一侧栏（`PeerMesh`）**：同时连接多台配对电脑，支持按全部/单主机标签切换、按项目最近活跃会话自动排序，并针对大体积主机（1500+ 会话）优化单趟流式解析、超时容错与按需刷新。

### 2. 对话内嵌图片直显与完整工作区预览
- **直接看图，无需点开**：段落、列表、引用块、表格与标题中的本地工作区图片（`![alt](D:/.../img.png)`、`![alt](file:///...)`）直接在对话内加载渲染，支持全屏双指缩放与重连自动补拉。
- **保留普通文件蓝链**：`[文件](file:///D:/...)` 保持为可点击文件胶囊，完整兼容 Windows 盘符路径、中文与空格、`%3A` 编码、`#L...` 行号锚点与 `<...>` 路径，点击直接打开工作区预览（支持 2 MB+ 高清大图、代码、PDF、CSV、Markdown）。

### 3. DSH 0.3.0 协议与 A2UI 0.5.18 流式卡片
- 完整适配 DSH 0.3.0 远端接口与即时发送/上下文压缩状态反馈，避免点击发送后界面“无反应”。
- 内置 `dsh-genui-a2ui@0.5.18` 流式渲染内核，在手机端原生呈现交互式审批表单、Diff 确认、ECharts 图表与 Mermaid 流程图。

### 4. 低耗电后台保活与静默抗抖动
- 区分“简短状态提示”与“需要用户干预的报错”，切后台与网络波动自动静默恢复，不频繁弹出打扰性报错或指导弹窗。
- 后台维持最低限度保活，审批请求、提问互动与回合完成实时推送通知。

### 5. 独立仓库应用内自更新
- `设置 -> 关于` 直接检测本仓库 [`catcatchcatast/dsh-t-remote-android`](https://github.com/catcatchcatast/dsh-t-remote-android/releases) 的最新 Release。
- 自动校验 `SHA256SUMS.txt` 与签名证书一致性，并移交 Android 系统安装器一键覆盖升级。

---

## 界面预览

| 多主机与内置 Tailscale | 多机聚合侧边栏 | 对话内嵌图片与文件链接 |
| :---: | :---: | :---: |
| <img src="docs/images/01-connect-tailnet.png" width="240" alt="内置 Tailscale 与多台已配对电脑"> | <img src="docs/images/02-multihost-drawer.png" width="240" alt="多机聚合侧边栏"> | <img src="docs/images/03-inline-images.png" width="240" alt="对话内直接渲染工作区图片与文件链接"> |
| 零系统 VPN 启动内置 Tailscale，一键连接全部电脑 | `3/3 在线`，按主机筛选与按项目最新活跃排序 | 工作区图片直接内嵌显示，普通文件保留可点击胶囊 |

| 工作区图片预览 | A2UI 0.5.18 图表与流程图 | A2UI 0.5.18 交互审批卡片 |
| :---: | :---: | :---: |
| <img src="docs/images/04-workspace-preview.png" width="240" alt="工作区图片文件预览"> | <img src="docs/images/05-a2ui-charts.png" width="240" alt="A2UI 图表与 Mermaid 流程图"> | <img src="docs/images/06-a2ui-ask.png" width="240" alt="A2UI 部署变更确认卡片"> |
| 点击文件链接直接打开原图预览、尺寸信息与保存操作 | 流式渲染统计指标、ECharts 折线与 Mermaid | 手机端直接审阅 Diff、勾选策略并确认继续 |

---

## 快速开始

### 1. 下载安装

- 直接下载最新签名版 APK：[**app-release.apk**](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk)（或前往 [Releases 页面](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest) 查看更新日志与 `SHA256SUMS.txt`）。
- 系统要求：**Android 8.0+（64 位）**。
- 自 `v0.25.0` 起使用固定永久 Release 签名证书，后续版本均可在应用内直接覆盖升级，完整保留本地配对信息。

### 2. 配对电脑

1. 在手机端打开应用，启动**内置 Tailscale** 并完成一次登录授权。
2. 在电脑端确保 DeepSeek Harness（含 `dsh-remote-hosts` 58942 标准网关）正常运行，扫码添加各台电脑。
3. 点击**连接全部电脑**，即可在侧栏统一切换所有在线主机与会话。

> **网络提示**：若电脑端同时运行带 TUN 模式的代理软件（如 FlClash / Clash Verge），请在代理的全局 TUN `route-exclude-address` 中排除 Tailscale 网段（`100.64.0.0/10`、`fd7a:115c:a1e0::/48`）、局域网私网段及自建 DERP/中继服务器 IP，避免 Tailscale 流量绕行 TUN 导致高延迟或切网掉线。

---

## 从源码构建

```bash
# 运行核心与 UI 单元测试
./gradlew :core:jvmTest :sharedUi:testDebugUnitTest
./gradlew :app:testDebugUnitTest --tests "com.labteto.dshmobile.update.*"

# 构建 Debug APK（包名：com.labteto.dshmobile.debug）
./gradlew :app:assembleDebug

# 构建正式签名 Release APK（包名：com.labteto.dshmobile）
DSH_VERSION_NAME=0.25.2 \
DSH_KEYSTORE=/path/to/release.keystore \
DSH_KEYSTORE_PASSWORD=... \
DSH_KEY_ALIAS=... \
DSH_KEY_PASSWORD=... \
./gradlew :app:assembleRelease
```

### 仓库结构

| 模块 | 说明 |
| --- | --- |
| `app/` | Android 应用入口、内置 `tsnet` Tailscale 管理、工作区预览、应用内更新与后台通知 |
| `core/` | 纯 Kotlin 协议客户端、`PeerMesh` 多主机聚合、多路复用流、Markdown 与事件折叠 |
| `sharedUi/` | Compose Multiplatform 界面、侧边栏抽屉、A2UI 卡片、Markdown 与输入栏组件 |
| `conformance/` | 面向真实 DeepSeek Harness 的协议一致性测试 |
| `mock-harness/` | 自动化测试用模拟 Harness 服务 |
| `docs/` | 架构、协议、安全、兼容性文档与 README 展示图 |

---

## 致谢与协议

- 上游项目：[sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile)
- 开源许可：[MIT License](LICENSE)（第三方组件声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）
