/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.ui.conversation


import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshSessionRef
import kotlinx.coroutines.CancellationException
import org.connectbot.R

internal data class NarrativePage(val part: ConversationBodyPart, val chunkIndex: Int)

internal fun narrativePageCount(parts: List<ConversationBodyPart>): Int = parts.sumOf { it.cachedBody?.chunkCount ?: 1 }

internal fun narrativePage(parts: List<ConversationBodyPart>, page: Int): NarrativePage {
    require(page >= 0)
    var remaining = page
    for (part in parts) {
        val count = part.cachedBody?.chunkCount ?: 1
        if (remaining < count) return NarrativePage(part, remaining)
        remaining -= count
    }
    error("narrative page is out of range")
}

/** One bounded local page is decoded and rendered; the complete body remains encrypted on disk. */
@Composable
internal fun CachedConversationBody(
    text: String,
    parts: List<ConversationBodyPart>,
    session: DshSessionRef,
    messageId: String,
    readChunk: suspend (DshSessionRef, DshCachedTextBody, Int) -> String,
    isStreaming: Boolean = false,
    onReadableBodyDraw: (() -> Unit)? = null,
) {
    if (parts.isEmpty()) {
        ConversationMarkdown(
            text,
            modifier = Modifier.reportReadableBodyDraw(text, onReadableBodyDraw),
            messageId = messageId,
            isStreaming = isStreaming,
        )
        return
    }
    val pageCount = remember(parts) { narrativePageCount(parts) }
    var selectedPage by rememberSaveable(session.hostId.value, session.sessionId, messageId, parts.map { it.cachedBody }) { mutableIntStateOf(0) }
    val pageIndex = selectedPage.coerceIn(0, pageCount - 1)
    val page = remember(parts, pageIndex) { narrativePage(parts, pageIndex) }
    var retry by remember { mutableIntStateOf(0) }
    val snippet = page.part.text.takeIf { it.isNotBlank() }
    var content by remember(session, page) { mutableStateOf(snippet) }
    var failed by remember(session, page) { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val currentReadChunk by rememberUpdatedState(readChunk)
    LaunchedEffect(session, page, retry) {
        content = snippet
        failed = false
        val cachedBody = page.part.cachedBody ?: run {
            content = page.part.text
            return@LaunchedEffect
        }
        try {
            val fullBody = currentReadChunk(session, cachedBody, page.chunkIndex)
            content = fullBody.takeIf { it.isNotBlank() } ?: snippet.orEmpty()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
            content = snippet
        }
    }
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.dsh_body_cached_page, pageIndex + 1, pageCount),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when {
            content != null -> {
                ConversationMarkdown(
                    content.orEmpty(),
                    modifier = Modifier.reportReadableBodyDraw(content, onReadableBodyDraw),
                    messageId = "$messageId:page:$pageIndex",
                )
                if (failed) {
                    Text(stringResource(R.string.dsh_body_cache_unavailable), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { retry++ }) { Text(stringResource(R.string.dsh_body_retry)) }
                }
            }

            failed -> {
                Text(stringResource(R.string.dsh_body_cache_unavailable), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = { retry++ }) { Text(stringResource(R.string.dsh_body_retry)) }
            }

            else -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
            IconButton(onClick = { selectedPage = pageIndex - 1 }, enabled = pageIndex > 0) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, stringResource(R.string.dsh_body_previous))
            }
            IconButton(onClick = { selectedPage = pageIndex + 1 }, enabled = pageIndex + 1 < pageCount) {
                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, stringResource(R.string.dsh_body_next))
            }
            IconButton(onClick = { content?.let { clipboard.setText(AnnotatedString(it)) } }, enabled = content != null) {
                Icon(Icons.Outlined.ContentCopy, stringResource(R.string.dsh_body_copy_page))
            }
        }
    }
}

private fun Modifier.reportReadableBodyDraw(
    text: String?,
    onReadableBodyDraw: (() -> Unit)?,
): Modifier = if (text.isNullOrBlank() || onReadableBodyDraw == null) {
    this
} else {
    drawWithContent {
        drawContent()
        onReadableBodyDraw()
    }
}
