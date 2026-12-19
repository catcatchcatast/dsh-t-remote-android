package com.labteto.dshmobile.ui.screens.main

import android.graphics.Bitmap
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.test.platform.app.InstrumentationRegistry
import com.labteto.dshmobile.connection.WorkStepDisplay
import com.labteto.dshmobile.core.session.AssistantMessageNode
import com.labteto.dshmobile.core.session.ChatBlock
import com.labteto.dshmobile.core.session.ConversationSnapshot
import com.labteto.dshmobile.core.session.ToolCallNode
import com.labteto.dshmobile.core.session.ToolResultNode
import com.labteto.dshmobile.core.session.TurnStartNode
import com.labteto.dshmobile.core.session.UserMessageNode
import com.labteto.dshmobile.ui.theme.DshTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileOutputStream

/**
 * Emulator visual & layout verification for:
 * 1. Compressed tool row height & half-screen scrollable work box between two text outputs.
 * 2. Smooth inner scrolling inside the half-screen tool box.
 * 3. A2UI card rendering remaining completely unaffected alongside work blocks.
 */
class WorkScrollBoxEmulatorTest {
    @get:Rule
    val compose = createComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val json = Json { ignoreUnknownKeys = true }

    private fun saveScreenshot(name: String) {
        compose.waitForIdle()
        Thread.sleep(250)
        runCatching {
            val bmp = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
            val dir = context.getExternalFilesDir("verify") ?: context.cacheDir
            dir.mkdirs()
            FileOutputStream(File(dir, name)).use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
        }
    }

    @Test
    fun workWindowCapsAtHalfScreenAndScrollsWithoutAffectingA2ui() {
        val a2uiMeta = json.parseToJsonElement(
            """
            {
              "kind": "dsh-a2ui",
              "version": 1,
              "title": "A2UI 状态回归验证卡",
              "placement": "answer",
              "surfaceIds": ["verify-card"],
              "messages": [
                {
                  "surfaceUpdate": {
                    "surfaceId": "verify-card",
                    "components": [
                      {"id": "root", "component": {"Column": {"children": {"explicitList": ["title", "desc"]}}}},
                      {"id": "title", "component": {"Text": {"text": {"literalString": "A2UI 渲染完全正常"}, "usageHint": "h3"}}},
                      {"id": "desc", "component": {"Text": {"text": {"literalString": "工具调用已收敛在半屏滚轮框内，A2UI 独立显示不受影响。"}, "usageHint": "body"}}}
                    ]
                  }
                },
                {"beginRendering": {"surfaceId": "verify-card", "root": "root"}}
              ]
            }
            """.trimIndent(),
        ) as JsonObject

        val nodes = buildList {
            var seq = 1L
            add(TurnStartNode(seq = seq++, turn = 1))
            add(UserMessageNode(seq = seq++, messageId = "u1", blocks = listOf(ChatBlock("text", "请排查 20 个模块并给出结论")), sourceKind = "user"))
            add(AssistantMessageNode(seq = seq++, messageId = "a0", turn = 1, step = 1, blocks = listOf(ChatBlock("text", "第一段文本输出：开始逐项检查工具链。"))))
            for (i in 1..20) {
                val callId = "call-$i"
                add(
                    ToolCallNode(
                        seq = seq++,
                        callId = callId,
                        name = if (i % 2 == 0) "read_file" else "bash",
                        arguments = if (i % 2 == 0) """{"path":"module_$i/src/Main.kt"}""" else """{"command":"./gradlew :module_$i:test"}""",
                        turn = 1,
                        step = i + 1,
                    ),
                )
                add(
                    ToolResultNode(
                        seq = seq++,
                        callId = callId,
                        content = JsonPrimitive("ok $i"),
                        isError = false,
                        turn = 1,
                        step = i + 1,
                    ),
                )
            }
            add(
                ToolCallNode(
                    seq = seq++,
                    callId = "a2ui-call",
                    name = "a2ui_render",
                    arguments = "{}",
                    turn = 1,
                    step = 22,
                ),
            )
            add(
                ToolResultNode(
                    seq = seq++,
                    callId = "a2ui-call",
                    content = JsonPrimitive("rendered"),
                    isError = false,
                    turn = 1,
                    step = 22,
                    meta = a2uiMeta,
                ),
            )
            add(
                AssistantMessageNode(
                    seq = seq++,
                    messageId = "a1",
                    turn = 1,
                    step = 23,
                    blocks = listOf(ChatBlock("text", "第二段文本输出：全部 20 项检查完毕，下方附带 A2UI 卡片。")),
                ),
            )
        }

        val snapshot = ConversationSnapshot(sessionId = "s-workscroll", nodes = nodes, lastSeq = nodes.last().seq)

        compose.setContent {
            DshTheme {
                val a2uiRenderer: A2uiSurfaceRenderer = { payload, autoExpand, onAction, onOpenFile, mod ->
                    A2uiWebViewCard(
                        payload = payload,
                        autoExpand = autoExpand,
                        sessionId = "s-workscroll",
                        onAction = onAction,
                        onOpenFile = { path, line -> onOpenFile(path, line) },
                        onExpandFullscreen = {},
                        modifier = mod,
                    )
                }
                CompositionLocalProvider(
                    LocalA2uiRenderer provides a2uiRenderer,
                    LocalA2uiActionHandler provides {},
                ) {
                    val presentation = remember {
                        // Use Verbose-like ungrouped/unfolded with collapsed individual tool rows
                        // to exercise WorkWindow directly with 20+ consecutive tool rows!
                        WorkStepPresentation(
                            policy = WorkStepPolicy(
                                mode = WorkStepDisplay.Verbose,
                                foldCompletedTurns = false,
                                stepGrouping = StepGrouping.None,
                                liveProcessDetail = true,
                                settledReasoningPreview = true,
                                rowsStartOpen = false,
                            ),
                            taps = RowDisclosureMemory(),
                        )
                    }
                    ChatTranscript(
                        conversation = snapshot,
                        loading = false,
                        loadingOlder = false,
                        loadOlderFailed = false,
                        onLoadOlder = {},
                        context = ChatNodeContext(
                            nodes = nodes,
                            running = false,
                            cwd = "/workspace",
                            eventTimes = emptyMap(),
                            assistantMemory = remember { AssistantMemory() },
                            presentation = presentation,
                        ),
                        listState = rememberLazyListState(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }

        compose.waitForIdle()
        // Wait briefly for WebView A2UI card to paint.
        Thread.sleep(1500)
        compose.waitForIdle()

        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val msg1Bounds = compose.onNodeWithText("第一段文本输出：开始逐项检查工具链。", substring = true)
            .getUnclippedBoundsInRoot()
        val msg2Bounds = compose.onNodeWithText("第二段文本输出：全部 20 项检查完毕，下方附带 A2UI 卡片。", substring = true)
            .getUnclippedBoundsInRoot()

        val gapBetweenText = msg2Bounds.top - msg1Bounds.bottom
        val maxAllowed = rootBounds.height * 0.56f // 48% box + padding/border/list gaps
        assertTrue(
            "Gap between text outputs ($gapBetweenText) must be capped near half screen (<= $maxAllowed of ${rootBounds.height})",
            gapBetweenText <= maxAllowed && gapBetweenText.value > 150f,
        )

        // Verify A2UI card header is visible and untouched at the bottom.
        compose.onNodeWithText("A2UI 状态回归验证卡", substring = true).assertExists()

        // Default scroll position is anchored at the bottom so newest tool calls appear first.
        compose.onNodeWithText("module_20", substring = true).assertExists()

        saveScreenshot("workscroll_01_capped_with_a2ui.png")

        // Swipe down inside the WorkScrollBox region (between msg1 and msg2) to scroll up to older tools.
        val boxTopPx = with(compose.density) { (msg1Bounds.bottom + 20.dp).toPx() }
        val boxBottomPx = with(compose.density) { (msg2Bounds.top - 20.dp).toPx() }
        compose.onRoot().performTouchInput {
            swipeDown(
                startY = boxTopPx,
                endY = boxBottomPx,
                durationMillis = 300,
            )
        }
        compose.waitForIdle()
        saveScreenshot("workscroll_02_scrolled_inner.png")

        // After swiping down inside the box, earliest tool call is reachable.
        compose.onNodeWithText("module_1", substring = true).assertExists()
    }

    @Test
    fun expandedToolGroupRowCapsAtHalfScreenWithScrollbar() {
        val nodes = buildList {
            var seq = 1L
            add(TurnStartNode(seq = seq++, turn = 1))
            add(UserMessageNode(seq = seq++, messageId = "u1", blocks = listOf(ChatBlock("text", "跑一遍全部测试")), sourceKind = "user"))
            for (i in 1..25) {
                val callId = "gcall-$i"
                add(
                    ToolCallNode(
                        seq = seq++,
                        callId = callId,
                        name = "read_file",
                        arguments = """{"path":"src/component_$i.kt"}""",
                        turn = 1,
                        step = i,
                    ),
                )
                add(
                    ToolResultNode(
                        seq = seq++,
                        callId = callId,
                        content = JsonPrimitive("ok"),
                        isError = false,
                        turn = 1,
                        step = i,
                    ),
                )
            }
            add(AssistantMessageNode(seq = seq++, messageId = "a1", turn = 1, step = 26, blocks = listOf(ChatBlock("text", "所有目标文件已全部读取完毕。"))))
        }
        val snapshot = ConversationSnapshot(sessionId = "s-group", nodes = nodes, lastSeq = nodes.last().seq)

        compose.setContent {
            DshTheme {
                val presentation = remember {
                    WorkStepPresentation(
                        policy = workStepPolicyFor(WorkStepDisplay.Standard),
                        taps = RowDisclosureMemory(),
                    )
                }
                ChatTranscript(
                    conversation = snapshot,
                    loading = false,
                    loadingOlder = false,
                    loadOlderFailed = false,
                    onLoadOlder = {},
                    context = ChatNodeContext(
                        nodes = nodes,
                        running = false,
                        cwd = "/workspace",
                        eventTimes = emptyMap(),
                        assistantMemory = remember { AssistantMemory() },
                        presentation = presentation,
                    ),
                    listState = rememberLazyListState(),
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        compose.waitForIdle()
        // Expand the single grouped ToolGroupRow (25 calls)
        compose.onNodeWithText("25", substring = true).performClick()
        compose.waitForIdle()

        val rootBounds = compose.onRoot().getUnclippedBoundsInRoot()
        val promptBounds = compose.onNodeWithText("跑一遍全部测试", substring = true).getUnclippedBoundsInRoot()
        val answerBounds = compose.onNodeWithText("所有目标文件已全部读取完毕。", substring = true).getUnclippedBoundsInRoot()
        val gap = answerBounds.top - promptBounds.bottom
        val maxAllowed = rootBounds.height * 0.58f
        assertTrue(
            "Expanded 25-call ToolGroupRow gap ($gap) must stay capped around half screen (<= $maxAllowed of ${rootBounds.height})",
            gap <= maxAllowed && gap.value > 150f,
        )
        saveScreenshot("workscroll_03_expanded_toolgroup.png")
    }
}
