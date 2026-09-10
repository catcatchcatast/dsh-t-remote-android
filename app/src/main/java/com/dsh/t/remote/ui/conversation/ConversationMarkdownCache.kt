package com.dsh.t.remote.ui.conversation

internal fun markdownLoadingPreview(text: String): String = text
    .lineSequence()
    .map { line ->
        val indentation = line.takeWhile(Char::isWhitespace)
        val content = line.drop(indentation.length)
        val normalized = when {
            content.startsWith("- ") -> "• ${content.drop(2)}"
            content.startsWith("* ") -> "• ${content.drop(2)}"
            else -> content
        }
        indentation + normalized
            .replace("**", "")
            .replace("`", "")
    }
    .joinToString("\n")

/** Converts the alternate TeX delimiters commonly emitted by LLMs to Markdown math syntax. */
internal fun normalizeMarkdownMathDelimiters(text: String): String {
    val eligible = markdownMathEligibility(text)
    val replacements = mutableMapOf<Int, String>()
    pairMathDelimiters(text, eligible, '(', ')', "\$", replacements)
    pairMathDelimiters(text, eligible, '[', ']', "\$\$", replacements)
    if (replacements.isEmpty()) return text
    return buildString(text.length) {
        var index = 0
        while (index < text.length) {
            val replacement = replacements[index]
            if (replacement != null) {
                append(replacement)
                index += 2
            } else {
                append(text[index++])
            }
        }
    }
}

private fun markdownMathEligibility(text: String): BooleanArray {
    val eligible = BooleanArray(text.length) { true }
    var fence: String? = null
    var lineStart = 0
    while (lineStart < text.length) {
        val lineEnd = text.indexOf('\n', lineStart).takeIf { it >= 0 } ?: text.length
        val line = text.substring(lineStart, lineEnd)
        val trimmed = line.trimStart()
        val marker = when {
            trimmed.startsWith("```") -> "```"
            trimmed.startsWith("~~~") -> "~~~"
            else -> null
        }
        if (marker != null) {
            fence = when {
                fence == null -> marker
                fence == marker -> null
                else -> fence
            }
            for (index in lineStart until lineEnd) eligible[index] = false
        } else if (fence != null) {
            for (index in lineStart until lineEnd) eligible[index] = false
        } else {
            markInlineCodeAndLinksIneligible(text, lineStart, lineEnd, eligible)
        }
        lineStart = lineEnd + 1
    }
    return eligible
}

private fun markInlineCodeAndLinksIneligible(
    text: String,
    start: Int,
    end: Int,
    eligible: BooleanArray,
) {
    var inlineCodeDelimiter = 0
    var index = start
    while (index < end) {
        if (text[index] == '`') {
            val delimiterStart = index
            while (index < end && text[index] == '`') index++
            val count = index - delimiterStart
            inlineCodeDelimiter = when {
                inlineCodeDelimiter == 0 -> count
                inlineCodeDelimiter == count -> 0
                else -> inlineCodeDelimiter
            }
            for (position in delimiterStart until index) eligible[position] = false
            continue
        }
        if (inlineCodeDelimiter != 0) {
            eligible[index++] = false
            continue
        }
        if (text[index] == ']' && index + 1 < end && text[index + 1] == '(') {
            var depth = 1
            var cursor = index + 2
            while (cursor < end && depth > 0) {
                when (text[cursor]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                eligible[cursor] = false
                cursor++
            }
            eligible[index + 1] = false
            index = cursor
            continue
        }
        index++
    }
}

private fun pairMathDelimiters(
    text: String,
    eligible: BooleanArray,
    opening: Char,
    closing: Char,
    replacement: String,
    replacements: MutableMap<Int, String>,
) {
    var openIndex: Int? = null
    var index = 0
    while (index + 1 < text.length) {
        if (
            eligible[index] && eligible[index + 1] && text[index] == '\\' &&
            !text.isEscapedBackslash(index)
        ) {
            when (text[index + 1]) {
                opening -> openIndex = index

                closing -> openIndex?.let { open ->
                    replacements[open] = replacement
                    replacements[index] = replacement
                    openIndex = null
                }
            }
        }
        index++
    }
}

private fun String.isEscapedBackslash(index: Int): Boolean {
    var preceding = 0
    var cursor = index - 1
    while (cursor >= 0 && this[cursor] == '\\') {
        preceding++
        cursor--
    }
    return preceding % 2 == 1
}

internal fun compactMarkdownSummary(text: String): String = markdownLoadingPreview(
    text.replace(Regex("\\*{4,}"), "\n"),
).lineSequence()
    .map(String::trim)
    .filter(String::isNotEmpty)
    .joinToString(" · ")
