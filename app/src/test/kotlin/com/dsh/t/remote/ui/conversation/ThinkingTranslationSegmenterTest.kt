package com.dsh.t.remote.ui.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingTranslationSegmenterTest {
    @Test
    fun protectsTechnicalLiteralsAndRebuildsTranslatedProse() {
        val source = "Planning HostSessionRef at C:\\work\\file.ts with FFT."
        val segmented = ThinkingTranslationSegmenter.segment(source, 64)

        assertTrue(segmented.protectedRanges.any { it.text == "HostSessionRef" })
        assertTrue(segmented.protectedRanges.any { it.text == "C:\\work\\file.ts" })
        assertTrue(segmented.protectedRanges.any { it.text == "FFT" })
        val translated = segmented.segments.map { it.copy(text = "中文") }
        val rebuilt = ThinkingTranslationSegmenter.rebuild(source, translated)
        assertTrue(rebuilt.contains("HostSessionRef"))
        assertTrue(rebuilt.contains("C:\\work\\file.ts"))
        assertTrue(rebuilt.contains("FFT"))
    }

    @Test
    fun translatesNaturalEnglishButNotChineseOrIdentifiers() {
        assertTrue(ThinkingTranslationSegmenter.shouldTranslate("Planning sandbox permission escalation"))
        assertFalse(ThinkingTranslationSegmenter.shouldTranslate("规划沙箱权限升级"))
        assertFalse(ThinkingTranslationSegmenter.shouldTranslate("HostSessionRef"))
    }

    @Test
    fun segmentsUseExactUtf16SourceRanges() {
        val source = "Planning first step. Designing second step."
        val segments = ThinkingTranslationSegmenter.segment(source, 24).segments

        assertTrue(segments.size >= 2)
        segments.forEach { segment ->
            assertEquals(segment.text, source.substring(segment.start, segment.end))
        }
    }
}
