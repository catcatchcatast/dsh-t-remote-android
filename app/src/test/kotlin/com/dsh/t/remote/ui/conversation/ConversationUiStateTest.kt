/*
 * DSH T-remote conversation presentation tests.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui.conversation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationUiStateTest {
    @Test
    fun compactOnlyWhenIdleAndEmpty() {
        assertEquals(
            ComposerPresentation.COMPACT,
            composerPresentation(focused = false, hasDraft = false, hasImages = false, running = false),
        )
    }

    @Test
    fun focusDraftImageOrRunningExpandsComposer() {
        listOf(
            composerPresentation(true, false, false, false),
            composerPresentation(false, true, false, false),
            composerPresentation(false, false, true, false),
            composerPresentation(false, false, false, true),
        ).forEach { assertEquals(ComposerPresentation.EXPANDED, it) }
    }

    @Test
    fun unchangedExternalDraftPreservesCursorSelection() {
        val current = TextFieldValue("abcd", selection = TextRange(2))

        val reconciled = reconcileComposerFieldValue(current, "abcd")

        assertSame(current, reconciled)
        assertEquals(TextRange(2), reconciled.selection)
    }

    @Test
    fun changedExternalDraftMovesCursorToEnd() {
        val reconciled = reconcileComposerFieldValue(
            TextFieldValue("old", selection = TextRange(1)),
            "restored",
        )

        assertEquals("restored", reconciled.text)
        assertEquals(TextRange(8), reconciled.selection)
    }

    @Test
    fun onlyOptimisticUserMessageShowsSendingReceipt() {
        val pending = ConversationItem.UserMessage(
            "local:1",
            "user/pending",
            null,
            "hello",
            deliveryStatus = PromptDeliveryStatus.AWAITING_RECEIPT,
        )
        val acknowledged = pending.copy(deliveryStatus = PromptDeliveryStatus.ACKNOWLEDGED)
        val unknown = pending.copy(deliveryStatus = PromptDeliveryStatus.UNKNOWN)
        val confirmed = ConversationItem.UserMessage("server:1", "user/message", 42L, "hello")

        assertTrue(pending.isAwaitingServerReceipt())
        assertFalse(acknowledged.isAwaitingServerReceipt())
        assertFalse(unknown.isAwaitingServerReceipt())
        assertTrue(unknown.hasUnknownDelivery())
        assertFalse(confirmed.isAwaitingServerReceipt())
    }

    @Test
    fun modelProgressOnlyMarksAnUnconfirmedSelection() {
        assertTrue(shouldShowModelProgress(isModelSelecting = true))
        assertFalse(shouldShowModelProgress(isModelSelecting = false))
    }
}
