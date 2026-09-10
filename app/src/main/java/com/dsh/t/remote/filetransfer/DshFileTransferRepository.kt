/*
 * DSH T-remote: durable Android upload coordinator.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.filetransfer

import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.DshFileUpload
import com.dsh.t.remote.data.DshFileUploadState
import com.dsh.t.remote.data.DshSessionCacheRepository
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.di.CoroutineDispatchers
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min

/**
 * Owns retryable upload jobs; Room remains the source of truth so process death only pauses work.
 * One [UploadKey] is never allowed to cross a Host or session boundary.
 */
@Singleton
class DshFileTransferRepository @Inject constructor(
    private val cache: DshSessionCacheRepository,
    private val runtimes: HostRuntimeRegistry,
    private val content: AndroidFileTransferContentSource,
    private val dispatchers: CoroutineDispatchers,
    private val diagnosticLog: SafeDiagnosticLog,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val jobs = ConcurrentHashMap<UploadKey, Job>()

    init {
        scope.launch {
            runtimes.snapshot
                .map { snapshot ->
                    snapshot.hosts.values
                        .filter { it.phase == HostConnectionPhase.ONLINE }
                        .map { it.hostId }
                        .toSet()
                }
                .distinctUntilChanged()
                .collect { onlineHosts ->
                    for (hostId in onlineHosts) resumeHost(hostId)
                }
        }
    }

    suspend fun enqueue(session: DshSessionRef, uri: String): DshFileUpload = withContext(dispatchers.io) {
        content.takePersistableReadPermission(uri)
        val metadata = content.metadata(uri)
        require(metadata.sizeBytes in 0..MAX_FILE_BYTES) { "文件大小必须不超过 1 GiB" }
        val upload = DshFileUpload(
            hostId = session.hostId.value,
            sessionId = session.sessionId,
            transferId = UUID.randomUUID().toString(),
            uri = metadata.uri,
            displayName = metadata.displayName,
            mediaType = metadata.mediaType,
            totalBytes = metadata.sizeBytes,
        )
        cache.saveFileUpload(upload)
        start(upload)
        upload
    }

    fun resumeSession(session: DshSessionRef) {
        scope.launch { resumeSessionNow(session) }
    }

    fun retry(session: DshSessionRef, transferId: String) {
        scope.launch {
            val upload = cache.getFileUpload(session.hostId.value, session.sessionId, transferId) ?: return@launch
            val queued = upload.copy(
                state = DshFileUploadState.QUEUED,
                errorMessage = null,
                updatedAt = System.currentTimeMillis(),
            )
            cache.saveFileUpload(queued)
            start(queued)
        }
    }

    fun pause(session: DshSessionRef, transferId: String) {
        val key = UploadKey(session.hostId.value, session.sessionId, transferId)
        jobs.remove(key)?.cancel()
        scope.launch {
            cache.getFileUpload(key.hostId, key.sessionId, key.transferId)?.let { upload ->
                cache.saveFileUpload(
                    upload.copy(
                        state = DshFileUploadState.PAUSED,
                        errorMessage = null,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }

    /** A remove action is durable: an offline Host deletes the remote file as soon as it reconnects. */
    fun remove(session: DshSessionRef, transferId: String) {
        val key = UploadKey(session.hostId.value, session.sessionId, transferId)
        jobs.remove(key)?.cancel()
        scope.launch {
            cache.getFileUpload(key.hostId, key.sessionId, key.transferId)?.let { upload ->
                val deleting = upload.copy(
                    state = DshFileUploadState.DELETING,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis(),
                )
                cache.saveFileUpload(deleting)
                start(deleting)
            }
        }
    }

    suspend fun markSent(session: DshSessionRef, transferIds: Collection<String>) = withContext(dispatchers.io) {
        transferIds.forEach { transferId ->
            cache.getFileUpload(session.hostId.value, session.sessionId, transferId)
                ?.takeIf { it.state == DshFileUploadState.COMPLETED }
                ?.let { upload ->
                    cache.saveFileUpload(
                        upload.copy(
                            state = DshFileUploadState.SENT,
                            errorMessage = null,
                            updatedAt = System.currentTimeMillis(),
                        ),
                    )
                }
        }
    }

    private suspend fun resumeHost(hostId: HostId) {
        cache.listRecoverableFileUploads(hostId.value).forEach(::start)
    }

    private suspend fun resumeSessionNow(session: DshSessionRef) {
        cache.listFileUploads(session.hostId.value, session.sessionId)
            .filter { it.state in RESUMABLE_STATES }
            .forEach(::start)
    }

    private fun start(upload: DshFileUpload) {
        if (upload.state !in RESUMABLE_STATES) return
        val key = upload.key
        synchronized(jobs) {
            jobs[key]?.takeIf { it.isActive }?.let { return }
            val job = scope.launch {
                try {
                    process(key)
                } catch (error: CancellationException) {
                    throw error
                } finally {
                    jobs.remove(key)
                }
            }
            jobs[key] = job
        }
    }

    private suspend fun process(key: UploadKey) {
        var upload = cache.getFileUpload(key.hostId, key.sessionId, key.transferId) ?: return
        val client = runtimes.fileTransferClient(HostId(key.hostId)) ?: run {
            runtimes.prioritize(HostId(key.hostId))
            // The snapshot collector re-enters this exact record when SSH/DSH becomes online.
            return
        }
        if (upload.state == DshFileUploadState.DELETING) {
            deleteRemote(upload, client)
            return
        }
        try {
            val description = client.describe(upload.sessionId)
            if (!description.enabled) throw IllegalStateException("目标主机未启用 file-transfer-v2")
            if (upload.totalBytes > description.maxFileBytes) {
                throw IllegalArgumentException("文件超过目标主机允许的大小")
            }
            val remote = if (upload.serverUploadId == null) {
                client.createTransfer(
                    upload.sessionId,
                    FileTransferInitRequest(upload.displayName, upload.mediaType, upload.totalBytes),
                )
            } else {
                val status = client.transferStatus(upload.sessionId, upload.serverUploadId)
                FileTransferTransfer(upload.serverUploadId, status.confirmedOffset, description.chunkSize, description.maxFileBytes)
            }
            if (remote.confirmedOffset !in 0..upload.totalBytes) {
                throw IllegalStateException("目标主机返回了无效的上传偏移")
            }
            if (remote.chunkSize != CHUNK_SIZE_BYTES) {
                throw IllegalStateException("目标主机返回了不支持的上传分块大小")
            }
            upload = save(
                upload.copy(
                    serverUploadId = remote.uploadId,
                    confirmedOffset = remote.confirmedOffset,
                    state = DshFileUploadState.UPLOADING,
                    errorMessage = null,
                ),
            )
            while (upload.confirmedOffset < upload.totalBytes) {
                val expected = min(remote.chunkSize.toLong(), upload.totalBytes - upload.confirmedOffset).toInt()
                val bytes = content.readRange(upload.uri, upload.confirmedOffset, expected)
                if (bytes.size != expected) throw IllegalStateException("所选文件在上传期间发生变化")
                val status = try {
                    client.patchChunk(upload.sessionId, remote.uploadId, upload.confirmedOffset, bytes)
                } catch (error: FileTransferHttpException) {
                    if (error.statusCode != 409) throw error
                    client.transferStatus(upload.sessionId, remote.uploadId)
                }
                if (status.confirmedOffset !in (upload.confirmedOffset + bytes.size)..upload.totalBytes) {
                    throw IllegalStateException("目标主机返回了不连续的上传偏移")
                }
                upload = save(upload.copy(confirmedOffset = status.confirmedOffset, state = DshFileUploadState.UPLOADING))
            }
            upload = save(upload.copy(state = DshFileUploadState.VERIFYING))
            val checksum = content.sha256(upload.uri)
            val committed = client.commitTransfer(upload.sessionId, remote.uploadId, checksum)
            save(
                upload.copy(
                    confirmedOffset = upload.totalBytes,
                    state = DshFileUploadState.COMPLETED,
                    handling = committed.handling,
                    serverPath = committed.path,
                    genericPrompt = committed.genericPrompt,
                    sha256 = committed.sha256 ?: checksum,
                    errorMessage = null,
                ),
            )
        } catch (error: FileTransferHttpException) {
            recordFailure(upload, error.reasonCode, error.statusCode, error)
            saveFailure(upload, error)
        } catch (error: IllegalArgumentException) {
            recordFailure(upload, "client", null, error)
            save(upload.copy(state = DshFileUploadState.FAILED, errorMessage = error.message ?: "文件上传失败"))
        } catch (error: IllegalStateException) {
            recordFailure(upload, "client", null, error)
            save(upload.copy(state = DshFileUploadState.FAILED, errorMessage = error.message ?: "文件上传失败"))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            recordFailure(upload, "unknown", null, error)
            save(upload.copy(state = DshFileUploadState.FAILED, errorMessage = error.message ?: "文件上传失败"))
        }
    }

    private fun recordFailure(
        upload: DshFileUpload,
        reason: String,
        statusCode: Int?,
        error: Throwable,
    ) {
        val outcome = if (reason == "transport") "disconnected" else "failed"
        val errorClass = error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName
        diagnosticLog.record(
            category = if (reason == "transport") "runtime" else "protocol",
            operation = "file_transfer",
            outcome = outcome,
            hostId = upload.hostId,
            sessionId = upload.sessionId,
            eventType = "file-transfer/$reason",
            statusCode = statusCode,
            errorClass = errorClass,
        )
        Timber.tag(FILE_TRANSFER_LOG_TAG).w(
            "upload failed hostId=%s state=%s reason=%s http=%s errorClass=%s",
            upload.hostId,
            upload.state,
            reason,
            statusCode?.toString() ?: "none",
            errorClass,
        )
    }

    private suspend fun deleteRemote(upload: DshFileUpload, client: DshFileTransferV2Client) {
        val serverUploadId = upload.serverUploadId
        if (serverUploadId == null) {
            cache.deleteFileUpload(upload.hostId, upload.sessionId, upload.transferId)
            return
        }
        try {
            client.deleteTransfer(upload.sessionId, serverUploadId)
            cache.deleteFileUpload(upload.hostId, upload.sessionId, upload.transferId)
        } catch (error: FileTransferHttpException) {
            if (error.statusCode == 404) {
                cache.deleteFileUpload(upload.hostId, upload.sessionId, upload.transferId)
            } else {
                saveFailure(upload, error)
            }
        }
    }

    private suspend fun saveFailure(upload: DshFileUpload, error: FileTransferHttpException) {
        val upgradeRequired = error.statusCode in setOf(404, 405, 501)
        val retryable = error.statusCode == null || error.statusCode >= 500 || error.statusCode == 409
        save(
            upload.copy(
                state = if (retryable) DshFileUploadState.PAUSED else DshFileUploadState.FAILED,
                errorMessage = when {
                    upgradeRequired -> "目标主机不支持 file-transfer-v2，请升级目标主机插件"
                    else -> error.message ?: "文件上传失败"
                },
            ),
        )
    }

    private suspend fun save(upload: DshFileUpload): DshFileUpload {
        val updated = upload.copy(updatedAt = System.currentTimeMillis())
        cache.saveFileUpload(updated)
        return updated
    }

    private data class UploadKey(
        val hostId: String,
        val sessionId: String,
        val transferId: String,
    )

    private val DshFileUpload.key: UploadKey
        get() = UploadKey(hostId, sessionId, transferId)

    private companion object {
        const val MAX_FILE_BYTES = 1024L * 1024 * 1024
        const val CHUNK_SIZE_BYTES = 4 * 1024 * 1024
        const val FILE_TRANSFER_LOG_TAG = "DshFileTransfer"
        val RESUMABLE_STATES = setOf(
            DshFileUploadState.QUEUED,
            DshFileUploadState.UPLOADING,
            DshFileUploadState.VERIFYING,
            DshFileUploadState.PAUSED,
            DshFileUploadState.DELETING,
        )
    }
}
