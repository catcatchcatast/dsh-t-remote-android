package com.labteto.dshmobile.ui.screens.main

private val WINDOWS_DRIVE_RE = Regex("^[A-Za-z]:[/\\\\]")
private val SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private val TITLE_SUFFIX_RE = Regex("""^(.*?)(\s+(?:"[^"]*"|'[^']*'))$""")

/** A host file path is never interpreted as an Android path or an arbitrary external scheme. */
fun previewPath(value: String): String? {
    var raw = value.trim()
    if (raw.isEmpty() || raw.startsWith('#')) return null
    if (raw.startsWith('<')) {
        val close = raw.indexOf('>')
        raw = if (close > 0) raw.substring(1, close).trim() else raw.removePrefix("<").trim()
    } else {
        TITLE_SUFFIX_RE.matchEntire(raw)?.let { m ->
            raw = m.groupValues[1].trim()
        }
    }
    if (raw.isEmpty() || raw.startsWith('#')) return null
    if (raw.startsWith("file:", ignoreCase = true)) return normalizeFileUriPath(raw)
    if (WINDOWS_DRIVE_RE.containsMatchIn(raw)) {
        val clean = decodePercentSafe(raw.substringBefore('#').substringBefore('?')).trim()
        return clean.takeIf { it.isNotEmpty() }
    }
    if (SCHEME_RE.containsMatchIn(raw)) return null
    val clean = decodePercentSafe(raw.substringBefore('#')).trim()
    return clean.takeIf { it.isNotEmpty() }
}

private fun normalizeFileUriPath(uri: String): String? {
    val noAnchor = uri.substringBefore('#').substringBefore('?')
    var rest = noAnchor.substring(5) // strip "file:"
    if (rest.startsWith("//")) {
        rest = rest.substring(2)
        if (rest.startsWith("localhost/", ignoreCase = true) || rest.startsWith("localhost\\", ignoreCase = true)) {
            rest = rest.substring("localhost".length)
        } else if (!rest.startsWith("/") && !rest.startsWith("\\") && !Regex("^[A-Za-z](?::|%3[aA])[/\\\\]").containsMatchIn(rest)) {
            // Remote non-localhost host in file://other-host/... — fall back to platform parser if valid, else reject.
            val fallback = fileUriPath(noAnchor) ?: return null
            return stripLeadingWindowsSlash(fallback)
        }
    }
    val decoded = decodePercentSafe(rest).replace('\\', '/')
    val normalized = stripLeadingWindowsSlash(decoded)
    return normalized.takeIf { it.isNotBlank() }
}

private fun stripLeadingWindowsSlash(path: String): String {
    val win = Regex("^/+([A-Za-z]:/.*)$").matchEntire(path)
    if (win != null) return win.groupValues[1]
    return if (path.startsWith("//")) "/" + path.trimStart('/') else path
}

/** Decodes valid UTF-8 `%HH` sequences while leaving stray `%` characters intact. */
internal fun decodePercentSafe(input: String): String {
    if ('%' !in input) return input
    val out = StringBuilder(input.length)
    val bytes = ArrayList<Byte>()
    var i = 0
    fun flushBytes() {
        if (bytes.isNotEmpty()) {
            val arr = ByteArray(bytes.size) { bytes[it] }
            out.append(arr.decodeToString())
            bytes.clear()
        }
    }
    while (i < input.length) {
        if (input[i] == '%' && i + 2 < input.length) {
            val hi = hexDigit(input[i + 1])
            val lo = hexDigit(input[i + 2])
            if (hi >= 0 && lo >= 0) {
                bytes.add(((hi shl 4) or lo).toByte())
                i += 3
                continue
            }
        }
        flushBytes()
        out.append(input[i])
        i++
    }
    flushBytes()
    return out.toString()
}

private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

/** The decoded path of a `file://` URI, or null when it is not one the platform can read. */
internal expect fun fileUriPath(uri: String): String?
