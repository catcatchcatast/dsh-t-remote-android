package com.dsh.t.remote.model

/** Capability reported by the optional Host-side Thinking translation plugin. */
data class DshThinkingTranslationDescription(
    val protocolVersion: Int,
    val enabled: Boolean,
    val targetLanguage: String,
    val providerFingerprint: String,
    val maxSegmentChars: Int,
    val maxSegments: Int,
)

/** Stable source identity used to reject stale asynchronous translations. */
data class DshThinkingTranslationRef(
    val sessionId: String,
    val turn: Int,
    val step: Int,
    val blockIndex: Int,
    val anchorSeq: Long,
    val throughSeq: Long,
    val sourceRevision: Int,
    val sourceHash: String,
)

data class DshThinkingTranslationSegment(
    val index: Int,
    val start: Int,
    val end: Int,
    val text: String,
)

data class DshThinkingTranslationRequest(
    val reference: DshThinkingTranslationRef,
    val targetLanguage: String,
    val segments: List<DshThinkingTranslationSegment>,
)

data class DshThinkingTranslationProjection(
    val reference: DshThinkingTranslationRef,
    val targetLanguage: String,
    val providerFingerprint: String,
    val translations: List<DshThinkingTranslationSegment>,
    val cacheHit: Boolean,
)
