# DSH T-remote：Android / Jetpack Compose 原生 Markdown 渲染调研

- **核验日期**：2026-08-26（Asia/Shanghai）
- **范围**：仅调研 Android 原生 Jetpack Compose 会话页的 Markdown 渲染；不引入 WebView、iframe 或远端网页。
- **证据方法**：只使用项目官方 GitHub 仓库的 README、发布页、许可证和源码，以及发布者的 Maven POM；不以博客或星标数作为功能结论。
- **当前工程前提**：`dsh-android` 使用 Material 3、Compose，最低 API 为 26。当前 `DshHomeScreen.kt` 的 `RichMessage`/`markdownText` 仅手写处理围栏代码、无序列表和粗体，不能可靠表达完整 Markdown，也没有流式 AST（抽象语法树）状态。

## 一句话结论

**主方案：采用 [`mikepenz/multiplatform-markdown-renderer`](https://github.com/mikepenz/multiplatform-markdown-renderer) 的 Material 3 模块；当前工程固定到与 Kotlin 2.3.21、JDK 17 兼容的 `0.39.0`，运行中消息使用异步 `MarkdownState`（Markdown 状态）合并更新，代码围栏以可选择的等宽原生块显示。待工程升级到 Kotlin 2.4/JDK 21 后，再升级到 `0.44.0` 并评估专用 `StreamingMarkdownState`（流式 Markdown 状态）和语法高亮模块。**

它是本次候选中唯一同时具备下列条件的方案：

1. 真正的 Compose 原生渲染，而不是 `TextView` 包装；
2. 官方 README 明确声明完整 GFM（GitHub Flavored Markdown）表格、任务列表、删除线、自动链接与 GitHub alert；
3. 有受互斥锁保护的 append-only（只追加）流式状态，源码明确保留稳定 AST，只重解析尚不稳定的尾部；
4. 解析在 `Dispatchers.Default` 后台执行，并对高频更新作合并；
5. 可用组件替换方式统一 DSH 的助手消息、子代理摘要和“格式为 Markdown”的工具结果；
6. Apache-2.0，且上游仍活跃；本项目选择 `0.39.0` 是工具链兼容决策，并非误用过期版本。

**不要把 Markdown 渲染器用于真实 SSH PTY（伪终端）页面。**终端输出是 ANSI/VT（终端控制序列）字节流；把它当 Markdown 会破坏反引号、表格字符、颜色、光标和宽字符。只有“终端样式的会话/工具结果”在事件协议明确标记 `format=markdown` 时才使用同一个 Markdown 组件；真实终端继续交给现有终端渲染器。

---

## 1. 必须先锁定的显示语义

“所有会话都支持 Markdown”不能等同于“所有字符串都送进 Markdown 解析器”。建议由会话投影层先产生显式内容格式，而非让 UI 猜测：

| 内容来源 | 推荐格式 | 渲染规则 |
| --- | --- | --- |
| 用户与助手正式消息 | `markdown` | 使用统一 Compose Markdown 组件；用户消息仍可保留右侧气泡。 |
| 子代理最终摘要、已确认的工具结果 | `markdown` 或 `plain` | 只有服务端事件/适配器明确给出 `markdown` 时解析；未知事件保持安全摘要。 |
| 工具过程行（Think、Bash、文件操作等） | `plain` | 紧凑单行，不把命令、路径和诊断误解析成列表或链接。 |
| 工具 stdout/stderr 展开详情 | `code` / `plain` | 等宽、可复制、可横向滚动；不解析 Markdown。 |
| 真实 SSH PTY 与终端历史 | `terminal` | 保留 ANSI/VT 语义，绝不使用 Markdown。 |
| 图片附件 | `attachment` | 继续走 DSH 已授权的本地/SSH 缩略图路径；不要让 Markdown 自动访问任意远程 URL。 |

Termux 的 `TerminalEmulator` 源码明确把自身定位为 xterm/VT100 子集模拟器；这是“终端需要保真而非富文本”的直接反例。[T-1] `termux-app` 本身为 GPLv3-only，因此只能借鉴边界和测试思想，不能复制其代码到本项目。[T-2]

这条边界也能避免当前已修复的消息顺序问题复发：**DSH 的 `hostId + sessionId + generation + messageId + seq`（主机、会话、连接代次、消息、服务端顺序号）先决定事件顺序和增量，再把连续、同一消息的文本传给渲染器。渲染器不能承担排序、补洞或跨会话合并。**

---

## 2. 候选库对比

符号说明：✅ 官方源码/README 明确支持；⚠️ 可实现但需要项目自行完成或有明显边界；❌ 不适合该项；— 不提供 UI 能力。

| 候选 | 原生 Compose / GFM | 表格、任务列表 | 代码块与高亮 | 链接、图片 | 流式增量 | 长会话 / Compose 性能 | API 26 与无障碍 | 许可证、维护状态 | 结论 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| **mikepenz / multiplatform-markdown-renderer** | ✅ Compose AST 组件；README 声明完整 GFM | ✅ 开箱即用 | ✅ 围栏代码；可选 `-code` 模块可加高亮与复制头 | ✅ 组件可替换；可选 Coil 2/3 转换器 | `0.39.0` 支持异步合并更新；较新版另有 `StreamingMarkdownState.append()` | ✅ 解析异步、更新合并；外层仍应由 DSH `LazyColumn` 虚拟化消息行 | ⚠️ 未见官方 API 下限/无障碍认证；本项目 API 26 应实机验证，普通 Compose 语义可接入 | Apache-2.0；本项目锁 `0.39.0`，上游最新 `v0.44.0` | **主方案** |
| **noties / Markwon** | ❌ `TextView` / `Spannable`，不是 Compose；CommonMark 基础 | ✅ 通过插件 | ✅ 有语法高亮插件 | ✅ 图片需配置加载器 | ❌ 未见 append-only AST 流式 API；内容更新会重新设置 `TextView` | ⚠️ 静态短消息可用；`AndroidView` 放在 Compose `LazyColumn` 内会增大复用与重建风险 | ⚠️ 原生 `TextView` 基础可访问，但语义不等同 Compose；API 26 无障碍需测 | Apache-2.0；最新发布 `v4.6.2` 为 2021-02，主干最后提交 2021-03 | 仅作遗留 `TextView` 备选，不选为主方案 |
| **jeziellago / compose-markdown** | ⚠️ API 是 Compose，但底层为 `AndroidView + TextView + Markwon` | ✅ 源码显式装配表格、任务列表插件 | ⚠️ 自定义高亮插件；能力不如主方案的可替换 Compose 代码组件 | ✅ Coil、远程图片和 GIF；需要严格 URL 策略 | ❌ 无流式状态 API | ⚠️ 源码专门重置复用的 `TextView`；仍不是纯 Compose，长列表需压测 | ✅ `minSdk 21`；有文本选择/无障碍参数，但需本项目 TalkBack 验收 | MIT；`0.7.2` 发布 2026-04；README 要求 JitPack | 可作为过渡方案，不适合 DSH 实时会话主路径 |
| **commonmark / commonmark-java** | — 仅解析/渲染到 HTML、Markdown、纯文本的 Java 库 | ✅ 通过独立 GFM 扩展模块 | ❌ 没有 Android/Compose 代码组件或高亮 UI | ❌ 只给 AST，图片与链接 UI 自建 | ❌ 无增量 parser 状态 | ⚠️ 可作为严格 AST/源位置解析层，但会重复造完整 Compose renderer | ⚠️ 官方称 Android 是 best-effort（尽力支持），Java 11+ | BSD-2-Clause；`0.30.0` 发布 2026-08-06；0.x API 仍不承诺稳定 | 不作为 DSH 第一版 UI 依赖；只在需要源位置级解析时评估 |

### 2.1 主方案：mikepenz / multiplatform-markdown-renderer

**事实核验**

- README 表明它由 JetBrains Markdown AST 映射到可覆盖的 `MarkdownComponents`（Markdown 组件），以 Compose Multiplatform UI 渲染；Material 3 需配套 `-m3` 模块。[M-1]
- README 明确列出完整 GFM：表格、任务列表、删除线、自动链接和 GitHub alerts。[M-1]
- `rememberMarkdownState`（记忆 Markdown 状态）在 `Dispatchers.Default` 解析；源码注释说明通过 `snapshotFlow` 与 `conflate`（合并）防止快速输入导致反复解析。[M-2]
- `StreamingMarkdownState` 源码中 `append()` 受 `Mutex`（互斥锁）保护，并使用 JetBrains `StreamingMarkdownFile`；接口注释要求调用方按源顺序追加。该快照同时保留稳定 AST 子节点与不稳定尾部。[M-3]
- `-code` 模块依赖 `dev.snipme:highlights`；发布者 POM 将其声明为 Apache-2.0，但当前 1.1.0 产物为 Java 21 字节码。本轮不接入，待项目工具链升级后再启用语法高亮。[M-4]
- 图片不应照搬“远程图片自动加载”示例：该库提供 Coil 2/3 转换器，DSH 应改接既有受 Host 授权的附件加载器。[M-1]

**版本选择**

当前工程 Kotlin 插件为 `2.3.21`，Gradle 与 Robolectric 单元测试运行在 JDK 17。Maven Central 元数据及发布产物显示：`0.39.0` 依赖 Kotlin stdlib `2.3.0`、class file version 61（Java 17）；`0.40.0+` 已改为 class file version 65（Java 21），而 `0.44.0` 还依赖 Kotlin stdlib `2.4.10`。此外，`0.39.0` 的可选代码高亮模块会传递引入 Java 21 编译的 Highlights 1.1.0。因此本轮只接入 `0.39.0` 的 Material 3 模块，避免让一个 UI 依赖迫使整个 Android 工程跨 JDK/Kotlin 主工具链升级。升级到 Kotlin 2.4/JDK 21 后再评估 `0.44.0`、专用流式状态和语法高亮。[M-5] Material 3 模块会传递引入核心模块：

```kotlin
implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.39.0")
```

**长文与流式正确用法**

1. 外层仍是 DSH 已有的会话 `LazyColumn`：一条 `ConversationItem.AssistantMessage`（助手消息）对应一个 Markdown 组件，绝不能把整个会话拼成一个巨大 Markdown 字符串。
2. 当前 `0.39.0` 为一条运行中消息保留异步 `MarkdownState`，依赖其合并更新与 `retainState=true` 避免解析间空白；流式阶段禁用代码高亮。升级到 Kotlin 2.4/JDK 21 与库 `0.44.0` 后，再按 `hostId/sessionId/messageId/generation` 建立 `StreamingMarkdownState`，且只在服务端 `seq` 连续、属于同一消息的纯增量文本到达后调用 `append(delta)`。
3. 如果服务端给的是累计正文，先验证新正文以前一正文为前缀，只把后缀追加；发生重试、回放、分叉或非前缀修订时，丢弃该消息的流式状态并从完整文本重新建状态，不能把全文再次 `append()`。
4. 最终事件到达后，用服务端最终正文校验并转成普通 `rememberMarkdownState`；这样流式尾部未闭合的围栏代码、链接或表格会用最终 AST 一次性收敛。
5. `Markdown` 组件不负责滚动策略。当前会话已在底部且产生最终回复时，由 DSH 事件层触发一次滚动；用户浏览历史时只显示“回到最新”，不要强制抢焦点。
6. 超长**单条**回答仍可能有较大 AST/布局成本。先用单条 50 KB、200 KB Markdown 与表格/代码混合样本做基准；必要时只对已结束超长消息提供折叠，不要嵌套第二个 `LazyColumn`。

### 2.2 Markwon：成熟但不适合主路径

Markwon 的官方 README 表明它解析 CommonMark 并渲染为 Android 原生 `Spannable`，不经过 HTML，也不需要 WebView；表格、图片、任务列表与语法高亮均可通过其组件实现。[K-1] 这很适合传统 `TextView` 页面，但不是 Compose AST 组件。

风险不在功能少，而在 DSH 的场景：每个流式增量重新设置 `TextView` 内容，会产生整段 Spannable 重建；在消息 `LazyColumn` 中再经 `AndroidView` 包装，滚动、选择、图片与复用都更难隔离。更关键的是，GitHub 发布页显示最新正式版是 2021-02 的 `v4.6.2`，主干最新提交也停在 2021-03。[K-2] 因此仅在未来确有不可替代的 `TextView` 宿主页时作为备选。

### 2.3 compose-markdown：不要被名称误导为纯 Compose

该库 README 表面是一个 Compose `MarkdownText`（Markdown 文本）组件，支持 HTML、远程图片/GIF、表格、任务列表、链接和文本选择。[J-1] 但其源码明确使用 `AndroidView` 创建 `CustomTextView`，并调用 Markwon；渲染器中装配了 `HtmlPlugin`、`TablePlugin`、`TaskListPlugin`、图片插件和自定义高亮插件。[J-2][J-3]

它的优点是 MIT、API 21 起可用、短期替换成本低；缺点是 README 需要 JitPack、没有 append-only 流式 API，且会把 DSH 重新带回 `TextView` 互操作路径。源码中还专门在更新前清理复用 TextView 状态，这说明它确实处理了 `LazyColumn` 复用问题，但不能替代 DSH 对长会话/高频事件的压测。[J-2]

### 2.4 commonmark-java：规范解析器，不是 UI 方案

commonmark-java 的 README 明确说明它是 CommonMark 解析/渲染库，核心无依赖，表格、删除线、自动链接、任务列表等通过独立扩展模块启用；可以启用 source spans（源位置）。[C-1] 这让它适合“我必须精确映射原始 Markdown 位置”时的底层工具。

但它没有 Compose 树、图片加载、代码高亮、可访问性语义或增量 AST API；自建这些能力会重复本项目不应重复的工作。README 还明确说 Android 是 best-effort，且 0.x API 不保证稳定。[C-1] 所以不将它与主渲染库叠加，除非后续有明确的源位置/编辑器需求；届时应以 `0.30.0` 正式发布版而非主干 `0.30.1-SNAPSHOT` 为基线。[C-2]

---

## 3. 可借鉴的 Android 聊天/终端参考程序

### 3.1 GetStream AI Compose：与主方案相同的渲染组合，但只能阅读，不能复制

`GetStream/stream-chat-android-ai` 的源码里，`RichText.kt` 正是：

- `rememberMarkdownState(content = text, retainState = true)`；
- Material 3 `Markdown`；
- 自定义 `MarkdownCodeFence` 与 `MarkdownHighlightedCode`；
- 用 `markdownComponents` 覆盖代码围栏和代码块。[R-1]

因此它可以作为“在 Compose AI 聊天界面如何包一层代码围栏组件”的**结构参考**。其 `StreamingText.kt` 则逐词展示一个已有的完整字符串；它是视觉动画，不是服务端顺序、断线补洞或 Markdown 增量状态机。[R-2] DSH 不应复制该“逐词动画 + 每次完整文本”路径，因为 DSH 已拥有真实事件 `seq`，应直接追加已验证的服务端增量。

**重要：该仓库使用 Stream License（专有许可证），不是开源可复用依赖。**许可证限制仅供 Stream 客户使用，并限制衍生/分发与竞争性用途。[R-3] 所以只能阅读其 API 分层，不引入其代码、二进制或许可受限资源。

### 3.2 skydoves / ChatGPT-Android：可借鉴会话架构，不是 Markdown 依赖

`skydoves/ChatGPT-Android` 是 Apache-2.0 的 Compose 聊天示例，README 明确包含实时事件、ViewModel、Room、后台任务和基线性能配置；适合借鉴“消息列表、UI 状态与数据层分离”的产品结构。[R-4] 但它采用 Stream Chat SDK，并没有在其源码中提供一个可作为 DSH 依赖的完整 Markdown 流式渲染实现，故不能替代本调研主方案。

### 3.3 Termux：作为“不要 Markdown 化终端”的测试参照

Termux 将真实 terminal emulator（终端模拟器）与缓冲区、ANSI/VT 处理分开；其 `TerminalEmulator` 类直接说明负责 xterm/VT100 子集的状态。[T-1] DSH 的终端页应沿用同样的职责分离：输入/输出流和终端渲染是一个系统，Markdown 是会话富文本的另一个系统。

---

## 4. 推荐的集成边界（不在本调研中实施）

### 4.1 一个内部门面，避免库类型泄漏

新增一个应用内部 `MarkdownMessageRenderer`（Markdown 消息渲染器）门面，输入应是已排序的单条消息投影和显示主题，而不是原始 SSE/WebSocket 事件。其职责仅包括：

- `Markdown`：助手、用户、子代理最终摘要、被标记为 Markdown 的工具结果；
- `Code`：命令、stdout/stderr、配置片段；
- `Terminal`：真实 PTY；
- `Plain`：状态、错误、安全摘要。

这样若主库出现重大 API 变化，只替换该门面，不会让 `DshHomeViewModel`、缓存、通知或 SSH 终端依赖第三方 AST 类型。

### 4.2 统一样式，但不混淆语义

建议提供三套 `MarkdownComponents`（Markdown 组件）皮肤：

1. **AssistantMarkdown**：黑色画布、正文直接排版、可选语法高亮、代码复制；
2. **ToolMarkdown**：较紧凑的字号/间距，工具标题和状态仍由 DSH 原生组件显示；
3. **SubagentMarkdown**：折叠卡展开后使用，与助手正文相同语法，但不把原始工具载荷泄露进去。

表格必须在窄屏上允许横向滚动；代码块必须独立横向滚动、提供复制、保留语言标签。任务列表在 DSH 中应是只读状态，不能因为点击复选框而修改远端文件或会话。

### 4.3 安全和网络边界

- **HTML**：在没有明确、经过测试的白名单策略前，原始 HTML 一律作为文本或安全摘要显示；不要把远端模型输出变成原生可执行/可导航内容。
- **链接**：只经集中链接分发器处理；默认允许 `https`，其他 scheme（例如 `file`、`content`、`intent`）拒绝或先确认。
- **图片**：使用已存在的附件/缩略图授权路径，不启用任意 URL 的自动下载；限制 MIME、尺寸、重定向和 Host 跨域。
- **代码高亮**：代码只是展示，不能执行；语言标识仅用于选择高亮器，不能驱动 shell 或插件。
- **可访问性**：链接、复制按钮、折叠工具行、代码块和横向表格必须有内容描述/角色；TalkBack 不得朗读完整工具敏感载荷。

---

## 5. 验收清单

### 功能矩阵

对 `AssistantMarkdown` 与 `ToolMarkdown` 分别跑同一份固件：

- CommonMark 基础：标题、强调、引用、嵌套有序/无序列表、行内/围栏代码、链接；
- GFM：表格、任务列表、删除线、自动链接；
- DSH 常见输出：Python/Bash/JSON/Kotlin 围栏、未闭合流式围栏、长中文列表、混合中英文/Emoji、图片附件；
- 禁止项：原始 HTML、`file:`/`intent:` 链接、未知附件路径均不越权；
- 真实 SSH PTY：反引号、`|`、`#`、ANSI 色彩、宽字符没有被 Markdown 解释。

### 流式与同步矩阵

- 每条增量只在连续 `seq` 后追加；乱序、重复、缺口、重连补历史都不重复 Markdown 文本；
- 一个未闭合代码围栏在流式阶段不会崩溃，最终事件后正确收敛；
- 手机与桌面从同一会话观察时，服务端顺序一致；渲染差异不能改变缓存或通知状态；
- 新最终回复到达时，仅当用户本来位于底部才自动滚动到底部。

### 性能与无障碍矩阵

- API 28 与最低 API 26 测试设备均需完成构建/启动/滚动验收；库未公布独立 minSdk，不能只凭“Compose 可用”宣称兼容；
- 50 KB、200 KB 单条 Markdown，100 条混合消息，持续流式 60 秒：检查掉帧、内存、滚动定位和图片取消；
- 1.0、1.3、1.5 倍字体下表格、代码复制、任务列表不裁切；
- TalkBack 下能识别链接、复制、展开/收起和表格摘要，且不会读出敏感工具参数。

---

## 6. 决策与后续工作

1. 先实现一个最小 `MarkdownMessageRenderer` 门面，只替换当前 `markdownText`，保留现有事件/缓存代码不动。
2. 第一批只开启主库核心 + Material 3；代码高亮、图片转换器在许可证和包大小审计后独立开启，避免一次引入过多变量。
3. 用真实 DSH 流式会话、子代理工具卡和手机离线回填做上述矩阵；验证通过后才删除手写 Markdown 逻辑。
4. `Markwon`、`compose-markdown` 与 `commonmark-java` 不与主方案同时引入，防止双 parser 的 GFM 行为和渲染风格分叉。

---

## 7. 一手来源台账

### 主方案：mikepenz / multiplatform-markdown-renderer

- [M-1] [官方 README：Compose、GFM、图片、代码与依赖说明](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/README.md)
- [M-2] [官方 MarkdownState 源码：异步解析与合并更新](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/multiplatform-markdown-renderer/src/commonMain/kotlin/com/mikepenz/markdown/model/MarkdownState.kt)
- [M-3] [官方 StreamingMarkdownState 源码：append-only、互斥锁、稳定/不稳定 AST 尾部](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/multiplatform-markdown-renderer/src/commonMain/kotlin/com/mikepenz/markdown/model/StreamingMarkdownState.kt)
- [M-4] [官方代码高亮模块构建文件](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/multiplatform-markdown-renderer-code/build.gradle.kts)；[Highlights 1.1.0 发布 POM（Apache-2.0）](https://repo1.maven.org/maven2/dev/snipme/highlights/1.1.0/highlights-1.1.0.pom)
- [M-5] [官方 v0.44.0 发布页](https://github.com/mikepenz/multiplatform-markdown-renderer/releases/tag/v0.44.0)；[Apache-2.0 许可证](https://github.com/mikepenz/multiplatform-markdown-renderer/blob/develop/LICENSE)

### 备选库与解析器

- [K-1] [Markwon 官方 README：CommonMark、Spannable、插件能力](https://github.com/noties/Markwon/blob/master/README.md)
- [K-2] [Markwon v4.6.2 发布页](https://github.com/noties/Markwon/releases/tag/v4.6.2)；[Apache-2.0 许可证](https://github.com/noties/Markwon/blob/master/LICENSE)
- [J-1] [compose-markdown 官方 README](https://github.com/jeziellago/compose-markdown/blob/main/README.md)
- [J-2] [compose-markdown `MarkdownText` 源码：`AndroidView + TextView`](https://github.com/jeziellago/compose-markdown/blob/main/markdowntext/src/main/java/dev/jeziellago/compose/markdowntext/MarkdownText.kt)
- [J-3] [compose-markdown `MarkdownRender` 源码：Markwon/表格/任务/HTML/图片插件](https://github.com/jeziellago/compose-markdown/blob/main/markdowntext/src/main/java/dev/jeziellago/compose/markdowntext/MarkdownRender.kt)
- [J-4] [compose-markdown 0.7.2 发布页](https://github.com/jeziellago/compose-markdown/releases/tag/0.7.2)；[MIT 许可证](https://github.com/jeziellago/compose-markdown/blob/main/LICENSE)
- [C-1] [commonmark-java 官方 README：扩展、Android best-effort、0.x API、源位置](https://github.com/commonmark/commonmark-java/blob/main/README.md)
- [C-2] [commonmark-java 0.30.0 发布页](https://github.com/commonmark/commonmark-java/releases/tag/commonmark-parent-0.30.0)；[BSD-2-Clause 许可证](https://github.com/commonmark/commonmark-java/blob/main/LICENSE.txt)

### 参考程序与终端边界

- [R-1] [GetStream AI Compose `RichText` 源码：Material 3 + mikepenz 组件覆盖](https://github.com/GetStream/stream-chat-android-ai/blob/develop/stream-chat-android-ai-compose/src/main/kotlin/io/getstream/chat/android/ai/compose/ui/component/internal/RichText.kt)
- [R-2] [GetStream AI Compose `StreamingText` 源码：逐词视觉动画的具体语义](https://github.com/GetStream/stream-chat-android-ai/blob/develop/stream-chat-android-ai-compose/src/main/kotlin/io/getstream/chat/android/ai/compose/ui/component/StreamingText.kt)
- [R-3] [GetStream AI Compose Stream License](https://github.com/GetStream/stream-chat-android-ai/blob/develop/LICENSE)
- [R-4] [skydoves / ChatGPT-Android 官方 README：Compose、实时事件、Room、后台架构](https://github.com/skydoves/ChatGPT-Android/blob/main/README.md)；[Apache-2.0 许可证](https://github.com/skydoves/ChatGPT-Android/blob/main/LICENSE)
- [T-1] [Termux `TerminalEmulator` 源码：xterm/VT100 终端语义](https://github.com/termux/termux-app/blob/master/terminal-emulator/src/main/java/com/termux/terminal/TerminalEmulator.java)
- [T-2] [Termux 许可证说明：GPLv3-only 与例外](https://github.com/termux/termux-app/blob/master/LICENSE.md)
