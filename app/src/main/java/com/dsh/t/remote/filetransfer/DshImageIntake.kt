package com.dsh.t.remote.filetransfer

import org.json.JSONObject
import java.util.Locale

/**
 * Host-provided policy for turning a picked image into a visual prompt attachment.
 *
 * This is deliberately separate from [FileTransferDescription]: the latter describes the
 * lossless file upload path, while this policy describes the smaller, model-facing image path.
 */
data class DshImageIntakeTarget(
    val maxImageBytes: Int,
    val maxImagesPerMessage: Int,
    val maxMessageImageBytes: Int,
    val maxImagePixels: Long,
    val maxImageDimension: Int,
) {
    init {
        require(maxImageBytes > 0) { "image target byte limit must be positive" }
        require(maxImagesPerMessage > 0) { "image target count limit must be positive" }
        require(maxMessageImageBytes >= maxImageBytes) {
            "image message byte limit must cover one image"
        }
        require(maxImagePixels > 0) { "image target pixel limit must be positive" }
        require(maxImageDimension > 0) { "image target dimension limit must be positive" }
    }
}

data class DshImageIntakePolicy(
    val version: Int,
    val mode: String,
    val modelAcceptsImages: Boolean,
    val acceptedMediaTypes: Set<String>,
    val sourceMaxMessageBytes: Long,
    val sourceMaxDimension: Int,
    val target: DshImageIntakeTarget,
    val policyFingerprint: String,
) {
    init {
        require(version == 1) { "unsupported image intake version" }
        require(mode == "auto-fit") { "unsupported image intake mode" }
        require(sourceMaxMessageBytes > 0) { "image source byte limit must be positive" }
        require(sourceMaxDimension > 0) { "image source dimension limit must be positive" }
        require(!modelAcceptsImages || acceptedMediaTypes.isNotEmpty()) {
            "an image-capable policy must accept at least one media type"
        }
        require(policyFingerprint.isNotBlank()) { "image policy fingerprint must not be blank" }
        require(sourceMaxMessageBytes >= target.maxMessageImageBytes) {
            "image source byte limit must cover target message limit"
        }
        require(sourceMaxDimension >= target.maxImageDimension) {
            "image source dimension limit must cover target dimension limit"
        }
    }
}

/** Parses the optional field without making an old Host incompatible. */
internal fun JSONObject.parseImageIntakeOrNull(): DshImageIntakePolicy? = runCatching {
    val target = getJSONObject("target")
    val accepted = getJSONArray("acceptedMediaTypes")
        .let { values ->
            buildSet {
                for (index in 0 until values.length()) {
                    values.optString(index)
                        .trim()
                        .lowercase(Locale.ROOT)
                        .takeIf { it.startsWith("image/") }
                        ?.let(::add)
                }
            }
        }
    val version = getInt("version")
    val mode = getString("mode")
    val fingerprint = getString("policyFingerprint").trim()
    DshImageIntakePolicy(
        version = version,
        mode = mode,
        // An empty allow-list always means deny-all, never "use client defaults".
        modelAcceptsImages = getBoolean("modelAcceptsImages") && accepted.isNotEmpty(),
        acceptedMediaTypes = accepted,
        sourceMaxMessageBytes = getLong("sourceMaxMessageBytes"),
        sourceMaxDimension = getInt("sourceMaxDimension"),
        target = DshImageIntakeTarget(
            maxImageBytes = target.getInt("maxImageBytes"),
            maxImagesPerMessage = target.getInt("maxImagesPerMessage"),
            maxMessageImageBytes = target.getInt("maxMessageImageBytes"),
            maxImagePixels = target.getLong("maxImagePixels"),
            maxImageDimension = target.getInt("maxImageDimension"),
        ),
        policyFingerprint = fingerprint,
    )
}.getOrNull()
