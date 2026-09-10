/*
 * DSH T-remote conversation presentation state.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui.conversation

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue

internal enum class ConversationOverlay {
    NONE,
    ADD,
    MODEL,
    PERMISSION,
    STATUS,
    SESSION,
}

internal enum class ComposerPresentation {
    COMPACT,
    EXPANDED,
}

internal fun composerPresentation(
    focused: Boolean,
    hasDraft: Boolean,
    hasImages: Boolean,
    running: Boolean,
): ComposerPresentation = if (focused || hasDraft || hasImages || running) {
    ComposerPresentation.EXPANDED
} else {
    ComposerPresentation.COMPACT
}

/**
 * Applies a draft change coming from the ViewModel without disturbing an in-progress selection.
 * Background conversation refreshes repeatedly emit the same draft text; preserving the exact
 * [TextFieldValue] keeps the user's cursor and IME composition stable across those emissions.
 */
internal fun reconcileComposerFieldValue(
    current: TextFieldValue,
    externalText: String,
): TextFieldValue = if (current.text == externalText) {
    current
} else {
    TextFieldValue(externalText, selection = TextRange(externalText.length))
}

internal fun ConversationItem.UserMessage.isAwaitingServerReceipt(): Boolean = deliveryStatus == PromptDeliveryStatus.AWAITING_RECEIPT ||
    (deliveryStatus == null && eventType == "user/pending" && seq == null)

internal fun ConversationItem.UserMessage.hasUnknownDelivery(): Boolean = deliveryStatus == PromptDeliveryStatus.UNKNOWN

internal fun shouldShowModelProgress(isModelSelecting: Boolean): Boolean = isModelSelecting
