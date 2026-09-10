/*
 * DSH T-remote: resumable binary file upload client.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.filetransfer

import com.dsh.t.remote.dsh.HttpTransportResponse
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.OutputStream
import java.security.MessageDigest

/** Exact request-body seam used by both the loopback implementation and JVM protocol tests. */
interface FileTransferRequestBody {
    val contentLength: Long

    fun writeTo(output: OutputStream)
}

/** Binary HTTP is deliberately separate from the JSON-only DSH RPC transport. */
interface FileTransferTransport {
    suspend fun execute(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: FileTransferRequestBody? = null,
    ): HttpTransportResponse

    /** Streams a bounded binary response directly to [output] instead of decoding it as text. */
    suspend fun executeTo(
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        output: OutputStream,
    ): FileTransferStreamResponse = throw UnsupportedOperationException("binary response streaming is unavailable")
}

data class FileTransferStreamResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val bytesWritten: Long,
    val errorBody: String? = null,
)

class FileTransferHttpException(
    message: String,
    val statusCode: Int? = null,
    cause: Throwable? = null,
    val reasonCode: String = "transport",
) : Exception(message, cause)

enum class AttachmentHandling {
    IMAGE,
    READABLE,
    GENERIC,
}

data class FileTransferDescription(
    val protocolVersion: Int,
    val enabled: Boolean,
    val chunkSize: Int,
    val maxFileBytes: Long,
    /** Optional model-facing image policy exposed by newer Hosts. */
    val imageIntake: DshImageIntakePolicy? = null,
)

data class FileTransferInitRequest(
    val fileName: String,
    val mediaType: String?,
    val totalBytes: Long,
)

data class FileTransferTransfer(
    val uploadId: String,
    val confirmedOffset: Long,
    val chunkSize: Int,
    val maxFileBytes: Long,
)

data class FileTransferStatus(
    val uploadId: String,
    val confirmedOffset: Long,
)

data class FileTransferCommitResult(
    val path: String,
    val handling: AttachmentHandling,
    val sha256: String?,
    val genericPrompt: String? = null,
)

/**
 * Client for the non-RPC `file-transfer-v2` endpoint family.
 *
 * This class never encodes file bytes as JSON/Base64. A caller supplies one bounded byte chunk
 * to [patchChunk], which becomes the HTTP request body unchanged.
 */
class DshFileTransferV2Client(
    private val transport: FileTransferTransport,
) {
    suspend fun describe(sessionId: String): FileTransferDescription {
        val response = request("GET", DESCRIBE_PATH, sessionId)
        val json = jsonResponse(response, "upload description")
        val version = json.intAny("protocolVersion", "version")
            ?: json.stringAny("protocol")?.takeIf { it == "file-transfer-v2" }?.let { 2 }
            ?: throw protocol("missing protocol version")
        val chunkSize = json.longAny("chunkSize", "chunkSizeBytes", "chunkBytes")?.toInt()
            ?: DEFAULT_CHUNK_SIZE
        val maxBytes = json.longAny("maxFileBytes", "maxBytes") ?: DEFAULT_MAX_FILE_BYTES
        if (version < 2 || chunkSize != DEFAULT_CHUNK_SIZE || maxBytes <= 0) {
            throw protocol("unsupported file-transfer-v2 description")
        }
        val imageIntakeJson = json.optJSONObject("imageIntake")
        val imageIntake = imageIntakeJson?.parseImageIntakeOrNull()
        if (imageIntakeJson != null && imageIntake == null) {
            throw protocol("unsupported image intake description")
        }
        return FileTransferDescription(
            protocolVersion = version,
            enabled = json.booleanAny("enabled") ?: true,
            chunkSize = chunkSize,
            maxFileBytes = maxBytes,
            imageIntake = imageIntake,
        )
    }

    suspend fun createTransfer(
        sessionId: String,
        request: FileTransferInitRequest,
    ): FileTransferTransfer {
        require(request.fileName.isNotBlank()) { "file name must not be blank" }
        require(request.totalBytes in 0..DEFAULT_MAX_FILE_BYTES) { "file size is invalid" }
        val payload = JSONObject()
            .put("fileName", request.fileName)
            // `name` is accepted by the web implementation shipped before the final v2 naming.
            .put("name", request.fileName)
            .put("size", request.totalBytes)
            .apply { request.mediaType?.takeIf { it.isNotBlank() }?.let { put("mediaType", it) } }
            .toString()
        val response = request(
            method = "POST",
            path = TRANSFERS_PATH,
            sessionId = sessionId,
            headers = mapOf("Content-Type" to "application/json"),
            body = Utf8RequestBody(payload),
        )
        return decodeTransfer(jsonResponse(response, "upload initialization"))
    }

    suspend fun transferStatus(
        sessionId: String,
        uploadId: String,
    ): FileTransferStatus {
        val response = request("GET", transferPath(uploadId), sessionId)
        val json = jsonResponse(response, "upload status")
        return FileTransferStatus(
            uploadId = json.stringAny("uploadId", "id") ?: uploadId,
            confirmedOffset = json.longAny("offset", "confirmedOffset", "nextOffset")
                ?: throw protocol("missing upload offset"),
        )
    }

    suspend fun patchChunk(
        sessionId: String,
        uploadId: String,
        offset: Long,
        bytes: ByteArray,
    ): FileTransferStatus {
        require(offset >= 0) { "upload offset must not be negative" }
        require(bytes.size <= DEFAULT_CHUNK_SIZE) { "upload chunk exceeds 4 MiB" }
        val response = request(
            method = "PATCH",
            path = transferPath(uploadId),
            sessionId = sessionId,
            headers = mapOf(
                "Content-Type" to "application/offset+octet-stream",
                "Upload-Offset" to offset.toString(),
                "X-Chunk-SHA256" to sha256(bytes),
            ),
            body = ByteArrayRequestBody(bytes),
        )
        if (response.body.isBlank()) return FileTransferStatus(uploadId, offset + bytes.size)
        val json = jsonResponse(response, "upload chunk")
        return FileTransferStatus(
            uploadId = json.stringAny("uploadId", "id") ?: uploadId,
            confirmedOffset = json.longAny("offset", "confirmedOffset", "nextOffset") ?: offset + bytes.size,
        )
    }

    suspend fun commitTransfer(
        sessionId: String,
        uploadId: String,
        sha256: String?,
    ): FileTransferCommitResult {
        val payload = JSONObject().apply {
            sha256?.takeIf { it.isNotBlank() }?.let { put("sha256", it) }
        }.toString()
        val response = request(
            method = "POST",
            path = "${transferPath(uploadId)}/commit",
            sessionId = sessionId,
            headers = mapOf("Content-Type" to "application/json"),
            body = Utf8RequestBody(payload),
        )
        val json = jsonResponse(response, "upload commit")
        val handling = json.stringAny("handling", "attachmentHandling")
            ?.toAttachmentHandling()
            ?: AttachmentHandling.GENERIC
        return FileTransferCommitResult(
            path = json.stringAny("attachmentPath", "relativePath", "path")
                ?: throw protocol("missing committed attachment path"),
            handling = handling,
            sha256 = json.stringAny("sha256", "checksum"),
            genericPrompt = json.stringAny("genericPrompt", "hint"),
        )
    }

    suspend fun deleteTransfer(sessionId: String, uploadId: String) {
        request("DELETE", transferPath(uploadId), sessionId)
    }

    private suspend fun request(
        method: String,
        path: String,
        sessionId: String,
        headers: Map<String, String> = emptyMap(),
        body: FileTransferRequestBody? = null,
    ): HttpTransportResponse {
        require(sessionId.isNotBlank()) { "session id must not be blank" }
        val response = try {
            transport.execute(
                method = method,
                path = path,
                headers = mapOf("X-Session-ID" to sessionId) + headers,
                body = body,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: FileTransferHttpException) {
            throw error
        } catch (error: Throwable) {
            throw FileTransferHttpException(
                error.message ?: "file transfer request failed",
                cause = error,
                reasonCode = "transport",
            )
        }
        if (response.statusCode !in 200..299) {
            throw FileTransferHttpException(
                message = "file transfer request failed with HTTP ${response.statusCode}",
                statusCode = response.statusCode,
                reasonCode = "http",
            )
        }
        return response
    }

    private fun decodeTransfer(json: JSONObject): FileTransferTransfer {
        val uploadId = json.stringAny("uploadId", "id") ?: throw protocol("missing upload id")
        return FileTransferTransfer(
            uploadId = uploadId,
            confirmedOffset = json.longAny("offset", "confirmedOffset", "nextOffset") ?: 0,
            chunkSize = json.longAny("chunkSize", "chunkSizeBytes")?.toInt() ?: DEFAULT_CHUNK_SIZE,
            maxFileBytes = json.longAny("maxFileBytes", "maxBytes") ?: DEFAULT_MAX_FILE_BYTES,
        )
    }

    private fun jsonResponse(response: HttpTransportResponse, context: String): JSONObject = try {
        JSONObject(response.body)
    } catch (error: Throwable) {
        throw FileTransferHttpException(
            "invalid $context response",
            statusCode = response.statusCode,
            cause = error,
            reasonCode = "protocol",
        )
    }

    private fun transferPath(uploadId: String): String {
        require(uploadId.matches(UPLOAD_ID)) { "upload id is invalid" }
        return "$TRANSFERS_PATH/$uploadId"
    }

    private fun protocol(message: String): FileTransferHttpException = FileTransferHttpException(message, reasonCode = "protocol")

    private companion object {
        const val DESCRIBE_PATH = "/api/upload/v2/describe"
        const val TRANSFERS_PATH = "/api/upload/v2/transfers"
        const val DEFAULT_CHUNK_SIZE = 4 * 1024 * 1024
        const val DEFAULT_MAX_FILE_BYTES = 1024L * 1024 * 1024
        val UPLOAD_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
    }
}

private class Utf8RequestBody(
    private val value: String,
) : FileTransferRequestBody {
    private val bytes = value.toByteArray(Charsets.UTF_8)

    override val contentLength: Long = bytes.size.toLong()

    override fun writeTo(output: OutputStream) = output.write(bytes)
}

private class ByteArrayRequestBody(
    private val bytes: ByteArray,
) : FileTransferRequestBody {
    override val contentLength: Long = bytes.size.toLong()

    override fun writeTo(output: OutputStream) = output.write(bytes)
}

private fun JSONObject.stringAny(vararg names: String): String? = names.asSequence()
    .mapNotNull { name -> optString(name).takeIf { it.isNotBlank() } }
    .firstOrNull()

private fun JSONObject.longAny(vararg names: String): Long? = names.asSequence()
    .firstNotNullOfOrNull { name ->
        if (!has(name) || isNull(name)) null else optLong(name, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE }
    }

private fun JSONObject.intAny(vararg names: String): Int? = longAny(*names)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

private fun JSONObject.booleanAny(vararg names: String): Boolean? = names.asSequence()
    .firstNotNullOfOrNull { name -> if (!has(name) || isNull(name)) null else optBoolean(name) }

private fun String.toAttachmentHandling(): AttachmentHandling = when (lowercase()) {
    "image" -> AttachmentHandling.IMAGE
    "readable", "text", "document" -> AttachmentHandling.READABLE
    else -> AttachmentHandling.GENERIC
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString(separator = "") { byte -> "%02x".format(byte) }
