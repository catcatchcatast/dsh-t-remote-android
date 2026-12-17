<p align="center">
  <img src="docs/images/banner.jpg" alt="DSH T-remote Android — 内置 Tailscale 的 DeepSeek Harness 多机移动客户端" width="100%">
</p>

<h1 align="center">DSH T-remote Android</h1>

<p align="center">
  内置 Tailscale（<code>tsnet</code>）多主机聚合能力的原生 Android 客户端，让你在手机上随时操控多台电脑上的 <a href="https://github.com/deepseek-ai/deepseek-harness">DeepSeek Harness</a>。
</p>

<p align="center">
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/catcatchcatast/dsh-t-remote-android?style=flat-square"></a>
  <a href="https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest/download/app-release.apk"><img alt="直接下载 APK" src="https://img.shields.io/badge/APK-%E7%9B%B4%E6%8E%A5%E4%B8%8B%E8%BD%BD-2EA44F?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <a href="LICENSE"><img alt="MIT" src="https://img.shields.io/badge/license-MIT-blue?style=flat-square"></a>
</p>

<p align="center">
  <a href="README.md">English</a> ·
  <b>简体中文</b>
</p>

**DSH T-remote Android** 基于上游开源项目 [sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile) 深度定制，面向多机 Tailscale（`dsh-remote-hosts`）日常远程开发场景持续维护。

## 相比上游的核心增强

- **内置 Tailscale（`tsnet`）零系统 VPN 多机聚合（`PeerMesh`）**
  - 应用内直接运行用户态 Tailscale，**无需占用系统 VPN 槽位**，可与其他代理/VPN 共存。
  - 在同一侧边栏聚合多台电脑（Windows / Linux）会话，支持按主机筛选、按最近会话活跃度对项目排序，并针对大体积主机（1500+ 条会话）优化了流式拉取与超时重试。
- **对话内直接显示工作区图片与 Windows 路径预览**
  - 段落、列表、引用块、表格中的本地 Markdown 图片（`![alt](D:/.../pic.png)`、`![alt](file:///...)`）直接在对话中高清显示，支持点击全屏双指缩放与重连自动补拉。
  - 普通链接 `[文件名](file:///D:/...)` 保留为可点击文件胶囊，完整兼容 Windows 盘符路径、中文与空格、`#L...` 行号锚点及 2 MB+ 大图工作区预览。
- **DSH 0.3.0 协议与 A2UI 0.5.18 流式卡片**
  - 完整适配 DSH 0.3.0 接口与即时发送/压缩状态反馈，内置 `dsh-genui-a2ui@0.5.18` 流式交互卡片（表单、图表、Mermaid、审批与提问）。
- **低耗电后台保活与实时通知**
  - 优化弱网与切后台恢复体验，消除无操作必要的干扰弹窗；审批、提问、回合完成实时推送通知。
- **独立仓库应用内自更新**
  - 应用内更新（`设置 -> 关于`）直接检查 [`catcatchcatast/dsh-t-remote-android`](https://github.com/catcatchcatast/dsh-t-remote-android/releases) 发布版本，自动校验 `SHA256SUMS.txt` 与签名一致性后调用系统安装器升级。

## 快速开始

### 1. 下载与安装

- 前往 [Releases 页面](https://github.com/catcatchcatast/dsh-t-remote-android/releases/latest) 直接下载 `app-release.apk`（需 Android 8.0+，64 位设备）。
- 从 `v0.25.0` 起使用固定永久 Release 签名证书，后续版本均支持应用内直接覆盖升级，不丢失本地配对数据。

### 2. 配对多台电脑

1. 打开应用，启动**内置 Tailscale** 并完成一次账号登录。
2. 在各台运行 DeepSeek Harness（`dsh-remote-hosts` 58942 网关）的电脑上展示配对二维码，在手机端扫码添加。
3. 点击**连接全部电脑**即可在一个界面统一查看和操作所有在线主机。

原上游支持的局域网直连、反向代理及本机内置 harness 模式同样保留可用。

## 界面预览

| 连接 | 对话 | 轨迹 | 详情 |
|:--:|:--:|:--:|:--:|
| <img src="docs/images/home.png" width="200" alt="连接界面"> | <img src="docs/images/chat.png" width="200" alt="对话界面"> | <img src="docs/images/trajectory.png" width="200" alt="轨迹标签页"> | <img src="docs/images/session-info.png" width="200" alt="会话详情"> |

| 子代理 | 终端 | 会话 | 预览 |
|:--:|:--:|:--:|:--:|
| <img src="docs/images/subagent.png" width="200" alt="子代理记录"> | <img src="docs/images/terminal.png" width="200" alt="远程终端"> | <img src="docs/images/sessions.png" width="200" alt="会话抽屉"> | <img src="docs/images/preview.png" width="200" alt="文件预览"> |

## 从源码构建

```sh
# 运行单元测试
./gradlew :core:jvmTest :sharedUi:testDebugUnitTest :app:testDebugUnitTest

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

### 目录结构

| 路径 | 说明 |
|---|---|
| `app/` | Android 主工程、内置 `tsnet` Tailscale 管理、工作区预览、应用内自更新与通知 |
| `core/` | 纯 Kotlin 协议客户端、`PeerMesh` 多主机聚合、流复用与事件折叠 |
| `sharedUi/` | Compose 跨端 UI、Markdown 渲染、会话抽屉、A2UI 与输入栏 |
| `conformance/` | 对接真实 DeepSeek Harness 的协议一致性测试 |
| `mock-harness/` | 自动化测试用模拟 harness 服务 |

## 致谢与协议

- 上游项目：[sorsama/deepseek-harness-mobile](https://github.com/sorsama/deepseek-harness-mobile)
- 开源协议：[MIT](LICENSE)（第三方组件声明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）
