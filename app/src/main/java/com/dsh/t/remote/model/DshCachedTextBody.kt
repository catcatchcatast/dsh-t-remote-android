/*
 * DSH T-remote: local marker for an encrypted, paged text body.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.model


import org.json.JSONObject

/** Trusted local metadata for one encrypted v3 text body. */
data class DshCachedTextBody(
    val ref: DshDetailsRef,
    val chunkCount: Int,
    val totalBytes: Int,
) {
    init {
        require(chunkCount > 0) { "cached text chunk count must be positive" }
        require(totalBytes >= 0) { "cached text byte count must not be negative" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("seq", ref.seq)
        .put("version", ref.version)
        .apply { ref.field?.let { put("field", it) } }
        .apply { ref.historyEpoch?.let { put("historyEpoch", it) } }
        .put("chunkCount", chunkCount)
        .put("totalBytes", totalBytes)

    companion object {
        fun fromJson(value: JSONObject): DshCachedTextBody? = runCatching {
            val seq = value.requiredLong("seq")
            val version = value.requiredInt("version")
            val field = value.optionalField()
            val historyEpoch = value.optionalHistoryEpoch()
            val chunkCount = value.requiredInt("chunkCount")
            val totalBytes = value.requiredInt("totalBytes")
            require(seq >= 0L) { "cached text sequence must not be negative" }
            require(version >= 0) { "cached text version must not be negative" }
            require(chunkCount > 0) { "cached text chunk count must be positive" }
            require(totalBytes >= 0) { "cached text byte count must not be negative" }
            DshCachedTextBody(
                ref = DshDetailsRef(seq, version, field, historyEpoch),
                chunkCount = chunkCount,
                totalBytes = totalBytes,
            )
        }.getOrNull()

        private fun JSONObject.requiredLong(key: String): Long {
            if (!has(key) || isNull(key)) error("cached text field is missing: $key")
            return when (val value = opt(key)) {
                is Byte, is Short, is Int, is Long -> (value as Number).toLong()
                else -> error("cached text field is not an integer: $key")
            }
        }

        private fun JSONObject.requiredInt(key: String): Int {
            if (!has(key) || isNull(key)) error("cached text field is missing: $key")
            val value = when (val item = opt(key)) {
                is Byte, is Short, is Int, is Long -> (item as Number).toLong()
                else -> error("cached text field is not an integer: $key")
            }
            require(value >= Int.MIN_VALUE.toLong() && value <= Int.MAX_VALUE.toLong()) {
                "cached text integer is out of range: $key"
            }
            return value.toInt()
        }

        private fun JSONObject.optionalField(): String? {
            if (!has("field") || isNull("field")) return null
            return (opt("field") as? String)
                ?.takeIf { it.isNotBlank() }
                ?: error("cached text field is invalid: field")
        }

        private fun JSONObject.optionalHistoryEpoch(): String? {
            if (!has("historyEpoch") || isNull("historyEpoch")) return null
            return (opt("historyEpoch") as? String)
                ?.takeIf { it.isNotBlank() }
                ?: error("cached text field is invalid: historyEpoch")
        }
    }
}
