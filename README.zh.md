# DSH T-remote

[English](README.md)

> **当前版本：DSH 0.1.2 预览版**
>
> 兼容 DeepSeek Harness `0.1.2-rc.1`。DSH 0.1.5 正在适配，目前尚未支持，也没有发布日期承诺。

DSH T-remote 是面向 Android 8 及以上系统的原生多主机 DeepSeek Harness（DSH）客户端。它在一个 App 中提供 DSH 会话、SSH 终端和内置用户态 Tailscale 连接。每台电脑继续使用自己的 DSH Runtime（运行时）、账号、工作区、会话和任务。

[下载预览 APK](https://github.com/catcatchcatast/dsh-t-remote-android/releases/tag/v0.1.2-preview) · [主机配置](docs/host-setup.zh.md) · [架构说明](docs/architecture.md) · [远程插件](https://github.com/catcatchcatast/dsh-remote-hosts)

公开 APK 是用于测试的 OSS Debug（开源调试）预览包，实际包名为 `com.dsh.t.remote.debug`，通过应用商店以外的方式安装。

## 项目优点

- **原生 Android 界面。** 会话、项目导航、审批、提问、模型选择、通知和终端由 Jetpack Compose 在手机本地渲染，不加载远端网页。
- **多台主机独立。** Windows 与 Linux 电脑分别保存连接状态、项目、会话、草稿、缓存和终端归属。
- **私有网络链路。** App 可通过内置用户态 `tsnet` 或普通 SSH 路由访问主机，DSH 仍只监听电脑回环地址。
- **缓存会话快速可读。** 先显示加密保存的真实正文预览，再按服务端顺序补齐近期历史和网络增量。
- **降低默认传输量。** 工具卡片默认加载安全摘要，完整参数、输出和差异只在用户展开详情时获取。
- **远端任务不中断。** 关闭 App 或手机断线不会停止主机上正在执行的任务；重连后从已持久化事件序号继续同步。
- **故障隔离。** 单台主机离线、单个会话失败或某页工具详情失败，不会使其他主机和会话失效。
- **集成真实 SSH 终端。** 会话与终端共用明确的主机身份和路由，不会混淆不同电脑的终端归属。

## 功能列表

| 功能 | 用户可以做什么 | 0.1.2 预览版 |
| --- | --- | --- |
| 主机管理 | 添加、编辑、连接、断开和区分多台 SSH/DSH 主机。 | 已提供 |
| 内置 Tailnet | 登录用户态 Tailscale 节点，不申请 Android `VpnService`，也不接管其他 App 流量。 | 已提供 |
| SSH 认证 | 生成 Ed25519 密钥、使用 Android Keystore（安卓密钥库）保护、确认主机指纹并按主机认证。 | 已提供 |
| 工作区与会话浏览 | 浏览各主机项目和会话，按项目/时间分组，搜索、重命名、分支、归档和新建会话。 | 已提供 |
| 原生会话时间线 | 显示用户/助手正文、思考、Markdown、工具摘要、Goal/Todo 和子代理归属。 | 已提供 |
| 发送与干预 | 发送、排队、干预、编辑或删除排队消息，并中断当前运行。 | 已提供 |
| 审批 | 自动显示作出决定所需的上下文，并保持跨客户端批准/拒绝状态一致。 | 已提供 |
| 结构化提问 | 逐题回答、跳过、使用自由文本，并保留发送中、成功和失败反馈。 | 已提供 |
| 模型选择 | 读取主机模型目录，通过兼容 rc.1 接口保存每个会话的选择状态。 | 已提供 |
| 工具详情按需加载 | 工具卡片默认折叠，只请求用户选择的参数、结果、输出或差异页。 | 已提供 |
| 加密本地缓存 | 缓存会话历史、首屏预览、草稿和有界工具详情页，不把秘密写入日志。 | 已提供 |
| 增量同步 | 全局监听主机新事件，补齐已确认的序列缺口，去重，并避免主动加载全部冷历史。 | 已提供 |
| 后台更新 | 在系统和应用设置允许时，为活动的非归档任务继续同步和通知。 | 已提供 |
| 通知 | 区分历史补齐和实时通知，锁屏脱敏，并跳转到正确主机和会话。 | 已提供 |
| SSH 终端 | 在多台主机上运行多个真实 PTY（伪终端）会话，并保持稳定归属。 | 已提供 |
| 附件与传输 | 隔离草稿/历史附件，并在主机能力支持时执行可续传、可校验的传输。 | 已提供 |
| 离线行为 | 读取已缓存的会话和工具详情页；未缓存内容明确提示不可用，不用空结果冒充成功。 | 已提供 |

## 连接架构

```text
DSH T-remote（Android）
       |
       +---- 内置用户态 Tailnet --------+
       |                                |
       +---- 普通网络路由 ---------------+--> SSH 主机身份校验
                                              |
                                              +--> 真实 SSH 终端
                                              |
                                              +--> 回环转发
                                                   127.0.0.1:<dshPort>
                                                          |
                                                          v
                                                   DSH 0.1.2-rc.1
```

App 是原生 API 客户端，不包含 WebView、iframe、远端 DSH 页面或 Web 模式切换。配置的 DSH 地址不存在时，客户端只允许通过已认证连接执行固定的 `dsh web-background --host 127.0.0.1 --port <validated-port>` 引导命令。

## 当前发布状态

| 项目 | 内容 |
| --- | --- |
| Release | `v0.1.2-preview` |
| 兼容 DSH Runtime | `0.1.2-rc.1` |
| 最低 Android | Android 8 / API 26 |
| APK 版本 | `1.10.7-121-publication-oss` |
| APK 包名 | `com.dsh.t.remote.debug` |
| 签名 | Android 标准调试证书、APK Signature Scheme v2 |
| 原生 ABI | `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64` |
| 许可证 | Apache-2.0，并保留 ConnectBot 与第三方声明 |

当前 APK 用于侧载测试。正式发布签名由仓库外配置提供，不进入公开仓库。

## 即将适配与计划发布

下一阶段公开版本聚焦 DSH 0.1.5 兼容：

- 根据确认后的 0.1.5 接口适配会话事件、历史、交互、审批、提问、模型选择和主机能力发现；
- 在配套远程插件通过验证后更新 App 内嵌兼容包；
- 保持当前原生界面、加密缓存、主机隔离和工具详情按需加载边界；
- 发布新的已测试 APK、第三方许可证归档、源码来源和 SHA-256。

当前 App 尚不支持 DSH 0.1.5。除上述兼容适配外，暂未公布其他新增功能或发布日期。

## 快速开始

### 前置条件

- Android 8 或更高版本
- 安装 OpenSSH Server 的 Windows 或 Linux 目标电脑
- 每台电脑安装并完成登录的 DSH `0.1.2-rc.1`
- 已独立核对的 SSH 主机指纹和公钥登录
- 使用内置 Tailnet 路由时，目标电脑需加入同一 Tailscale 网络

### 安装并连接

1. 从当前 Release 下载 APK 和 `.sha256` 文件。
2. 侧载前核对 APK 哈希。
3. 启动内置 Tailnet，或选择已有的普通 SSH 路由。
4. 在 App 中生成 Ed25519 密钥，只把公钥安装到目标电脑。
5. 添加主机，填写 SSH 路由和 DSH 回环端口。
6. 先打开终端，确认连接到预期主机。
7. 连接 DSH，在“会话”页选择该主机并打开项目。

Windows 与 Ubuntu 的完整配置流程见 [docs/host-setup.zh.md](docs/host-setup.zh.md)。

## 构建与测试

仓库包含 Gradle Wrapper 和已锁定的 Go bridge（桥接层）依赖。Android SDK、JDK、Go、gomobile 和签名配置见 [docs/development.md](docs/development.md)。

```powershell
.\gradlew.bat :app:assembleOssDebug
```

发布签名通过仓库外 Gradle 属性提供。Keystore、密码、`local.properties`、APK、日志和机器专属路径不得进入 Git 历史。

| 路径 | 职责 |
| --- | --- |
| `app/src/main` | Android App、Compose UI、持久化、同步、DSH 客户端和终端集成。 |
| `tailscale-bridge` | 固定版本的 Go/tsnet 桥接层与加密状态存储。 |
| `tools/prepare-plugin-assets.ps1` | 校验固定版本的兼容包，再写入构建时生成的 Android 资源位置。 |
| `docs` | 架构、配置、安全、开发和第三方许可证。 |
| `tools` | 使用示例默认值的构建与主机配置辅助工具。 |

## 安全与隐私

- DSH 保持监听目标主机的回环地址。
- 必须独立核对 SSH 主机密钥；指纹变化时直接失败。
- 私钥由 Android Keystore 保护，文档流程不会导出私钥。
- DSH 缓存和内置 Tailnet 状态使用加密本地存储。
- 公开 Issue 不得包含凭据、授权 URL、真实 IP、主机名、设备序列号、私人日志、签名材料或会话正文。

普通问题使用 [GitHub Issues](https://github.com/catcatchcatast/dsh-t-remote-android/issues)。私人日志与安全报告发送至 `catcatchcatast@gmail.com`；详见 [SECURITY.md](SECURITY.md)、[SUPPORT.md](SUPPORT.md) 和 [docs/security.md](docs/security.md)。

## 贡献、发布与许可证

贡献规则见 [CONTRIBUTING.md](CONTRIBUTING.md)。APK 与许可证归档放在 [GitHub Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases)，并提供 SHA-256；发布规则见 [RELEASES.md](RELEASES.md)。

项目原创代码采用 Apache-2.0。ConnectBot 与其他第三方组件继续适用各自的版权和许可证；详见 [LICENSE](LICENSE)、[NOTICE](NOTICE) 和[第三方许可证台账](docs/third-party-licenses.md)。

检索关键词：DeepSeek Harness、DSH、Android client、mobile client、remote hosts、remote plugin、multi-host、SSH、Tailscale、DSH 安卓客户端、DSH 手机端、多主机客户端。