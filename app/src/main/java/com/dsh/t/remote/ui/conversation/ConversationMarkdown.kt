package com.dsh.t.remote.ui.conversation

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import com.hrm.markdown.parser.MarkdownParser
import com.hrm.markdown.parser.ast.Document
import com.hrm.markdown.renderer.Markdown
import com.hrm.markdown.renderer.MarkdownConfig
import com.hrm.markdown.renderer.MarkdownTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI

/**
 * Native extended Markdown renderer for user and assistant messages.
 *
 * It covers CommonMark/GFM plus the math syntax emitted by DSH models. Alternate TeX delimiters
 * are normalized before parsing, while fenced and inline code remain byte-for-byte unchanged.
 * Rendering stays inside Compose; links are routed through the same explicit scheme allow-list.
 */
@Composable
internal fun ConversationMarkdown(
    text: String,
    modifier: Modifier = Modifier,
    isStreaming: Boolean = false,
    messageId: String = "anonymous",
) {
    if (text.isBlank()) return

    val normalized = remember(messageId, text) { ConversationMarkdownNormalizationCache.get(messageId, text) }
    val rendererRevision = if (isStreaming) {
        "$messageId:stream"
    } else {
        "$messageId:final:${normalized.length}:${normalized.hashCode()}"
    }
    val platformUriHandler = LocalUriHandler.current
    val safeUriHandler = remember(platformUriHandler) {
        object : UriHandler {
            override fun openUri(uri: String) {
                if (isSafeMarkdownUri(uri)) runCatching { platformUriHandler.openUri(uri) }
            }
        }
    }

    CompositionLocalProvider(LocalUriHandler provides safeUriHandler) {
        key(rendererRevision) {
            if (isStreaming) {
                Markdown(
                    markdown = normalized,
                    modifier = modifier,
                    theme = MarkdownTheme.dark(),
                    config = MarkdownConfig.LlmStreaming,
                    isStreaming = true,
                    enableScroll = false,
                    onLinkClick = safeUriHandler::openUri,
                )
            } else {
                val cached = remember(messageId, normalized) {
                    ConversationMarkdownDocumentCache.get(messageId, normalized)
                }
                val document by produceState<Document?>(cached, messageId, normalized) {
                    if (value == null) {
                        value = ConversationMarkdownDocumentCache.getOrParse(messageId, normalized) { source ->
                            withContext(Dispatchers.Default) { MarkdownParser().parse(source) }
                        }
                    }
                }
                if (document == null) {
                    Text(
                        text = markdownLoadingPreview(normalized.take(MARKDOWN_LOADING_PREVIEW_CHARS)),
                        modifier = modifier,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                } else {
                    Markdown(
                        document = checkNotNull(document),
                        modifier = modifier,
                        theme = MarkdownTheme.dark(),
                        enableScroll = false,
                        onLinkClick = safeUriHandler::openUri,
                    )
                }
            }
        }
    }
}

private const val MARKDOWN_LOADING_PREVIEW_CHARS = 600

internal object ConversationMarkdownNormalizationCache {
    private const val MAX_ENTRIES = 512
    private data class Entry(val source: String, val normalized: String)

    private val values = object : LinkedHashMap<String, Entry>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean = size > MAX_ENTRIES
    }

    fun get(messageId: String, text: String): String = synchronized(values) {
        values[messageId]?.takeIf { it.source == text }?.normalized
            ?: normalizeMarkdownMathDelimiters(text).also { values[messageId] = Entry(text, it) }
    }
}

/** Bounded AST cache so reopening a finalized message never starts the renderer parser again. */
internal object ConversationMarkdownDocumentCache {
    private val cache = ConversationMarkdownParsedCache<Document>(maxEntries = 64, maxSourceChars = 512 * 1024)

    fun get(messageId: String, source: String): Document? = cache.get(messageId, source)

    suspend fun getOrParse(messageId: String, source: String, parse: suspend (String) -> Document): Document = cache.getOrParse(messageId, source, parse)
}

/** Generic implementation keeps the cache policy testable without loading Android parser bytecode. */
internal class ConversationMarkdownParsedCache<T>(
    private val maxEntries: Int,
    private val maxSourceChars: Int,
) {
    private data class Revision(val messageId: String, val source: String)
    private data class Entry<T>(val source: String, val value: T)

    private val lock = Any()
    private val values = LinkedHashMap<String, Entry<T>>(maxEntries, 0.75f, true)
    private val inFlight = mutableMapOf<Revision, CompletableDeferred<T>>()
    private var cachedChars = 0

    fun get(messageId: String, source: String): T? = synchronized(lock) {
        values[messageId]?.takeIf { it.source == source }?.value
    }

    suspend fun getOrParse(
        messageId: String,
        source: String,
        parse: suspend (String) -> T,
    ): T {
        get(messageId, source)?.let { return it }
        val revision = Revision(messageId, source)
        val candidate = CompletableDeferred<T>()
        val existing = synchronized(lock) { inFlight.putIfAbsent(revision, candidate) }
        if (existing != null) return existing.await()

        try {
            val parsed = parse(source)
            synchronized(lock) {
                if (source.length <= maxSourceChars) {
                    values.remove(messageId)?.let { cachedChars -= it.source.length }
                    values[messageId] = Entry(source, parsed)
                    cachedChars += source.length
                    trimLocked()
                }
            }
            candidate.complete(parsed)
            return parsed
        } catch (cancelled: CancellationException) {
            candidate.cancel(cancelled)
            throw cancelled
        } catch (failure: Throwable) {
            candidate.completeExceptionally(failure)
            throw failure
        } finally {
            synchronized(lock) {
                if (inFlight[revision] === candidate) inFlight.remove(revision)
            }
        }
    }

    private fun trimLocked() {
        val iterator = values.entries.iterator()
        while ((values.size > maxEntries || cachedChars > maxSourceChars) && iterator.hasNext()) {
            cachedChars -= iterator.next().value.source.length
            iterator.remove()
        }
    }
}

internal fun isSafeMarkdownUri(value: String): Boolean = runCatching {
    when (URI(value).scheme?.lowercase()) {
        "http", "https", "mailto" -> true
        else -> false
    }
}.getOrDefault(false)
