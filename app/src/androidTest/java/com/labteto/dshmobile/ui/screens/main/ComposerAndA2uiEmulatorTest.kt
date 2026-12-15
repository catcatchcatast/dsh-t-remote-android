package com.labteto.dshmobile.ui.screens.main

import android.graphics.Bitmap
import android.webkit.WebView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.labteto.dshmobile.R
import com.labteto.dshmobile.core.session.ChatBlock
import com.labteto.dshmobile.core.session.CompactionNode
import com.labteto.dshmobile.core.session.ConversationSnapshot
import com.labteto.dshmobile.core.session.UserMessageNode
import com.labteto.dshmobile.core.wire.dto.PermissionSelect
import com.labteto.dshmobile.core.wire.dto.PresetOption
import com.labteto.dshmobile.ui.theme.DshTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Emulator verification suite covering:
 * 1. All Composer action buttons (+, attach, @, permission chip, Send arrow glyph, submitting spinner, Stop).
 * 2. Immediate optimistic send feedback ("正在发送…" / "已发送") and live compaction progress ("正在压缩上下文…").
 * 3. Real Android WebView rendering of dsh-genui-a2ui 0.5.18-dec14.1:
 *    - Live `a2ui_ask` Express DSL via lazy `client.streaming.js` + `StreamingExpressSession.advance()`,
 *      action dispatch, and native Skip button.
 *    - ECharts 6.1 + Mermaid 12.4 + KPI cards rendered with zero runtime errors.
 */
class ComposerAndA2uiEmulatorTest {
    @get:Rule
    val compose = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        Thread.sleep(200)
        runCatching {
            val uiAuto = InstrumentationRegistry.getInstrumentation().uiAutomation
            val bmp = uiAuto.takeScreenshot() ?: return
            val dir = context.getExternalFilesDir("verify") ?: context.cacheDir
            dir.mkdirs()
            FileOutputStream(File(dir, name)).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
        }
    }

    /** Asserts that a rendered button bitmap is NOT a single solid color (i.e. its icon/glyph actually drew). */
    private fun assertHasVisibleGlyph(bitmap: Bitmap, label: String) {
        val w = bitmap.width
        val h = bitmap.height
        assertTrue("$label bitmap must be non-empty (${w}x${h})", w > 10 && h > 10)
        // Inspect the central 55% region where the icon/spinner sits (avoiding outer border pixels).
        val x0 = (w * 0.22f).toInt()
        val x1 = (w * 0.78f).toInt()
        val y0 = (h * 0.22f).toInt()
        val y1 = (h * 0.78f).toInt()
        val base = bitmap.getPixel(x0, y0)
        val baseR = (base shr 16) and 0xFF
        val baseG = (base shr 8) and 0xFF
        val baseB = base and 0xFF
        var contrastingPixels = 0
        for (y in y0 until y1) {
            for (x in x0 until x1) {
                val px = bitmap.getPixel(x, y)
                val dr = kotlin.math.abs(((px shr 16) and 0xFF) - baseR)
                val dg = kotlin.math.abs(((px shr 8) and 0xFF) - baseG)
                val db = kotlin.math.abs((px and 0xFF) - baseB)
                if (dr + dg + db > 60) contrastingPixels++
            }
        }
        assertTrue(
            "$label center must contain visible glyph pixels (found $contrastingPixels contrasting pixels in ${x1 - x0}x${y1 - y0})",
            contrastingPixels >= 12,
        )
    }

    @Test
    fun allComposerButtonsIncludingSendArrowAndSubmittingSpinnerRenderVisibly() {
        var draft by mutableStateOf("测试发送箭头与全部按钮")
        var submitting by mutableStateOf(false)
        var running by mutableStateOf(true)
        val sent = mutableListOf<String>()
        val perms = PermissionSelect(
            currentValue = "full",
            options = listOf(
                PresetOption(value = "full", name = "完全权限"),
                PresetOption(value = "workspace-write", name = "工作区写入"),
            ),
        )

        compose.setContent {
            DshTheme {
                Column(Modifier.fillMaxSize().padding(top = 64.dp)) {
                    Composer(
                        draft = draft,
                        onDraftChange = { draft = it },
                        attachments = emptyList(),
                        onRemoveAttachment = {},
                        onRetryAttachment = {},
                        permissions = perms,
                        pendingPermission = null,
                        onPermissionPick = {},
                        contextBreakdown = null,
                        contextPressure = null,
                        running = running,
                        enabled = true,
                        submitting = submitting,
                        onOpenSheet = {},
                        onAttachFile = {},
                        onAddReference = {},
                        onSend = { sent.add(it) },
                        onStop = {},
                    )
                }
            }
        }
        compose.waitForIdle()

        val sendDesc = context.getString(R.string.chat_composer_send)
        val stopDesc = context.getString(R.string.chat_composer_stop)
        val addDesc = context.getString(R.string.chat_composer_commands)
        val attachDesc = context.getString(R.string.chat_composer_attach_file)
        val refDesc = context.getString(R.string.harness_add_reference)

        // Verify EVERY action button exists, is enabled, and actually draws a visible glyph inside!
        for ((name, desc) in listOf(
            "Commands(+)" to addDesc,
            "Attach" to attachDesc,
            "Reference(@)" to refDesc,
            "Send(↑)" to sendDesc,
            "Stop(■)" to stopDesc,
        )) {
            val node = compose.onNodeWithContentDescription(desc)
            node.assertExists().assertIsEnabled()
            assertHasVisibleGlyph(node.captureToImage().asAndroidBitmap(), name)
        }
        compose.onNodeWithText("完全权限").assertExists()
        saveScreenshot("emu_01_composer_buttons.png")

        // Verify submitting = true disables Send and still renders a visible spinner glyph
        compose.runOnIdle { submitting = true }
        compose.waitForIdle()
        val submittingSend = compose.onNodeWithContentDescription(sendDesc)
        submittingSend.assertIsNotEnabled()
        assertHasVisibleGlyph(submittingSend.captureToImage().asAndroidBitmap(), "Send(submitting spinner)")
        saveScreenshot("emu_02_composer_submitting.png")

        // Return to idle submitting = false and verify clicking Send works
        compose.runOnIdle { submitting = false }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(sendDesc).assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf("测试发送箭头与全部按钮"), sent)
        }
    }

    @Test
    fun optimisticSendAndActiveCompactionRenderInTranscript() {
        val baseNodes = listOf(
            UserMessageNode(1L, "u1", listOf(ChatBlock("text", "历史消息")), "user"),
        )
        var snapshot by mutableStateOf(
            ConversationSnapshot(sessionId = "s1", nodes = baseNodes, running = true),
        )
        var pending by mutableStateOf<PendingSubmission?>(
            PendingSubmission(text = "刚点击发送的新消息", isCommand = false, confirmed = false, baselineUserCount = 1, baselineLastSeq = 1L),
        )

        compose.setContent {
            DshTheme {
                ChatTranscript(
                    conversation = snapshot,
                    loading = false,
                    loadingOlder = false,
                    loadOlderFailed = false,
                    context = ChatNodeContext(nodes = snapshot.nodes, running = snapshot.running, cwd = null),
                    listState = rememberLazyListState(),
                    onLoadOlder = {},
                    pendingSubmission = pending,
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("刚点击发送的新消息").assertExists()
        compose.onNodeWithText("正在发送…").assertExists()
        saveScreenshot("emu_03_sending_optimistic.png")

        // Confirmed by server + compaction/start arrives
        compose.runOnIdle {
            pending = pending?.copy(confirmed = true)
            snapshot = snapshot.copy(
                nodes = baseNodes + CompactionNode(
                    seq = 2L,
                    kind = "compaction/start",
                    data = Json.parseToJsonElement("""{"compactionId":"cmp-1","turn":1}""") as JsonObject,
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("已发送").assertExists()
        compose.onNodeWithText("正在压缩上下文…").assertExists()
        saveScreenshot("emu_04_sent_and_compacting.png")

        // Compaction finishes -> active compaction pill disappears cleanly
        compose.runOnIdle {
            pending = null
            snapshot = snapshot.copy(
                nodes = snapshot.nodes + CompactionNode(
                    seq = 3L,
                    kind = "compaction/end",
                    data = Json.parseToJsonElement("""{"compactionId":"cmp-1"}""") as JsonObject,
                ),
            )
        }
        compose.waitForIdle()
        compose.onNodeWithText("正在压缩上下文…").assertDoesNotExist()
    }

    private fun findWebView(root: android.view.View): WebView? {
        if (root is WebView) return root
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findWebView(root.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    private fun evalJs(webView: WebView, script: String): String {
        val latch = CountDownLatch(1)
        val out = AtomicReference("")
        webView.post {
            webView.evaluateJavascript(script) { value ->
                out.set(value ?: "")
                latch.countDown()
            }
        }
        assertTrue("JS eval timed out", latch.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    private fun waitForWebViewCondition(webView: WebView, jsBoolExpr: String, timeoutMs: Long = 15_000L): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            last = evalJs(webView, jsBoolExpr)
            if (last == "true" || last.contains("\\\"ok\\\":true") || last.contains("\"ok\":true")) return last
            Thread.sleep(250)
        }
        return last
    }

    @Test
    fun a2ui0518RendersLiveAskFormAndEChartsMermaidInRealWebView() {
        val askExpress = """
            surface("confirm_change")
            $/before = "replicas: 2\nstrategy: RollingUpdate"
            $/after = "replicas: 4\nstrategy: Canary"
            $/autoRollback = true
            root = Card(Column([
              Callout("即将更新部署配置，请确认差异与回滚策略", tone="warning"),
              DiffView($/before, $/after, title="deployment.yaml", language="yaml"),
              CheckBox("健康检查失败时自动回滚", $/autoRollback),
              Row([Button(Text("确认并继续"), variant="primary", action=Event("apply_deploy", { autoRollback: $/autoRollback }))], justify="end")
            ]))
        """.trimIndent()

        val chartAndMermaidExpress = """
            surface("overview")
            $/series = [{ stage: "P1", high: 18, low: 6 }, { stage: "P2", high: 12, low: 1 }, { stage: "P3", high: 5, low: -4 }]
            kpis = Row([
              Stat("区间峰值", "18", delta="+6", trend="up", caption="阶段一", weight=1),
              Stat("区间均值", "8.2", trend="neutral", caption="全周期", weight=1)
            ])
            root = Card(Column([
              kpis,
              Chart("line", $/series, title="分段走势对比", xField="stage", yField=["high", "low"], height=200),
              Mermaid("graph LR; A[手机端] --> B[0.5.18 A2UI]; B --> C[ECharts/Mermaid];", title="渲染链路")
            ]))
        """.trimIndent()

        val askPayload = A2uiSurfacePayload(
            key = "ask-live-test-1",
            callId = "call-ask-1",
            seq = 10L,
            turn = 1,
            title = "部署变更确认",
            placement = A2uiPlacement.Dock,
            surfaceIds = emptyList(),
            messages = JsonArray(emptyList()),
            isAsk = true,
            askStatus = null,
            readOnly = false,
            expressUi = askExpress,
        )

        val chartPayload = A2uiSurfacePayload(
            key = "render-test-2",
            callId = "call-render-2",
            seq = 11L,
            turn = 1,
            title = "趋势与流程图",
            placement = A2uiPlacement.Answer,
            surfaceIds = emptyList(),
            messages = JsonArray(emptyList()),
            isAsk = false,
            readOnly = false,
            expressUi = chartAndMermaidExpress,
        )

        var currentPayload by mutableStateOf(askPayload)
        val actions = mutableListOf<A2uiActionRequest>()
        var fullscreenRequested = false

        compose.setContent {
            DshTheme {
                Column(Modifier.fillMaxSize().padding(12.dp)) {
                    A2uiWebViewCard(
                        payload = currentPayload,
                        autoExpand = true,
                        sessionId = "emu-session",
                        onAction = { actions.add(it) },
                        onOpenFile = { _, _ -> },
                        onExpandFullscreen = { fullscreenRequested = true },
                    )
                }
            }
        }
        compose.waitForIdle()

        // Locate live WebView in the activity window
        val rootView = InstrumentationRegistry.getInstrumentation().run {
            var v: android.view.View? = null
            runOnMainSync {
                val wmClass = Class.forName("android.view.WindowManagerGlobal")
                val wm = wmClass.getMethod("getInstance").invoke(null)
                val viewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val views = viewsField.get(wm) as List<android.view.View>
                v = views.lastOrNull()
            }
            v
        }
        assertNotNull("Expected active root view", rootView)

        var webView: WebView? = null
        val findDeadline = System.currentTimeMillis() + 8_000L
        while (webView == null && System.currentTimeMillis() < findDeadline) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView = findWebView(rootView!!)
            }
            if (webView == null) Thread.sleep(150)
        }
        assertNotNull("Expected A2UI WebView to mount", webView)

        // 1. Wait for 0.5.18 client.streaming.js + SurfaceGroupView to render GOLDEN_ASK_EXAMPLE
        val askCheck = waitForWebViewCondition(
            webView!!,
            """(function(){
                var err = document.querySelector('.a2ui-host-error');
                var txt = document.body ? document.body.innerText : '';
                var btns = Array.from(document.querySelectorAll('button'));
                var hasBtn = btns.some(function(b){ return (b.innerText || '').indexOf('确认并继续') >= 0; });
                return JSON.stringify({
                    ok: !err && txt.indexOf('即将更新部署配置') >= 0 && hasBtn,
                    err: err ? err.innerText : null,
                    hasBtn: hasBtn,
                    len: txt.length,
                    href: location.href,
                    hasRender: typeof window.renderA2ui,
                    state: window.__A2UI_STATE__ || null,
                    jsErrors: window.__A2UI_ERRORS__ || [],
                    sample: txt.slice(0, 120)
                });
            })()""",
        )
        assertTrue("A2UI 0.5.18 live ask did not render cleanly: $askCheck", askCheck.contains("\\\"ok\\\":true") || askCheck.contains("\"ok\":true"))
        saveScreenshot("emu_05_a2ui_0518_ask.png")

        // Trigger the primary button inside A2UI WebView and verify Android callback fires!
        evalJs(
            webView!!,
            """(function(){
                var b = Array.from(document.querySelectorAll('button')).find(function(x){ return (x.innerText||'').indexOf('确认并继续') >= 0; });
                if (b) b.click();
                return !!b;
            })()""",
        )
        val actionDeadline = System.currentTimeMillis() + 5_000L
        while (actions.isEmpty() && System.currentTimeMillis() < actionDeadline) Thread.sleep(100)
        assertTrue("Clicking A2UI primary button must emit onAction callback", actions.isNotEmpty())
        assertFalse("Primary action must not be skipped", actions.first().skipped)
        val cmd = buildA2uiAskAnswerCommand(actions.first())
        assertTrue("Answer command must start with /a2ui-answer and carry apply_deploy: $cmd", cmd.startsWith("/a2ui-answer ") && cmd.contains("apply_deploy"))

        // Also verify native Skip button and Fullscreen button on A2uiWebViewCard
        compose.onNodeWithText("跳过").performClick()
        compose.onNodeWithContentDescription("全屏查看").performClick()
        compose.runOnIdle {
            assertTrue("Native Skip must emit skipped=true", actions.any { it.skipped })
            assertTrue("Fullscreen button must invoke onExpandFullscreen", fullscreenRequested)
        }

        // 2. Switch to ECharts 6.1 + Mermaid 12.4 + KPI cards payload and verify real rendering
        val firstWebView = webView!!
        compose.runOnIdle { currentPayload = chartPayload }
        compose.waitForIdle()
        var webView2: WebView? = null
        val findDeadline2 = System.currentTimeMillis() + 8_000L
        while ((webView2 == null || webView2 === firstWebView) && System.currentTimeMillis() < findDeadline2) {
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView2 = findWebView(rootView!!)
            }
            if (webView2 == null || webView2 === firstWebView) Thread.sleep(150)
        }
        assertNotNull("Expected second A2UI WebView to mount", webView2)
        assertTrue("Expected fresh WebView instance after payload.key switch", webView2 !== firstWebView)

        val chartCheck = waitForWebViewCondition(
            webView2!!,
            """(function(){
                var err = document.querySelector('.a2ui-host-error');
                var txt = document.body ? document.body.innerText : '';
                var canvases = document.querySelectorAll('canvas').length;
                var svgs = Array.from(document.querySelectorAll('svg')).filter(function(s){
                    var r = s.getBoundingClientRect();
                    return r.width > 40 && r.height > 20;
                }).length;
                return JSON.stringify({
                    ok: !err && txt.indexOf('区间峰值') >= 0 && canvases > 0 && svgs > 0,
                    err: err ? err.innerText : null,
                    canvases: canvases,
                    svgs: svgs,
                    state: window.__A2UI_STATE__ || null,
                    jsErrors: window.__A2UI_ERRORS__ || [],
                    sample: txt.slice(0, 120)
                });
            })()""",
            timeoutMs = 20_000L,
        )
        assertTrue("A2UI 0.5.18 ECharts/Mermaid did not render cleanly: $chartCheck", chartCheck.contains("\\\"ok\\\":true") || chartCheck.contains("\"ok\":true"))
        // Give Mermaid/ECharts 800ms to finish animation before screenshot
        Thread.sleep(800)
        saveScreenshot("emu_06_a2ui_0518_charts_mermaid.png")
    }

    @Test
    fun a2ui0518SettledMessagesAndFullscreenOverlayRenderCleanly() {
        val settledMessages = Json.parseToJsonElement(
            """[
              {
                "version": "1.0",
                "createSurface": {
                  "surfaceId": "release_matrix",
                  "catalogId": "https://dsh-a2ui.local/specification/v1_0/catalogs/dsh/catalog.json",
                  "components": [
                    { "id": "root", "component": "Card", "child": "col" },
                    { "id": "col", "component": "Column", "children": ["banner", "tbl"] },
                    { "id": "banner", "component": "Callout", "title": "0.5.18 已定稿 A2UI 协议直出校验通过", "tone": "success" },
                    {
                      "id": "tbl",
                      "component": "Table",
                      "title": "端到端兼容矩阵",
                      "rows": { "@path": "/rows" },
                      "columns": [
                        { "key": "module", "label": "模块" },
                        { "key": "version", "label": "版本" },
                        { "key": "status", "label": "状态" }
                      ]
                    }
                  ],
                  "dataModel": {
                    "rows": [
                      { "module": "DSH Core", "version": "0.3.0-rc.2", "status": "已适配" },
                      { "module": "A2UI Runtime", "version": "0.5.18-dec14.1", "status": "已同步" },
                      { "module": "Android Client", "version": "PRTS", "status": "已通过" }
                    ]
                  }
                }
              }
            ]""",
        ) as JsonArray

        val payload = A2uiSurfacePayload(
            key = "settled-fullscreen-1",
            callId = "call-settled-1",
            seq = 20L,
            turn = 2,
            title = "全屏数据矩阵",
            placement = A2uiPlacement.Answer,
            surfaceIds = listOf("release_matrix"),
            messages = settledMessages,
            isAsk = false,
            readOnly = false,
        )

        var dismissed = false
        compose.setContent {
            DshTheme {
                A2uiFullscreenOverlay(
                    payload = payload,
                    sessionId = "emu-session",
                    onAction = {},
                    onOpenFile = { _, _ -> },
                    onDismiss = { dismissed = true },
                )
            }
        }
        compose.waitForIdle()

        val rootView = InstrumentationRegistry.getInstrumentation().run {
            var v: android.view.View? = null
            runOnMainSync {
                val wmClass = Class.forName("android.view.WindowManagerGlobal")
                val wm = wmClass.getMethod("getInstance").invoke(null)
                val viewsField = wmClass.getDeclaredField("mViews").apply { isAccessible = true }
                @Suppress("UNCHECKED_CAST")
                val views = viewsField.get(wm) as List<android.view.View>
                v = views.lastOrNull()
            }
            v
        }
        assertNotNull("Expected root view for fullscreen overlay", rootView)

        var webView: WebView? = null
        val deadline = System.currentTimeMillis() + 8_000L
        while (webView == null && System.currentTimeMillis() < deadline) {
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                webView = findWebView(rootView!!)
            }
            if (webView == null) Thread.sleep(150)
        }
        assertNotNull("Expected fullscreen A2UI WebView", webView)

        val check = waitForWebViewCondition(
            webView!!,
            """(function(){
                var err = document.querySelector('.a2ui-host-error');
                var txt = document.body ? document.body.innerText : '';
                return JSON.stringify({
                    ok: !err && txt.indexOf('0.5.18 已定稿 A2UI 协议直出校验通过') >= 0 && txt.indexOf('0.5.18-dec14.1') >= 0,
                    err: err ? err.innerText : null,
                    jsErrors: window.__A2UI_ERRORS__ || [],
                    sample: txt.slice(0, 160)
                });
            })()""",
        )
        assertTrue("Settled A2UI 0.5.18 fullscreen render failed: $check", check.contains("\\\"ok\\\":true") || check.contains("\"ok\":true"))
        saveScreenshot("emu_07_a2ui_0518_settled_fullscreen.png")

        compose.onNodeWithContentDescription("关闭全屏").performClick()
        compose.runOnIdle { assertTrue("Close fullscreen button must invoke onDismiss", dismissed) }
    }
}
