package com.dsh.t.remote.ui.conversation

import com.dsh.t.remote.model.DshThinkingTranslationSegment

data class ThinkingProtectedRange(val start: Int, val end: Int, val text: String)

data class SegmentedThinking(
    val segments: List<DshThinkingTranslationSegment>,
    val protectedRanges: List<ThinkingProtectedRange>,
)

/** Deterministic Android port of the Host plugin's prose segmentation contract. */
object ThinkingTranslationSegmenter {
    private val protectedPatterns = listOf(
        Regex("```[\\s\\S]*?```"),
        Regex("`[^`\\r\\n]+`"),
        Regex("https?://[^\\s<>()]+"),
        Regex("\\b[A-Za-z]:\\\\(?:[^\\s<>:\"|?*]+\\\\)*[^\\s<>:\"|?*]+"),
        Regex("\\b[A-Z]{2,}[0-9]*\\b"),
        Regex("\\b[a-z][a-z0-9]*(?:[A-Z][A-Za-z0-9]*)+\\b"),
        Regex("\\b[A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+\\b"),
    )
    private val sentenceBoundary = Regex("(?:[.!?。！？]+|\\r?\\n+)")
    private val naturalLatinWord = Regex("\\b[A-Za-z][a-z]{2,}\\b")
    private val han = Regex("[\\u3400-\\u9FFF]")

    fun shouldTranslate(source: String): Boolean = !han.containsMatchIn(source) && naturalLatinWord.findAll(source).count() >= 2

    fun segment(source: String, maxChars: Int): SegmentedThinking {
        require(maxChars >= 16) { "maxChars must be at least 16" }
        val protected = collectProtectedRanges(source)
        val segments = mutableListOf<DshThinkingTranslationSegment>()
        var cursor = 0
        protected.forEach { range ->
            appendProse(source, cursor, range.start, maxChars, segments)
            cursor = range.end
        }
        appendProse(source, cursor, source.length, maxChars, segments)
        return SegmentedThinking(segments, protected)
    }

    fun rebuild(source: String, translations: List<DshThinkingTranslationSegment>): String {
        val ordered = translations.sortedBy { it.start }
        val output = StringBuilder()
        var cursor = 0
        ordered.forEach { segment ->
            require(segment.start >= cursor && segment.end in segment.start..source.length) {
                "translated ranges overlap or exceed source"
            }
            output.append(source, cursor, segment.start)
            output.append(segment.text)
            cursor = segment.end
        }
        output.append(source, cursor, source.length)
        return output.toString()
    }

    private fun collectProtectedRanges(source: String): List<ThinkingProtectedRange> {
        val candidates = protectedPatterns.flatMap { pattern ->
            pattern.findAll(source).map { match ->
                ThinkingProtectedRange(match.range.first, match.range.last + 1, match.value)
            }.toList()
        }.sortedWith(compareBy<ThinkingProtectedRange> { it.start }.thenByDescending { it.end })
        return buildList {
            candidates.forEach { candidate ->
                if (lastOrNull()?.end?.let { candidate.start < it } != true) add(candidate)
            }
        }
    }

    private fun appendProse(
        source: String,
        start: Int,
        end: Int,
        maxChars: Int,
        output: MutableList<DshThinkingTranslationSegment>,
    ) {
        var cursor = start
        while (cursor < end) {
            val remaining = source.substring(cursor, end)
            val take = nextSentenceEnd(remaining, maxChars) ?: fallbackEnd(remaining, maxChars)
            val text = remaining.substring(0, take)
            if (text.isNotBlank()) {
                output += DshThinkingTranslationSegment(output.size, cursor, cursor + text.length, text)
            }
            cursor += take.coerceAtLeast(1)
        }
    }

    private fun nextSentenceEnd(text: String, maxChars: Int): Int? {
        sentenceBoundary.findAll(text).forEach { match ->
            val end = match.range.last + 1
            if (end <= maxChars) return end
            return null
        }
        return text.length.takeIf { it <= maxChars }
    }

    private fun fallbackEnd(text: String, maxChars: Int): Int {
        val end = minOf(text.length, maxChars)
        val candidate = text.substring(0, end)
        val whitespace = maxOf(candidate.lastIndexOf(' '), candidate.lastIndexOf('\n'), candidate.lastIndexOf('\t'))
        return if (whitespace >= maxChars / 2) whitespace + 1 else end
    }
}
