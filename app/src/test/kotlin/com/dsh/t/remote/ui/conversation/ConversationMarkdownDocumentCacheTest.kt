package com.dsh.t.remote.ui.conversation


import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The finalized-document cache must make Markdown re-entry a cache hit rather than starting the
 * renderer's asynchronous loading state again. The parser lambda is deliberately counted so this
 * test covers the actual re-entry seam, not only rendered text.
 */
class ConversationMarkdownDocumentCacheTest {
    private val cache = ConversationMarkdownParsedCache<Any>(maxEntries = 4, maxSourceChars = 1_024)

    @Test
    fun sameFinalMessageAndContentParsesOnceAndReusesDocument() = runTest {
        var parseCount = 0
        val parse = { source: String ->
            parseCount++
            assertTrueSourceIsNotBlank(source)
            Any()
        }

        val first = cache.getOrParse(
            messageId = "final-message",
            source = "# stable\n\nfinal answer",
            parse = parse,
        )
        val reentered = cache.getOrParse(
            messageId = "final-message",
            source = "# stable\n\nfinal answer",
            parse = parse,
        )

        assertEquals("re-entry must not parse the finalized document again", 1, parseCount)
        assertSame("re-entry must reuse the parsed document", first, reentered)
    }

    @Test
    fun contentRevisionParsesAgainForTheSameMessage() = runTest {
        var parseCount = 0
        val parse = { source: String ->
            parseCount++
            assertTrueSourceIsNotBlank(source)
            Any()
        }

        val first = cache.getOrParse(
            messageId = "final-message",
            source = "# answer v1",
            parse = parse,
        )
        val revised = cache.getOrParse(
            messageId = "final-message",
            source = "# answer v2",
            parse = parse,
        )

        assertEquals("a content revision must invalidate the old document", 2, parseCount)
        assertNotSame("a revised message must not reuse the old AST", first, revised)
    }

    private fun assertTrueSourceIsNotBlank(source: String) {
        require(source.isNotBlank())
    }
}
