/*
 * DSH T-remote: native remote file browser and bidirectional transfer protocol.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.filetransfer

import com.dsh.t.remote.dsh.HttpTransportResponse
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.security.MessageDigest

enum class DshBrowserEntryKind {
    FILE,
    DIRECTORY,
    SYMLINK,
    OTHER,
}

enum class DshFileConflictPolicy(val wireValue: String) {
    ERROR("error"),
    OVERWRITE("overwrite"),
    KEEP_BOTH("keep-both"),
    SKIP("skip"),
}

enum class DshBrowserTransferDirection(val wireValue: String) {
    UPLOAD("upload"),
    DOWNLOAD("download"),
}

data class DshFileBrowserDescription(
    val protocolVersion: Int,
    val platform: String,
    val permissionScope: String,
    /** Operating-system account that runs the DSH process; absent on pre-field servers. */
    val processUser: String?,
    val workspacePath: String,
    val homePath: String,
    val maxFileBytes: Long,
    val chunkBytes: Int,
    val canList: Boolean,
    val canCreateDirectory: Boolean,
    val canRename: Boolean,
    val canDelete: Boolean,
    val canUpload: Boolean,
    val canDownload: Boolean,
    val canCreateManifest: Boolean,
)

data class DshFileBrowserEntry(
    val name: String,
    val path: String,
    val kind: DshBrowserEntryKind,
    val size: Long?,
    val modifiedAt: Long,
    val readable: Boolean,
    val writable: Boolean,
    val transferable: Boolean,
)

data class DshFileBrowserListing(
    val path: String,
    val parentPath: String?,
    val entries: List<DshFileBrowserEntry>,
    val nextCursor: Int?,
    val totalEntries: Int,
)

data class DshDeletePreparation(
    val confirmationToken: String,
    val expiresAt: Long,
    val count: Int,
    val containsDirectories: Boolean,
)

data class DshRemoteManifest(
    val manifestId: String,
    val rootPath: String,
    val rootName: String,
    val entryCount: Int,
    val totalBytes: Long,
    val skippedSymlinks: Int,
)

data class DshRemoteManifestEntry(
    val relativePath: String,
    val path: String,
    val kind: DshBrowserEntryKind,
    val size: Long?,
    val modifiedAt: Long,
    val transferable: Boolean,
)

data class DshRemoteManifestPage(
    val manifest: DshRemoteManifest,
    val entries: List<DshRemoteManifestEntry>,
    val nextCursor: Int?,
)

data class DshBrowserTransfer(
    val transferId: String,
    val direction: DshBrowserTransferDirection,
    val status: String,
    val size: Long,
    val confirmedOffset: Long,
    val chunkBytes: Int,
    val maxFileBytes: Long,
    val sha256: String?,
    val sourcePath: String?,
    val destinationPath: String?,
)

class DshFileBrowserV1Client(
    private val transport: FileTransferTransport,
) {
    suspend fun describe(sessionId: String): DshFileBrowserDescription {
        val json = requestJson("GET", DESCRIBE_PATH, sessionId)
        if (json.optString("protocol") != "file-browser-v1" || json.optInt("protocolVersion") != 1) {
            throw protocol("unsupported file-browser protocol")
        }
        val capabilities = json.optJSONObject("capabilities") ?: JSONObject()
        val chunkBytes = json.optLong("chunkBytes", DEFAULT_CHUNK_BYTES.toLong()).toInt()
        val maxFileBytes = json.optLong("maxFileBytes", DEFAULT_MAX_FILE_BYTES)
        if (chunkBytes !in 1..DEFAULT_CHUNK_BYTES || maxFileBytes !in 1..DEFAULT_MAX_FILE_BYTES) {
            throw protocol("invalid file-browser limits")
        }
        return DshFileBrowserDescription(
            protocolVersion = 1,
            platform = json.requiredString("platform"),
            permissionScope = json.requiredString("permissionScope"),
            processUser = json.optionalString("processUser"),
            workspacePath = json.requiredString("workspacePath"),
            homePath = json.requiredString("homePath"),
            maxFileBytes = maxFileBytes,
            chunkBytes = chunkBytes,
            canList = capabilities.optBoolean("list"),
            canCreateDirectory = capabilities.optBoolean("mkdir"),
            canRename = capabilities.optBoolean("rename"),
            canDelete = capabilities.optBoolean("permanentDelete"),
            canUpload = capabilities.optBoolean("upload"),
            canDownload = capabilities.optBoolean("download"),
            canCreateManifest = capabilities.optBoolean("recursiveManifest"),
        )
    }

    suspend fun list(
        sessionId: String,
        path: String,
        cursor: Int = 0,
        limit: Int = 200,
    ): DshFileBrowserListing {
        val json = requestJson(
            "POST",
            LIST_PATH,
            sessionId,
            JSONObject().put("path", path).put("cursor", cursor).put("limit", limit),
        )
        return DshFileBrowserListing(
            path = json.requiredString("path"),
            parentPath = json.optionalString("parentPath"),
            entries = json.optJSONArray("entries").toBrowserEntries(),
            nextCursor = json.optionalInt("nextCursor"),
            totalEntries = json.optInt("totalEntries"),
        )
    }

    suspend fun stat(sessionId: String, path: String): DshFileBrowserEntry = requestJson("POST", STAT_PATH, sessionId, JSONObject().put("path", path)).toBrowserEntry()

    suspend fun createDirectory(sessionId: String, parentPath: String, name: String): DshFileBrowserEntry = requestJson(
        "POST",
        MKDIR_PATH,
        sessionId,
        JSONObject().put("parentPath", parentPath).put("name", name),
    ).toBrowserEntry()

    suspend fun rename(sessionId: String, path: String, name: String): DshFileBrowserEntry = requestJson(
        "POST",
        RENAME_PATH,
        sessionId,
        JSONObject().put("path", path).put("name", name),
    ).toBrowserEntry()

    suspend fun prepareDelete(sessionId: String, paths: List<String>): DshDeletePreparation {
        require(paths.isNotEmpty()) { "delete paths must not be empty" }
        val json = requestJson("POST", DELETE_PREPARE_PATH, sessionId, JSONObject().put("paths", JSONArray(paths)))
        return DshDeletePreparation(
            confirmationToken = json.requiredString("confirmationToken"),
            expiresAt = json.optLong("expiresAt"),
            count = json.optInt("count"),
            containsDirectories = json.optBoolean("containsDirectories"),
        )
    }

    suspend fun commitDelete(sessionId: String, confirmationToken: String) {
        requestJson(
            "POST",
            DELETE_COMMIT_PATH,
            sessionId,
            JSONObject().put("confirmationToken", confirmationToken),
        )
    }

    suspend fun createManifest(sessionId: String, path: String): DshRemoteManifest = requestJson("POST", MANIFESTS_PATH, sessionId, JSONObject().put("path", path)).toManifest()

    suspend fun manifestPage(
        sessionId: String,
        manifestId: String,
        cursor: Int = 0,
        limit: Int = 200,
    ): DshRemoteManifestPage {
        requireSafeId(manifestId)
        val json = requestJson(
            "GET",
            "$MANIFESTS_PATH/$manifestId?cursor=$cursor&limit=$limit",
            sessionId,
        )
        return DshRemoteManifestPage(
            manifest = json.toManifest(),
            entries = json.optJSONArray("entries").toManifestEntries(),
            nextCursor = json.optionalInt("nextCursor"),
        )
    }

    suspend fun deleteManifest(sessionId: String, manifestId: String) {
        requireSafeId(manifestId)
        request("DELETE", "$MANIFESTS_PATH/$manifestId", sessionId)
    }

    suspend fun createUpload(
        sessionId: String,
        destinationDirectory: String,
        fileName: String,
        size: Long,
        conflictPolicy: DshFileConflictPolicy,
    ): DshBrowserTransfer = requestJson(
        "POST",
        TRANSFERS_PATH,
        sessionId,
        JSONObject()
            .put("direction", "upload")
            .put("destinationDirectory", destinationDirectory)
            .put("fileName", fileName)
            .put("size", size)
            .put("conflictPolicy", conflictPolicy.wireValue),
    ).toTransfer()

    suspend fun createDownload(sessionId: String, sourcePath: String): DshBrowserTransfer = requestJson(
        "POST",
        TRANSFERS_PATH,
        sessionId,
        JSONObject().put("direction", "download").put("sourcePath", sourcePath),
    ).toTransfer()

    suspend fun transferStatus(sessionId: String, transferId: String): DshBrowserTransfer {
        requireSafeId(transferId)
        return requestJson("GET", "$TRANSFERS_PATH/$transferId", sessionId).toTransfer()
    }

    suspend fun patchUpload(
        sessionId: String,
        transferId: String,
        offset: Long,
        bytes: ByteArray,
    ): DshBrowserTransfer {
        requireSafeId(transferId)
        require(bytes.size <= DEFAULT_CHUNK_BYTES) { "chunk exceeds 4 MiB" }
        return requestJson(
            "PATCH",
            "$TRANSFERS_PATH/$transferId",
            sessionId,
            headers = mapOf(
                "Upload-Offset" to offset.toString(),
                "X-Chunk-SHA256" to sha256(bytes),
            ),
            body = BrowserByteArrayBody(bytes),
        ).toTransfer()
    }

    suspend fun commitUpload(sessionId: String, transferId: String, sha256: String): DshBrowserTransfer {
        requireSafeId(transferId)
        return requestJson(
            "POST",
            "$TRANSFERS_PATH/$transferId/commit",
            sessionId,
            JSONObject().put("sha256", sha256),
        ).toTransfer()
    }

    suspend fun downloadChunk(
        sessionId: String,
        transferId: String,
        start: Long,
        endInclusive: Long,
        output: OutputStream,
    ): FileTransferStreamResponse {
        requireSafeId(transferId)
        require(start >= 0L && endInclusive >= start && endInclusive - start < DEFAULT_CHUNK_BYTES)
        val response = try {
            transport.executeTo(
                method = "GET",
                path = "$TRANSFERS_PATH/$transferId/content",
                headers = mapOf(
                    "X-Session-ID" to sessionId,
                    "Range" to "bytes=$start-$endInclusive",
                ),
                output = output,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            throw FileTransferHttpException(error.message ?: "download failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            throw FileTransferHttpException(
                "download failed with HTTP ${response.statusCode}",
                response.statusCode,
                reasonCode = response.errorBody.reasonCodeOr("http"),
            )
        }
        return response
    }

    suspend fun commitDownload(
        sessionId: String,
        transferId: String,
        size: Long,
        sha256: String,
    ): DshBrowserTransfer {
        requireSafeId(transferId)
        return requestJson(
            "POST",
            "$TRANSFERS_PATH/$transferId/commit",
            sessionId,
            JSONObject().put("bytes", size).put("sha256", sha256),
        ).toTransfer()
    }

    suspend fun cancelTransfer(sessionId: String, transferId: String) {
        requireSafeId(transferId)
        request("DELETE", "$TRANSFERS_PATH/$transferId", sessionId)
    }

    private suspend fun requestJson(
        method: String,
        path: String,
        sessionId: String,
        json: JSONObject? = null,
        headers: Map<String, String> = emptyMap(),
        body: FileTransferRequestBody? = json?.toString()?.let(::BrowserUtf8Body),
    ): JSONObject {
        val response = request(
            method,
            path,
            sessionId,
            headers = if (json == null) headers else mapOf("Content-Type" to "application/json") + headers,
            body = body,
        )
        return try {
            JSONObject(response.body.ifBlank { "{}" })
        } catch (error: Throwable) {
            throw protocol("invalid JSON response", error)
        }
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
            throw FileTransferHttpException(error.message ?: "file browser request failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            throw FileTransferHttpException(
                message = "file browser request failed with HTTP ${response.statusCode}",
                statusCode = response.statusCode,
                reasonCode = response.body.reasonCodeOr("http"),
            )
        }
        return response
    }

    private fun requireSafeId(value: String) {
        require(SAFE_ID.matches(value)) { "invalid file-browser identifier" }
    }

    private fun protocol(message: String, cause: Throwable? = null) = FileTransferHttpException(message, cause = cause, reasonCode = "protocol")

    private companion object {
        const val BASE_PATH = "/api/file-browser/v1"
        const val DESCRIBE_PATH = "$BASE_PATH/describe"
        const val LIST_PATH = "$BASE_PATH/list"
        const val STAT_PATH = "$BASE_PATH/stat"
        const val MKDIR_PATH = "$BASE_PATH/mkdir"
        const val RENAME_PATH = "$BASE_PATH/rename"
        const val DELETE_PREPARE_PATH = "$BASE_PATH/delete/prepare"
        const val DELETE_COMMIT_PATH = "$BASE_PATH/delete/commit"
        const val MANIFESTS_PATH = "$BASE_PATH/manifests"
        const val TRANSFERS_PATH = "$BASE_PATH/transfers"
        const val DEFAULT_CHUNK_BYTES = 4 * 1024 * 1024
        const val DEFAULT_MAX_FILE_BYTES = 1024L * 1024 * 1024
        val SAFE_ID = Regex("^[A-Za-z0-9_-]{8,128}$")
    }
}

private class BrowserUtf8Body(value: String) : FileTransferRequestBody {
    private val bytes = value.toByteArray(Charsets.UTF_8)
    override val contentLength: Long = bytes.size.toLong()
    override fun writeTo(output: OutputStream) = output.write(bytes)
}

private class BrowserByteArrayBody(private val bytes: ByteArray) : FileTransferRequestBody {
    override val contentLength: Long = bytes.size.toLong()
    override fun writeTo(output: OutputStream) = output.write(bytes)
}

private fun String?.reasonCodeOr(fallback: String): String = try {
    this?.takeIf { it.isNotBlank() }?.let { JSONObject(it).optString("reasonCode", fallback) } ?: fallback
} catch (_: Throwable) {
    fallback
}

private fun JSONObject.requiredString(name: String): String = optString(name).takeIf { it.isNotBlank() }
    ?: throw FileTransferHttpException("missing $name", reasonCode = "protocol")

private fun JSONObject.optionalString(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

private fun JSONObject.optionalInt(name: String): Int? = if (isNull(name) || !has(name)) null else optInt(name)

private fun JSONObject.toBrowserEntry(): DshFileBrowserEntry = DshFileBrowserEntry(
    name = requiredString("name"),
    path = requiredString("path"),
    kind = optString("kind").toBrowserKind(),
    size = if (isNull("size") || !has("size")) null else optLong("size"),
    modifiedAt = optLong("modifiedAt"),
    readable = optBoolean("readable"),
    writable = optBoolean("writable"),
    transferable = optBoolean("transferable"),
)

private fun JSONArray?.toBrowserEntries(): List<DshFileBrowserEntry> = buildList {
    val source = this@toBrowserEntries ?: return@buildList
    for (index in 0 until source.length()) add(source.getJSONObject(index).toBrowserEntry())
}

private fun JSONObject.toManifest(): DshRemoteManifest = DshRemoteManifest(
    manifestId = requiredString("manifestId"),
    rootPath = requiredString("rootPath"),
    rootName = requiredString("rootName"),
    entryCount = optInt("entryCount"),
    totalBytes = optLong("totalBytes"),
    skippedSymlinks = optInt("skippedSymlinks"),
)

private fun JSONArray?.toManifestEntries(): List<DshRemoteManifestEntry> = buildList {
    val source = this@toManifestEntries ?: return@buildList
    for (index in 0 until source.length()) {
        val item = source.getJSONObject(index)
        add(
            DshRemoteManifestEntry(
                relativePath = item.requiredString("relativePath"),
                path = item.requiredString("path"),
                kind = item.optString("kind").toBrowserKind(),
                size = if (item.isNull("size") || !item.has("size")) null else item.optLong("size"),
                modifiedAt = item.optLong("modifiedAt"),
                transferable = item.optBoolean("transferable"),
            ),
        )
    }
}

private fun JSONObject.toTransfer(): DshBrowserTransfer = DshBrowserTransfer(
    transferId = requiredString("transferId"),
    direction = when (requiredString("direction")) {
        "upload" -> DshBrowserTransferDirection.UPLOAD
        "download" -> DshBrowserTransferDirection.DOWNLOAD
        else -> throw FileTransferHttpException("invalid transfer direction", reasonCode = "protocol")
    },
    status = requiredString("status"),
    size = optLong("size"),
    confirmedOffset = optLong("confirmedOffset"),
    chunkBytes = optInt("chunkBytes"),
    maxFileBytes = optLong("maxFileBytes"),
    sha256 = optionalString("sha256"),
    sourcePath = optionalString("sourcePath"),
    destinationPath = optionalString("destinationPath") ?: optionalString("path"),
)

private fun String.toBrowserKind(): DshBrowserEntryKind = when (this) {
    "file" -> DshBrowserEntryKind.FILE
    "directory" -> DshBrowserEntryKind.DIRECTORY
    "symlink" -> DshBrowserEntryKind.SYMLINK
    else -> DshBrowserEntryKind.OTHER
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
