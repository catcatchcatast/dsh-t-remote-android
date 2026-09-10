package com.dsh.t.remote.ui.conversation


import android.graphics.Bitmap
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.connectbot.HiltComponentActivity
import org.connectbot.ui.theme.ConnectBotTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.File

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class ConversationMarkdownTest {
    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val composeTestRule = createAndroidComposeRule<HiltComponentActivity>()

    @get:Rule(order = 2)
    val failureEvidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            // Only this synthetic fixture is recorded; never a user's conversation or credentials.
            val directory = File(composeTestRule.activity.cacheDir, "markdown-test-evidence").apply { mkdirs() }
            File(directory, "${description.methodName}.txt").writeText(
                composeTestRule.onRoot(useUnmergedTree = true).printToString(),
            )
            File(directory, "${description.methodName}.png").outputStream().use { output ->
                composeTestRule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, output)
            }
        }
    }

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun rendersCommonMarkAndGfmConversationContent() {
        val markdown = """
            # Markdown heading

            Paragraph with **bold**, *emphasis*, and `inline code`.

            - first item
              - nested item
            - second item

            - [x] completed task
            - [ ] pending task

            > quoted answer

            ~~obsolete~~ current

            [safe link](https://example.com/docs)

            Escaped \*literal asterisks\*.

            | Name | Value |
            | --- | --- |
            | alpha | beta |

            ```kotlin
            val answer = 42
            ```

            Inline math \(x^2 + y^2\) and an unfinished **streaming marker
        """.trimIndent()

        composeTestRule.setContent {
            ConnectBotTheme {
                LazyColumn {
                    item {
                        ConversationMarkdown(
                            text = markdown,
                            modifier = Modifier.width(400.dp),
                        )
                    }
                }
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("Markdown heading").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Markdown heading").assertExists()
        composeTestRule.onNodeWithText("bold", substring = true).assertExists()
        composeTestRule.onNodeWithText("emphasis", substring = true).assertExists()
        // A wrapped code span may be rendered as multiple adjacent text nodes. Verify the
        // complete characters in reading order, not a font-size-dependent node boundary.
        assertDocumentContainsText("inline code")
        composeTestRule.onNodeWithText("first item", substring = true).assertExists()
        composeTestRule.onNodeWithText("nested item", substring = true).assertExists()
        composeTestRule.onNodeWithText("completed task", substring = true).assertExists()
        composeTestRule.onNodeWithText("quoted answer", substring = true).assertExists()
        composeTestRule.onNodeWithText("obsolete", substring = true).assertExists()
        composeTestRule.onNodeWithText("safe link", substring = true).assertExists()
        composeTestRule.onNodeWithText("literal asterisks", substring = true).assertExists()
        composeTestRule.onNodeWithText("alpha", substring = true).assertExists()
        composeTestRule.onNodeWithText("val answer = 42", substring = true).assertExists()
        composeTestRule.onNodeWithText("streaming marker", substring = true).assertExists()
    }

    private fun assertDocumentContainsText(expected: String) {
        val rendered = composeTestRule.onAllNodes(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.joinToString("") { it.text }
        assertTrue("Rendered document must preserve '$expected' across line wraps", rendered.contains(expected))
    }

    @Test
    fun rendersServerReplyBlocksWithoutLiteralMarkdownMarkers() {
        val finalMarkdown = """
            BIG BOSS，这张图显示的是**阿里云 OSS 文件访问失败**，并非 XML 页面本身出错。

            ### 关键信息

            - 错误码：`AccessDenied`
            - 错误信息：`Request has expired.`（请求已过期）
            - OSS 区域：`oss-cn-north-2-gov-1.aliyuncs.com`

            **原因与处理**

            这是一个已过期的 OSS 签名链接。
        """.trimIndent()
        var markdown by mutableStateOf("BIG BOSS，这张图显示的是**阿里云 OSS 文件访问失败**\n\n### 关键信息\n\n-")
        var streaming by mutableStateOf(true)

        composeTestRule.setContent {
            ConnectBotTheme {
                ConversationMarkdown(
                    text = markdown,
                    modifier = Modifier.width(400.dp),
                    isStreaming = streaming,
                    messageId = "real-server-reply",
                )
            }
        }

        composeTestRule.waitForIdle()
        composeTestRule.runOnIdle {
            markdown = finalMarkdown
            streaming = false
        }

        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            composeTestRule.onAllNodesWithText("关键信息").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("关键信息").assertExists()
        assertTrue(composeTestRule.onAllNodesWithText("###", substring = true).fetchSemanticsNodes().isEmpty())
        composeTestRule.onNodeWithText("错误码：", substring = true).assertExists()
    }

    @Test
    fun onlyAllowsExplicitExternalMarkdownSchemes() {
        assertTrue(isSafeMarkdownUri("https://example.com/path?q=1"))
        assertTrue(isSafeMarkdownUri("http://127.0.0.1:3080/"))
        assertTrue(isSafeMarkdownUri("mailto:dev@example.com"))
        assertFalse(isSafeMarkdownUri("javascript:alert(1)"))
        assertFalse(isSafeMarkdownUri("file:///data/data/private"))
        assertFalse(isSafeMarkdownUri("/relative/path"))
    }
}
