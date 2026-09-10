# DSH T-remote：本机与 Ubuntu 双主机配置手册

> 适用版本：Android 原生版 DSH T-remote（无 WebView、无远端网页嵌套）
> 本文为通用配置说明，不包含私人实机记录或截图。主机昵称、密钥注释和端口均为示例，实际值请从自己的环境确认。

## 1. 最终效果

手机只运行一套原生界面，同时连接两台独立电脑：

```text
DSH T-remote Android
├── Tailnet → Windows Laptop → SSH → 127.0.0.1:3080
└── Tailnet → Remote Linux    → SSH → 127.0.0.1:3080
```

- 两台电脑使用各自的 DSH、Codex 登录、工作区、会话和插件执行图。
- 手机浏览器不加载远端 DSH 页面。
- 项目、会话、历史、发送、取消、审批和提问通过原生界面操作。
- 终端是目标电脑的真实 SSH 终端。
- 一台电脑离线时，不影响另一台电脑的会话和终端。

## 2. 前置条件

每台被控电脑需要：

1. 已安装并启用系统 OpenSSH Server。
2. 已全局安装 `dsh`，非交互 SSH 登录后也能在 `PATH` 中找到它。
3. 已在该电脑完成自己的 Codex 登录。
4. DSH 只监听远端回环地址，不绑定 Tailnet、局域网或公网地址。
5. 手机和电脑处于同一 Tailnet。

以下为示例端口，可按自己的配置调整：

| 主机 | SSH | DSH 回环端口 |
|---|---:|---:|
| Windows Laptop | 22 | 3080 |
| Remote Linux | 22 | 3080 |

> Tailnet IP、SSH 用户名和稳定节点 ID 请从自己的 Tailscale 节点列表读取，不要照抄他人的值。

## 3. 安装调试 APK

先按 [构建说明](development.md) 配置 `ANDROID_SDK_ROOT`，再在仓库根目录执行：

```powershell
.\gradlew.bat :app:assembleOssDebug
& (Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe') -s '<your-device-serial>' install -r `
  .\app\build\outputs\apk\oss\debug\app-oss-debug.apk
```

本项目设备操作必须显式指定授权序列号，不要让脚本自动选择 ADB 列表中的其他手机或模拟器。

## 4. 启动内置 Tailnet

打开 **设置 → 设置内置 Tailnet**：

1. 阅读隐私说明。
2. 点击“启动 Tailnet”。
3. 首次使用会打开系统浏览器完成 Tailscale 登录；这是网络登录流程，不是打开远端 DSH 网页。
4. 返回 App，确认状态为 `Running`，并能看到目标电脑节点。

内置 tsnet（Tailscale 用户态网络）不申请 Android `VpnService`，不会接管其他 App 的流量。手机现有的其他 VPN/代理可以继续存在，但网络切换后需要等待节点状态恢复。

## 5. 准备手机 SSH 密钥

打开 **设置 → 高级 SSH 主机管理 → 右上角菜单 → 管理公钥 → 生成密钥**：

1. 类型选择 Ed25519。
2. 名称建议使用 `dsh-mobile`。
3. 私钥只保存在 Android Keystore（安卓密钥库）保护的应用数据中。
4. 只复制公钥到目标电脑，绝不要导出或传输私钥。

如使用其他公钥注释，请同时给脚本传入 `-PublicKeyComment`，确保只选中你准备安装的那把公钥。

首次连接时，App 会显示目标电脑的 SHA-256 主机指纹。必须先在电脑端独立核对，确认一致后再点击“确认”。主机指纹变化时应停止连接并排查，不要直接接受。

### 5.1 Windows 管理员账号的特殊处理

Windows OpenSSH 对管理员组账号使用：

```text
C:\ProgramData\ssh\administrators_authorized_keys
```

而不是只读取用户目录的 `.ssh\authorized_keys`。仓库提供了幂等配置脚本；先确保用户公钥文件中恰好有一行以 `dsh-mobile` 结尾，再在仓库根目录执行：

```powershell
$script = (Resolve-Path .\tools\configure-windows-ssh-public-key.ps1).Path
Start-Process powershell.exe -Verb RunAs -Wait -ArgumentList @(
  '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $script
)
```

Windows 会弹出 UAC（用户账户控制）确认。脚本会：

- 将手机公钥写入管理员专用文件；
- 把 ACL（访问控制列表）限制为 `SYSTEM` 和 `Administrators`；
- 输出已安装公钥的 SHA-256 指纹。

若终端反复显示“主机不支持密码或键盘交互式验证”，先检查这里，而不是重复输入密码。

### 5.2 Ubuntu

将同一公钥追加到目标用户的：

```text
~/.ssh/authorized_keys
```

建议权限：

```bash
chmod 700 ~/.ssh
chmod 600 ~/.ssh/authorized_keys
```

## 6. 添加两台主机

在 Tailnet 节点列表中对目标电脑点击“添加 SSH 主机”，分别填写：

| 字段 | Windows Laptop | Remote Linux |
|---|---|---|
| 昵称 | 自定义本机名称 | `Remote Linux` 或自定义名称 |
| 协议 | `ssh` | `ssh` |
| 用户名 | Windows SSH 用户 | Ubuntu SSH 用户 |
| 主机 | 该节点当前 Tailnet IPv4 | 该节点当前 Tailnet IPv4 |
| SSH 端口 | `22` | `22` |
| 连接路由 | `内置 Tailnet` | `内置 Tailnet` |
| Tailnet 节点 ID | 从节点列表自动带入 | 从节点列表自动带入 |
| DSH 端口 | `3080` | `3080` |

保存后，核对高级主机管理页中的两台目标电脑；以下仅为示例昵称：

- **1**：Windows Laptop。
- **2**：Remote Linux。

## 7. 先验证 SSH，再连接 DSH

### 7.1 验证真实终端

打开 **设置 → 高级 SSH 主机管理**，点击目标主机进入终端，执行：

```text
hostname
```

分别确认 Windows 与 Ubuntu 返回各自预期的主机名。请在本地核对，不要将真实主机名、提示符路径或认证信息放进公开报告。

如果 SSH 终端不能成功，DSH 连接一定不会成功；应先处理 Tailnet、端口、主机指纹或公钥问题。

### 7.2 连接 DSH Runtime

打开底部 **主机** 页，对目标主机点击“连接 DSH”。App 会：

1. 通过 SSH 建立到目标电脑回环地址的隧道；
2. 探测 `host.describe`；
3. 若 DSH 未运行，仅尝试固定命令：

```text
dsh web-background --host 127.0.0.1 --port <该主机配置的 DSH 端口>
```

4. 轮询成功后把该 Host Runtime 标记为在线。

App 不会自动安装、升级或结束未知进程。如果 `dsh` 不在非交互 SSH 的 `PATH` 中，自动启动会失败并显示修复提示。

也可以通过自己已有的服务管理入口维持 DSH 运行。是否使用常驻服务取决于部署方式，不要求复制某台开发机的计划任务。

## 8. 切换主机并浏览项目

进入底部 **会话** 页，点击顶部 Host 选择框：

- **1**：Windows Laptop。
- **2**：Remote Linux。

Host 切换只改变当前浏览的项目树，不会断开另一台电脑的任务或终端。

选中主机后：

- 主机状态应显示“DSH 在线”。
- 项目区域应显示该电脑自己的文件夹。

点击项目文件夹后：

- **1**：当前展开的项目；项目右侧 `+` 用于创建或复用空白会话。
- **2**：该项目的真实会话标题；点击任一标题进入原生对话。

## 9. 发送消息与实时返回

进入会话后，点击输入区：

- **1**：输入当前任务；草稿按 `{hostId, sessionId}` 独立保存。
- **2**：发送按钮；发送后用户消息必须立即出现在时间线中。

发送后：

- **1**：用户消息立即进入时间线，而不是等待完整回复后一起刷新。
- **2**：会话运行期间显示排队/干预和停止入口；助手事件由实时连接持续更新。

验收时分别检查短回复和长回复。记录自己的首条可见事件与回复完成时间，不把某台测试设备的耗时当作所有设备的保证。

长回复期间不是“等待半天后整页刷出”，而是按服务端事件序列逐条合并；最终消息到达后会自动跟随到最新位置。

## 10. 断线重连与增量缓存

手机为每个 `{hostId, sessionId}` 保存已应用的最后一个服务端 `seq`（事件序列号）和加密历史缓存。重新进入会话或 SSH 重连后：

1. 先显示手机中已有的加密缓存；
2. 仅请求 `seq` 之后的新事件；
3. 服务端返回连续事件和当前水位；
4. 手机按服务端顺序合并，不使用手机时间、事件类型或固定“思考在前”规则重排；
5. 若实时流出现序列缺口，先补齐缺失增量，再继续显示后续事件。

冷启动时应先显示可用缓存，再在后台进行增量校准。部署验收需检查缓存损坏、解密失败与重连场景，不能以正常联网的一次打开替代这些检查。

## 11. 部署后验收清单

下表是待验证的行为，不代表当前发布包已完成真机验收。结果与原始证据请保存在自己的私有环境中。

| 项目 | 检查内容 |
|---|---|
| 安装与启动 | 保留应用数据升级后能正常进入原生界面 |
| Tailnet 与 SSH | 节点可见；独立核对主机指纹后完成公钥认证 |
| 终端归属 | 两台电脑分别返回各自预期的主机名 |
| 项目与历史 | 两台电脑的项目、会话和历史均正确，互不串主机 |
| 双主机隔离 | 切换及一台离线时不阻塞另一台 |
| 消息与交互 | 用户消息及时显示；长回复持续更新；取消、审批和提问可用 |
| 顺序与重连 | 按服务端事件序号显示，重连补齐缺口且无重复 |
| 缓存 | 测量本地缓存首屏，检查损坏、解密失败与离线行为 |
| 原生界面 | 无需手动刷新，不通过嵌套远端网页显示会话 |

## 12. 常见问题

### Windows 能看到主机指纹，但认证失败

确认管理员公钥文件和 ACL，而不是只检查用户目录：

```text
C:\ProgramData\ssh\administrators_authorized_keys
```

然后在终端菜单中选择“重新连接”，旧的失败终端不会自动变成已认证连接。

### SSH 能连，DSH 显示离线

依次检查：

1. Host 配置中的 DSH 端口是否正确。
2. 目标电脑是否存在全局 `dsh`。
3. 非交互 SSH 是否能找到 `dsh`。
4. 目标回环端口是否被非 DSH 服务占用。
5. DSH 是否使用 `--host 127.0.0.1 --no-open`。

### Ubuntu 重连不稳定

先在原生终端执行 `hostname` 区分 SSH 问题和 DSH 问题。SSH 正常但 DSH 异常时再检查 Ubuntu 的回环监听与 DSH 服务日志；不要把远端 DSH 改绑到 `0.0.0.0`。

### 手机切换网络后没有立即恢复

等待 Tailnet 状态恢复，再从终端菜单“重新连接”。每次 DSH 重连会产生新的 generation（连接代次），旧连接的迟到事件会被丢弃，避免重复消息。

## 13. 安全边界

- 不向 Tailnet、LAN 或公网暴露 DSH HTTP 端口。
- 不在手机日志中记录 SSH 用户、命令、对话正文、授权 URL、代理凭据或密钥。
- 主机指纹变化必须硬阻断。
- Android 端不自动批准 DSH 工具调用。
- 删除 App 中的 Host 只删除手机配置，不删除远端目录、会话或 DSH 服务。
- 关闭 App 只关闭 SSH、隧道和事件连接，不停止远端 DSH。
