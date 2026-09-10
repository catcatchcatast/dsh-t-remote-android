package com.dsh.t.remote.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConversationMarkdownPreviewTest {
    @Test
    fun removesTransientMarkdownMarkersWithoutChangingContentOrder() {
        val preview = markdownLoadingPreview(
            """
            已读取 **10轮**。
            `0.10, 0.12 μSv/h`
            - 最低：**0.10**
            """.trimIndent(),
        )

        assertEquals(
            """
            已读取 10轮。
            0.10, 0.12 μSv/h
            • 最低：0.10
            """.trimIndent(),
            preview,
        )
        assertFalse(preview.contains("**"))
        assertFalse(preview.contains('`'))
    }

    @Test
    fun normalizesLatexDelimitersWithoutTouchingCode() {
        val markdown = """
            Before \(x^2\).
            \[
            \bar H=48.00\text{ inches}
            \]
            `\(raw\)`
            ```text
            \[raw block\]
            ```
        """.trimIndent()

        assertEquals(
            """
            Before ${'$'}x^2${'$'}.
            ${'$'}${'$'}
            \bar H=48.00\text{ inches}
            ${'$'}${'$'}
            `\(raw\)`
            ```text
            \[raw block\]
            ```
            """.trimIndent(),
            normalizeMarkdownMathDelimiters(markdown),
        )
    }

    @Test
    fun leavesUnpairedEscapedAndLinkDestinationDelimitersUntouched() {
        val markdown = """
            unfinished \(x + 1
            escaped \\(not math\\)
            [link](https://example.com/\(path\))
            paired \(x + 1\)
        """.trimIndent()

        assertEquals(
            """
            unfinished \(x + 1
            escaped \\(not math\\)
            [link](https://example.com/\(path\))
            paired ${'$'}x + 1${'$'}
            """.trimIndent(),
            normalizeMarkdownMathDelimiters(markdown),
        )
    }

    @Test
    fun reasoningSummaryRemovesMarkdownMarkersAndBlankLines() {
        assertEquals(
            "Analyzing assumptions · Calculating result",
            compactMarkdownSummary("**Analyzing assumptions**\n\n**Calculating result**"),
        )
    }
}
