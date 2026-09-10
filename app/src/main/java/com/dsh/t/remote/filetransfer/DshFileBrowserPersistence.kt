package com.dsh.t.remote.filetransfer

import android.content.Context
import androidx.room.withTransaction
import com.dsh.t.remote.data.AndroidDshSensitiveBlobCodec
import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.data.DshFileBrowserLocationEntity
import com.dsh.t.remote.data.DshGenericFileTransferEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.connectbot.data.ConnectBotDatabase
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

enum class DshGenericTransferState {
    QUEUED,
    RUNNING,
    PAUSED,
    WAITING_CONFLICT,
    COMPLETED,
    SKIPPED,
    CANCELLED,
    FAILED,
}

data class DshGenericFileTransfer(
    val hostId: String,
    val sessionId: String,
    val transferId: String,
    val batchId: String,
    val direction: DshBrowserTransferDirection,
    val serverTransferId: String? = null,
    val sourceReference: String,
    val destinationReference: String,
    val displayName: String,
    val relativePath: String = displayName,
    val conflictPolicy: DshFileConflictPolicy = DshFileConflictPolicy.ERROR,
    val state: DshGenericTransferState = DshGenericTransferState.QUEUED,
    val totalBytes: Long,
    val confirmedOffset: Long = 0L,
    val sha256: String? = null,
    val errorCode: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
) {
    val progressPercent: Int
        get() = if (totalBytes <= 0L) {
            if (state == DshGenericTransferState.COMPLETED) 100 else 0
        } else {
            ((confirmedOffset.coerceIn(0L, totalBytes) * 100L) / totalBytes).toInt()
        }

    /** A size/protocol rejection cannot become valid by simply retrying the same task. */
    val isRetryable: Boolean
        get() = errorCode !in NON_RETRYABLE_TRANSFER_ERRORS
}

data class DshFileBrowserLocation(
    val hostId: String,
    val workspaceId: String,
    /** Persisted SAF tree permission root; this is never replaced by navigation. */
    val phoneTreeUri: String?,
    /** Current directory inside [phoneTreeUri], kept separately from the authorization root. */
    val phoneDirectoryUri: String? = phoneTreeUri,
    val remotePath: String?,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** Persists only opaque progress in Room; names, URIs and absolute paths stay in AES-GCM blobs. */
@Singleton
class DshFileBrowserPersistence @Inject constructor(
    @ApplicationContext context: Context,
    private val database: ConnectBotDatabase,
) {
    private val blobStore = DshEncryptedBlobStore(
        rootDirectory = File(context.noBackupFilesDir, CACHE_DIRECTORY),
        codec = AndroidDshSensitiveBlobCodec(context),
    )

    fun observeTransfers(hostId: String, sessionId: String): Flow<List<DshGenericFileTransfer>> = database.dshGenericFileTransferDao().observeForSession(hostId, sessionId).map { rows ->
        rows.mapNotNull(::decodeTransfer)
    }

    suspend fun getTransfer(hostId: String, sessionId: String, transferId: String): DshGenericFileTransfer? = database.dshGenericFileTransferDao().get(hostId, sessionId, transferId)?.let(::decodeTransfer)

    suspend fun transfersForSession(hostId: String, sessionId: String): List<DshGenericFileTransfer> = database.dshGenericFileTransferDao().getForSession(hostId, sessionId).mapNotNull(::decodeTransfer)

    suspend fun saveTransfer(transfer: DshGenericFileTransfer) {
        val dao = database.dshGenericFileTransferDao()
        val existing = dao.get(transfer.hostId, transfer.sessionId, transfer.transferId)
        val payloadRef = blobStore.write(
            transfer.hostId,
            "generic-transfer",
            encodeTransfer(transfer).toByteArray(Charsets.UTF_8),
        )
        try {
            dao.upsert(
                DshGenericFileTransferEntity(
                    hostId = transfer.hostId,
                    sessionId = transfer.sessionId,
                    transferId = transfer.transferId,
                    batchId = transfer.batchId,
                    direction = transfer.direction.name,
                    serverTransferId = transfer.serverTransferId,
                    payloadRef = payloadRef,
                    state = transfer.state.name,
                    totalBytes = transfer.totalBytes,
                    confirmedOffset = transfer.confirmedOffset,
                    createdAt = transfer.createdAt,
                    updatedAt = transfer.updatedAt,
                ),
            )
        } catch (error: Throwable) {
            blobStore.delete(transfer.hostId, payloadRef)
            throw error
        }
        existing?.payloadRef?.takeIf { it != payloadRef }?.let { blobStore.delete(transfer.hostId, it) }
    }

    suspend fun deleteTransfer(hostId: String, sessionId: String, transferId: String) {
        val dao = database.dshGenericFileTransferDao()
        dao.get(hostId, sessionId, transferId)?.let { blobStore.delete(hostId, it.payloadRef) }
        dao.delete(hostId, sessionId, transferId)
    }

    suspend fun recoverableTransfers(hostId: String): List<DshGenericFileTransfer> = database.dshGenericFileTransferDao().getRecoverableForHost(hostId).mapNotNull(::decodeTransfer)

    suspend fun clearCompleted(hostId: String, sessionId: String) {
        val dao = database.dshGenericFileTransferDao()
        dao.getCompleted(hostId, sessionId).forEach { blobStore.delete(hostId, it.payloadRef) }
        dao.clearCompleted(hostId, sessionId)
    }

    suspend fun loadLocation(hostId: String, workspaceId: String): DshFileBrowserLocation? {
        val row = database.dshFileBrowserLocationDao().get(hostId, workspaceId) ?: return null
        val payload = blobStore.read(hostId, row.payloadRef)?.toString(Charsets.UTF_8) ?: return null
        return runCatching {
            val json = JSONObject(payload)
            DshFileBrowserLocation(
                hostId = hostId,
                workspaceId = workspaceId,
                phoneTreeUri = json.optionalString("phoneTreeUri"),
                phoneDirectoryUri = json.optionalString("phoneDirectoryUri") ?: json.optionalString("phoneTreeUri"),
                remotePath = json.optionalString("remotePath"),
                updatedAt = row.updatedAt,
            )
        }.getOrNull()
    }

    suspend fun saveLocation(location: DshFileBrowserLocation) {
        val dao = database.dshFileBrowserLocationDao()
        val existing = dao.get(location.hostId, location.workspaceId)
        val payload = JSONObject()
            .put("phoneTreeUri", location.phoneTreeUri)
            .put("phoneDirectoryUri", location.phoneDirectoryUri)
            .put("remotePath", location.remotePath)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val payloadRef = blobStore.write(location.hostId, "browser-location", payload)
        try {
            database.withTransaction {
                dao.upsert(
                    DshFileBrowserLocationEntity(
                        hostId = location.hostId,
                        workspaceId = location.workspaceId,
                        payloadRef = payloadRef,
                        updatedAt = location.updatedAt,
                    ),
                )
            }
        } catch (error: Throwable) {
            blobStore.delete(location.hostId, payloadRef)
            throw error
        }
        existing?.payloadRef?.takeIf { it != payloadRef }?.let { blobStore.delete(location.hostId, it) }
    }

    private fun decodeTransfer(row: DshGenericFileTransferEntity): DshGenericFileTransfer? {
        val payload = blobStore.read(row.hostId, row.payloadRef)?.toString(Charsets.UTF_8) ?: return null
        return runCatching {
            val json = JSONObject(payload)
            DshGenericFileTransfer(
                hostId = row.hostId,
                sessionId = row.sessionId,
                transferId = row.transferId,
                batchId = row.batchId,
                direction = DshBrowserTransferDirection.valueOf(row.direction),
                serverTransferId = row.serverTransferId,
                sourceReference = json.getString("sourceReference"),
                destinationReference = json.getString("destinationReference"),
                displayName = json.getString("displayName"),
                relativePath = json.optString("relativePath", json.getString("displayName")),
                conflictPolicy = DshFileConflictPolicy.valueOf(json.optString("conflictPolicy", "ERROR")),
                state = DshGenericTransferState.valueOf(row.state),
                totalBytes = row.totalBytes,
                confirmedOffset = row.confirmedOffset,
                sha256 = json.optionalString("sha256"),
                errorCode = json.optionalString("errorCode"),
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }.getOrNull()
    }

    private fun encodeTransfer(transfer: DshGenericFileTransfer): String = JSONObject()
        .put("sourceReference", transfer.sourceReference)
        .put("destinationReference", transfer.destinationReference)
        .put("displayName", transfer.displayName)
        .put("relativePath", transfer.relativePath)
        .put("conflictPolicy", transfer.conflictPolicy.name)
        .put("sha256", transfer.sha256)
        .put("errorCode", transfer.errorCode)
        .toString()

    private companion object {
        const val CACHE_DIRECTORY = "dsh-session-cache"
    }
}

private fun JSONObject.optionalString(name: String): String? = if (isNull(name) || !has(name)) null else optString(name).takeIf { it.isNotBlank() }

/** Stable error codes for task states that the client must not offer to retry. */
internal const val FILE_TOO_LARGE_ERROR = "file-too-large"

internal val NON_RETRYABLE_TRANSFER_ERRORS: Set<String> = setOf(
    FILE_TOO_LARGE_ERROR,
    "protocol",
)
