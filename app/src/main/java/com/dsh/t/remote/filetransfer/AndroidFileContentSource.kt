/*
 * DSH T-remote: persisted Android document input for resumable transfers.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.filetransfer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.InputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class FileTransferSourceMetadata(
    val uri: String,
    val displayName: String,
    val mediaType: String?,
    val sizeBytes: Long,
)

/** Blocking source boundary. All production calls happen on the injected IO dispatcher. */
interface FileTransferContentSource {
    fun takePersistableReadPermission(uri: String)

    fun metadata(uri: String): FileTransferSourceMetadata

    fun readRange(uri: String, offset: Long, maxBytes: Int): ByteArray

    fun sha256(uri: String): String
}

@Singleton
class AndroidFileTransferContentSource @Inject constructor(
    @ApplicationContext context: Context,
) : FileTransferContentSource {
    private val resolver: ContentResolver = context.contentResolver

    override fun takePersistableReadPermission(uri: String) {
        val parsed = Uri.parse(uri)
        try {
            resolver.takePersistableUriPermission(parsed, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (error: SecurityException) {
            throw IllegalStateException("所选文件无法保存读取权限，无法在重启后续传", error)
        }
    }

    override fun metadata(uri: String): FileTransferSourceMetadata {
        val parsed = Uri.parse(uri)
        var displayName: String? = null
        var size: Long? = null
        resolver.query(parsed, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    displayName = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 }
                        ?.let(cursor::getString)
                    size = cursor.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let(cursor::getLong)
                }
            }
        if (size == null) {
            size = resolver.openFileDescriptor(parsed, "r")?.use { descriptor ->
                descriptor.statSize.takeIf { it >= 0 }
            }
        }
        return FileTransferSourceMetadata(
            uri = uri,
            displayName = displayName?.takeIf { it.isNotBlank() }
                ?: parsed.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                ?: "attachment",
            mediaType = resolver.getType(parsed)?.takeIf { it.isNotBlank() },
            sizeBytes = size ?: throw IllegalStateException("无法确定所选文件的大小"),
        )
    }

    override fun readRange(uri: String, offset: Long, maxBytes: Int): ByteArray {
        require(offset >= 0) { "offset must not be negative" }
        require(maxBytes >= 0) { "maxBytes must not be negative" }
        return open(uri).use { input ->
            input.skipFully(offset)
            val output = ByteArray(maxBytes)
            var read = 0
            while (read < maxBytes) {
                val count = input.read(output, read, maxBytes - read)
                if (count < 0) break
                read += count
            }
            output.copyOf(read)
        }
    }

    override fun sha256(uri: String): String = open(uri).use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(SHA_BUFFER_BYTES)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        digest.digest().joinToString(separator = "") { byte -> "%02x".format(byte) }
    }

    private fun open(uri: String): InputStream = resolver.openInputStream(Uri.parse(uri))
        ?: throw IllegalStateException("无法读取所选文件")

    private fun InputStream.skipFully(offset: Long) {
        var remaining = offset
        val oneByte = ByteArray(1)
        while (remaining > 0) {
            val skipped = skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
                continue
            }
            if (read(oneByte) < 0) throw IllegalStateException("文件内容比已确认的上传偏移短")
            remaining--
        }
    }

    private companion object {
        const val SHA_BUFFER_BYTES = 32 * 1024
    }
}
