# DSH T-remote

> **DSH 0.1.2 预览版**：兼容 DeepSeek Harness `0.1.2-rc.1`。
> DSH 0.1.5 正在适配，目前尚未支持，也没有发布日期承诺。

DSH T-remote 是面向 Android 8 及以上系统的原生多主机 DSH 客户端和 SSH
终端。项目作为 [ConnectBot](https://github.com/connectbot/connectbot) 的独立
fork 开发，保留其 Apache-2.0 许可的主机、密钥、PTY（伪终端）和前台服务基础。

## 原生 V1

- 应用标识：`com.dsh.t.remote`
- 普通 SSH 与内置用户态 `tsnet` 双路由
- 每台 Host（主机）拥有独立 DSH Runtime（运行时），通过 SSH 回环转发访问
- 原生聚合工作区和会话，支持历史、发送、干预、取消、模型选择、审批和结构化提问
- 多 Host、多 SSH 终端并发
- 不含 WebView、iframe、远端网页或 Web 模式切换

```text
Jetpack Compose -> SSH/Tailnet -> SSH 回环转发
                -> 远端 127.0.0.1:<dshPort> HTTP + WebSocket/SSE API
```

远端服务始终只监听回环。服务不存在时，客户端只允许执行
`dsh web-background --host 127.0.0.1 --port <validated-port>`。关闭 App 只关闭
客户端连接，不停止远端 DSH 服务。

双主机配置和手机操作见 [`docs/host-setup.zh.md`](docs/host-setup.zh.md)。架构、安全和
验收状态分别见 [`docs/architecture.md`](docs/architecture.md)、
[`docs/security.md`](docs/security.md) 与 [`docs/spike-status.md`](docs/spike-status.md)。

## 构建

开发环境见 [`docs/development.md`](docs/development.md)。构建 OSS 调试 APK：

```powershell
.\gradlew.bat :app:assembleOssDebug
```

Android App 位于当前独立仓库；兄弟目录 `dsh-core` 不由本客户端修改。
发布签名通过仓库外的 Gradle 属性提供。APK 和 AAB 文件放在 GitHub Releases，
并按 [`RELEASES.md`](RELEASES.md) 记录 SHA-256，不提交到源码历史。

## 支持、发布与检索

配套远程插件见 [DSH Remote Hosts](https://github.com/catcatchcatast/dsh-remote-hosts)。
普通问题请使用 [Issues](https://github.com/catcatchcatast/dsh-t-remote-android/issues)，
支持与安全报告方式见 [SUPPORT.md](SUPPORT.md) 和 [SECURITY.md](SECURITY.md)。
下载见 [Releases](https://github.com/catcatchcatast/dsh-t-remote-android/releases)。

检索关键词：DeepSeek Harness、DSH、Android client、mobile client、remote hosts、
remote plugin、multi-host、SSH、Tailscale、DSH 安卓客户端、DSH 手机端、多主机客户端。

项目采用 Apache-2.0。ConnectBot 和其他第三方版权继续适用原许可证，见
[LICENSE](LICENSE)、[NOTICE](NOTICE) 与[第三方许可证台账](docs/third-party-licenses.md)。
