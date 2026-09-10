package com.dsh.t.remote.filetransfer

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.notification.DshFileTransferNotificationStage
import com.dsh.t.remote.notification.DshNotificationCenter
import com.dsh.t.remote.runtime.HostRuntimeRegistry
import com.dsh.t.remote.runtime.SessionSyncCoordinator
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.connectbot.di.CoroutineDispatchers
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Application-scoped, Host/session-isolated generic browser transfer runner. */
@Singleton
class DshFileBrowserCoordinator @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtimes: HostRuntimeRegistry,
    private val persistence: DshFileBrowserPersistence,
    private val localBrowser: AndroidSafFileBrowser,
    private val notifications: DshNotificationCenter,
    private val sessionSync: SessionSyncCoordinator,
    dispatchers: CoroutineDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val globalSlots = Semaphore(GLOBAL_PARALLEL_FILES)
    private val hostSlots = ConcurrentHashMap<String, Semaphore>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val recoveringHosts = ConcurrentHashMap.newKeySet<String>()

    init {
        scope.launch {
            runtimes.snapshot.collectLatest { snapshot ->
                snapshot.hosts.keys.forEach { hostId ->
                    if (runtimes.fileBrowserClient(hostId) != null) recoverHost(hostId.value)
                }
            }
        }
    }

    fun observe(ref: DshSessionRef): Flow<List<DshGenericFileTransfer>> = persistence.observeTransfers(ref.hostId.value, ref.sessionId)

    suspend fun enqueueUploads(
        ref: DshSessionRef,
        selected: List<AndroidFileBrowserEntry>,
        destinationDirectory: String,
        conflictPolicy: DshFileConflictPolicy = DshFileConflictPolicy.ERROR,
    ): String {
        val client = requireClient(ref.hostId)
        val description = client.describe(ref.sessionId)
        val batchId = UUID.randomUUID().toString()
        val directories = mutableListOf<PhoneDirectory>()
        val sources = buildList {
            selected.forEach { entry ->
                when {
                    entry.isDirectory -> {
                        directories += PhoneDirectory(entry.name, entry.name)
                        enumeratePhoneDirectory(entry.uri, entry.name, entry.name, directories, this)
                    }

                    else -> localBrowser.document(entry.uri)
                        ?.takeIf { it.isFile }
                        ?.let { add(PhoneSource(it, entry.name, null)) }
                }
            }
        }
        val windows = description.platform.equals("win32", ignoreCase = true)
        val createdDirectories = mutableSetOf<String>()
        val rootNames = selected.filter(AndroidFileBrowserEntry::isDirectory).map(AndroidFileBrowserEntry::name).distinct()
        val rootNameMapping = linkedMapOf<String, String>()
        rootNames.forEach { rootName ->
            if (conflictPolicy == DshFileConflictPolicy.KEEP_BOTH) {
                val unique = createUniqueRemoteDirectory(client, ref.sessionId, destinationDirectory, rootName, windows)
                rootNameMapping[rootName] = unique.name
                createdDirectories += unique.path
            } else {
                ensureRemoteDirectory(
                    client = client,
                    sessionId = ref.sessionId,
                    base = destinationDirectory,
                    relativeDirectory = rootName,
                    windows = windows,
                    created = createdDirectories,
                )
            }
        }
        directories.forEach { directory ->
            val mappedRelativePath = rootNameMapping[directory.directoryRoot]
                ?.let { remapUploadRelativePath(directory.relativePath, it) }
                ?: directory.relativePath
            ensureRemoteDirectory(
                client = client,
                sessionId = ref.sessionId,
                base = destinationDirectory,
                relativeDirectory = mappedRelativePath,
                windows = windows,
                created = createdDirectories,
            )
        }
        for (source in sources) {
            val mappedRelativePath = source.directoryRoot?.let { root ->
                rootNameMapping[root]?.let { remapUploadRelativePath(source.relativePath, it) }
            } ?: source.relativePath
            val size = source.document.length().coerceAtLeast(0L)
            val oversized = size > description.maxFileBytes
            val remoteParent = if (oversized) {
                destinationDirectory
            } else {
                ensureRemoteDirectory(
                    client = client,
                    sessionId = ref.sessionId,
                    base = destinationDirectory,
                    relativeDirectory = mappedRelativePath.substringBeforeLast('/', ""),
                    windows = windows,
                    created = createdDirectories,
                )
            }
            // The root was atomically reserved above. Do not let the server fall back to per-file
            // keep-both naming for a directory upload, or the selected directory would split.
            val effectivePolicy = if (source.directoryRoot != null && conflictPolicy == DshFileConflictPolicy.KEEP_BOTH) {
                DshFileConflictPolicy.ERROR
            } else {
                conflictPolicy
            }
            val task = DshGenericFileTransfer(
                hostId = ref.hostId.value,
                sessionId = ref.sessionId,
                transferId = UUID.randomUUID().toString().replace("-", ""),
                batchId = batchId,
                direction = DshBrowserTransferDirection.UPLOAD,
                sourceReference = source.document.uri.toString(),
                destinationReference = remoteParent,
                displayName = source.document.name ?: mappedRelativePath.substringAfterLast('/'),
                relativePath = mappedRelativePath,
                conflictPolicy = effectivePolicy,
                state = if (oversized) DshGenericTransferState.FAILED else DshGenericTransferState.QUEUED,
                totalBytes = size,
                errorCode = if (oversized) FILE_TOO_LARGE_ERROR else null,
            )
            persistence.saveTransfer(task)
            if (oversized) notify(task, DshFileTransferNotificationStage.FAILED) else start(task)
        }
        return batchId
    }

    suspend fun enqueueDownloads(
        ref: DshSessionRef,
        selected: List<DshFileBrowserEntry>,
        phoneDestinationTree: Uri,
        conflictPolicy: DshFileConflictPolicy = DshFileConflictPolicy.ERROR,
    ): String {
        val client = requireClient(ref.hostId)
        val description = client.describe(ref.sessionId)
        val batchId = UUID.randomUUID().toString()
        for (entry in selected) {
            when (entry.kind) {
                DshBrowserEntryKind.FILE -> enqueueDownloadFile(
                    ref,
                    batchId,
                    entry.path,
                    phoneDestinationTree,
                    entry.name,
                    entry.size ?: 0L,
                    description.maxFileBytes,
                    conflictPolicy,
                )

                DshBrowserEntryKind.DIRECTORY -> {
                    val manifest = client.createManifest(ref.sessionId, entry.path)
                    try {
                        val destinationRootName = if (
                            conflictPolicy == DshFileConflictPolicy.KEEP_BOTH &&
                            localBrowser.findChild(phoneDestinationTree, manifest.rootName) != null
                        ) {
                            keepBothPhoneDirectoryName(
                                localBrowser.document(phoneDestinationTree)
                                    ?: throw IllegalStateException("destination-directory-unavailable"),
                                manifest.rootName,
                            )
                        } else {
                            manifest.rootName
                        }
                        localBrowser.ensureDirectory(phoneDestinationTree, destinationRootName)
                            ?: throw IllegalStateException("destination-directory-unavailable")
                        var cursor: Int? = 0
                        while (cursor != null) {
                            val page = client.manifestPage(ref.sessionId, manifest.manifestId, cursor)
                            page.entries.forEach { child ->
                                when (child.kind) {
                                    DshBrowserEntryKind.DIRECTORY -> {
                                        localBrowser.ensureDirectory(
                                            phoneDestinationTree,
                                            "$destinationRootName/${child.relativePath}",
                                        ) ?: throw IllegalStateException("destination-directory-unavailable")
                                    }

                                    DshBrowserEntryKind.FILE -> enqueueDownloadFile(
                                        ref,
                                        batchId,
                                        child.path,
                                        phoneDestinationTree,
                                        "$destinationRootName/${child.relativePath}",
                                        child.size ?: 0L,
                                        description.maxFileBytes,
                                        if (conflictPolicy == DshFileConflictPolicy.KEEP_BOTH) {
                                            DshFileConflictPolicy.ERROR
                                        } else {
                                            conflictPolicy
                                        },
                                    )

                                    DshBrowserEntryKind.SYMLINK, DshBrowserEntryKind.OTHER -> Unit
                                }
                            }
                            cursor = page.nextCursor
                        }
                    } finally {
                        client.deleteManifest(ref.sessionId, manifest.manifestId)
                    }
                }

                DshBrowserEntryKind.SYMLINK, DshBrowserEntryKind.OTHER -> Unit
            }
        }
        return batchId
    }

    suspend fun pause(ref: DshSessionRef, transferId: String) {
        stopRunningTask(ref, transferId)
        persistence.getTransfer(ref.hostId.value, ref.sessionId, transferId)?.let {
            persistence.saveTransfer(it.copy(state = DshGenericTransferState.PAUSED, updatedAt = System.currentTimeMillis()))
        }
    }

    suspend fun resume(ref: DshSessionRef, transferId: String) {
        persistence.getTransfer(ref.hostId.value, ref.sessionId, transferId)
            ?.takeIf(DshGenericFileTransfer::isRetryable)
            ?.let { start(it.copy(state = DshGenericTransferState.QUEUED, errorCode = null, updatedAt = System.currentTimeMillis())) }
    }

    suspend fun resolveConflict(
        ref: DshSessionRef,
        transferId: String,
        policy: DshFileConflictPolicy,
        applyToBatch: Boolean = false,
    ) {
        val task = persistence.getTransfer(ref.hostId.value, ref.sessionId, transferId) ?: return
        if (!task.isRetryable) return
        val directoryKeepBoth = policy == DshFileConflictPolicy.KEEP_BOTH &&
            task.direction == DshBrowserTransferDirection.UPLOAD && directoryRoot(task.relativePath) != null
        if (applyToBatch || directoryKeepBoth) {
            resolveBatchConflict(ref, task, policy)
        } else {
            restartWithPolicy(ref, task, policy)
        }
    }

    suspend fun cancel(ref: DshSessionRef, transferId: String) {
        stopRunningTask(ref, transferId)
        val task = persistence.getTransfer(ref.hostId.value, ref.sessionId, transferId) ?: return
        task.serverTransferId?.let { serverId ->
            runtimes.fileBrowserClient(ref.hostId)?.runCatching { cancelTransfer(ref.sessionId, serverId) }
        }
        partialFile(task).delete()
        persistence.saveTransfer(task.copy(state = DshGenericTransferState.CANCELLED, updatedAt = System.currentTimeMillis()))
        notifications.clearFileTransferStatus(ref, task.transferId)
    }

    suspend fun retry(ref: DshSessionRef, transferId: String) = resume(ref, transferId)

    suspend fun clearCompleted(ref: DshSessionRef) {
        val completed = persistence.transfersForSession(ref.hostId.value, ref.sessionId)
            .filter { it.state in TERMINAL_STATES }
        completed.forEach { notifications.clearFileTransferStatus(ref, it.transferId) }
        persistence.clearCompleted(ref.hostId.value, ref.sessionId)
    }

    private suspend fun enqueueDownloadFile(
        ref: DshSessionRef,
        batchId: String,
        sourcePath: String,
        phoneDestinationTree: Uri,
        relativePath: String,
        size: Long,
        maxFileBytes: Long,
        conflictPolicy: DshFileConflictPolicy,
    ) {
        val oversized = size > maxFileBytes
        val task = DshGenericFileTransfer(
            hostId = ref.hostId.value,
            sessionId = ref.sessionId,
            transferId = UUID.randomUUID().toString().replace("-", ""),
            batchId = batchId,
            direction = DshBrowserTransferDirection.DOWNLOAD,
            sourceReference = sourcePath,
            destinationReference = phoneDestinationTree.toString(),
            displayName = relativePath.substringAfterLast('/'),
            relativePath = relativePath,
            conflictPolicy = conflictPolicy,
            state = if (oversized) DshGenericTransferState.FAILED else DshGenericTransferState.QUEUED,
            totalBytes = size,
            errorCode = if (oversized) FILE_TOO_LARGE_ERROR else null,
        )
        persistence.saveTransfer(task)
        if (oversized) notify(task, DshFileTransferNotificationStage.FAILED) else start(task)
    }

    private suspend fun recoverHost(hostId: String) {
        if (!recoveringHosts.add(hostId)) return
        try {
            persistence.recoverableTransfers(hostId)
                .filter(DshGenericFileTransfer::isAutomaticallyRecoverable)
                .forEach(::start)
        } finally {
            recoveringHosts.remove(hostId)
        }
    }

    private fun start(original: DshGenericFileTransfer) {
        if (!original.isRetryable) return
        val key = jobKey(original.hostId, original.sessionId, original.transferId)
        if (jobs[key]?.isActive == true) return
        // This is a lease on the existing TerminalManager foreground-service chain, not a second service.
        val serviceLease = sessionSync.acquireTerminalServiceKeepAlive("file-browser:$key")
        val job = scope.launch {
            try {
                val queued = latestTaskOr(original).copy(
                    state = DshGenericTransferState.QUEUED,
                    errorCode = null,
                    updatedAt = System.currentTimeMillis(),
                )
                persistence.saveTransfer(queued)
                notifications.clearFileTransferStatus(DshSessionRef(HostId(queued.hostId), queued.sessionId), queued.transferId)
                globalSlots.withPermit {
                    hostSlots.computeIfAbsent(queued.hostId) { Semaphore(HOST_PARALLEL_FILES) }.withPermit {
                        runTask(queued)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: FileTransferHttpException) {
                Timber.tag(FILE_BROWSER_LOG_TAG).w(
                    "Generic transfer protocol failure host=%s direction=%s reason=%s",
                    original.hostId,
                    original.direction,
                    error.reasonCode,
                )
                val latest = latestTaskOr(original)
                val waiting = error.statusCode == 409 && error.reasonCode == "name-conflict"
                val failed = transferAfterBrowserError(latest, error.reasonCode, waiting)
                persistence.saveTransfer(failed)
                when (failed.state) {
                    DshGenericTransferState.WAITING_CONFLICT -> notify(failed, DshFileTransferNotificationStage.WAITING_CONFLICT)
                    DshGenericTransferState.FAILED -> notify(failed, DshFileTransferNotificationStage.FAILED)
                    else -> Unit
                }
            } catch (error: Throwable) {
                Timber.tag(FILE_BROWSER_LOG_TAG).w(
                    "Generic transfer local failure host=%s direction=%s type=%s",
                    original.hostId,
                    original.direction,
                    error.javaClass.simpleName,
                )
                // A transfer can persist an upload id and an offset before failing. Re-read it so
                // the catch block never writes the old queued snapshot over that durable progress.
                val latest = latestTaskOr(original)
                persistence.saveTransfer(
                    latest.copy(
                        state = DshGenericTransferState.PAUSED,
                        errorCode = "transport",
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            } finally {
                serviceLease.close()
            }
        }
        jobs[key] = job
        job.invokeOnCompletion { jobs.remove(key, job) }
    }

    private suspend fun runTask(task: DshGenericFileTransfer) {
        val current = latestTaskOr(task)
        if (current.state in TERMINAL_STATES || !current.isRetryable) return
        val client = requireClient(HostId(current.hostId))
        val running = current.copy(state = DshGenericTransferState.RUNNING, updatedAt = System.currentTimeMillis())
        persistence.saveTransfer(running)
        when (running.direction) {
            DshBrowserTransferDirection.UPLOAD -> runUpload(client, running)
            DshBrowserTransferDirection.DOWNLOAD -> runDownload(client, running)
        }
    }

    private suspend fun runUpload(client: DshFileBrowserV1Client, original: DshGenericFileTransfer) {
        val source = localBrowser.document(Uri.parse(original.sourceReference))
            ?: throw IllegalStateException("source-unavailable")
        val server = original.serverTransferId?.let { id ->
            runCatching { client.transferStatus(original.sessionId, id) }.getOrNull()
        } ?: client.createUpload(
            sessionId = original.sessionId,
            destinationDirectory = original.destinationReference,
            fileName = original.displayName,
            size = original.totalBytes,
            conflictPolicy = original.conflictPolicy,
        )
        if (server.maxFileBytes !in 1..MAX_FILE_BYTES || original.totalBytes > server.maxFileBytes) {
            throw FileTransferHttpException("file exceeds transfer limit", reasonCode = FILE_TOO_LARGE_ERROR)
        }
        if (server.confirmedOffset !in 0..original.totalBytes) {
            throw FileTransferHttpException("invalid server upload offset", reasonCode = "protocol")
        }
        var task = original.copy(serverTransferId = server.transferId, confirmedOffset = server.confirmedOffset)
        persistence.saveTransfer(task)
        val digest = MessageDigest.getInstance("SHA-256")
        localBrowser.resolver().openInputStream(source.uri)?.use { input ->
            var consumed = 0L
            val buffer = ByteArray(server.chunkBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES))
            while (consumed < task.confirmedOffset) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), task.confirmedOffset - consumed).toInt())
                if (count < 0) throw IllegalStateException("source-shorter-than-resume-offset")
                digest.update(buffer, 0, count)
                consumed += count
            }
            while (consumed < task.totalBytes) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), task.totalBytes - consumed).toInt())
                if (count < 0) throw IllegalStateException("source-changed")
                val chunk = buffer.copyOf(count)
                digest.update(chunk)
                val status = client.patchUpload(original.sessionId, server.transferId, consumed, chunk)
                if (status.confirmedOffset != consumed + count) {
                    throw FileTransferHttpException("invalid server upload offset", reasonCode = "protocol")
                }
                consumed = status.confirmedOffset
                task = task.copy(confirmedOffset = consumed, state = DshGenericTransferState.RUNNING, updatedAt = System.currentTimeMillis())
                persistence.saveTransfer(task)
            }
            if (input.read() >= 0) throw IllegalStateException("source-changed")
        } ?: throw IllegalStateException("source-unavailable")
        val digestHex = digest.digest().hex()
        val completed = client.commitUpload(original.sessionId, server.transferId, digestHex)
        val finished = task.copy(
            state = if (completed.status == "skipped") DshGenericTransferState.SKIPPED else DshGenericTransferState.COMPLETED,
            confirmedOffset = original.totalBytes,
            sha256 = digestHex,
            updatedAt = System.currentTimeMillis(),
        )
        persistence.saveTransfer(finished)
        notify(finished, DshFileTransferNotificationStage.COMPLETED)
    }

    private suspend fun runDownload(client: DshFileBrowserV1Client, original: DshGenericFileTransfer) {
        val server = resolveDownloadTransfer(client, original)
        if (server.size !in 0..MAX_FILE_BYTES || server.maxFileBytes !in 1..MAX_FILE_BYTES || server.size > server.maxFileBytes) {
            throw FileTransferHttpException("file exceeds transfer limit", reasonCode = FILE_TOO_LARGE_ERROR)
        }
        val partial = partialFile(original).also { it.parentFile?.mkdirs() }
        if (downloadPartialMustReset(original, server, partial.length())) partial.delete()
        var offset = partial.length()
        var task = original.copy(
            serverTransferId = server.transferId,
            totalBytes = server.size,
            confirmedOffset = offset,
            sha256 = server.sha256,
        )
        persistence.saveTransfer(task)
        while (offset < server.size) {
            val end = minOf(server.size - 1, offset + server.chunkBytes.coerceIn(MIN_CHUNK_BYTES, MAX_CHUNK_BYTES) - 1)
            FileOutputStream(partial, true).use { output ->
                client.downloadChunk(original.sessionId, server.transferId, offset, end, output)
            }
            val nextOffset = partial.length()
            if (nextOffset !in (offset + 1)..server.size) {
                throw FileTransferHttpException("invalid downloaded length", reasonCode = "protocol")
            }
            offset = nextOffset
            task = task.copy(confirmedOffset = offset, state = DshGenericTransferState.RUNNING, updatedAt = System.currentTimeMillis())
            persistence.saveTransfer(task)
        }
        val digest = hashFile(partial)
        if (server.sha256 == null || !digest.equals(server.sha256, ignoreCase = true)) {
            partial.delete()
            persistence.saveTransfer(resetDownloadProgress(task))
            throw FileTransferHttpException("download sha256 mismatch", reasonCode = "file-corrupt")
        }
        client.commitDownload(original.sessionId, server.transferId, server.size, digest)
        val copied = copyToPhoneDestination(task, partial)
        partial.delete()
        val finished = task.copy(
            state = if (copied) DshGenericTransferState.COMPLETED else DshGenericTransferState.SKIPPED,
            confirmedOffset = server.size,
            sha256 = digest,
            updatedAt = System.currentTimeMillis(),
        )
        persistence.saveTransfer(finished)
        notify(finished, DshFileTransferNotificationStage.COMPLETED)
    }

    private suspend fun resolveDownloadTransfer(
        client: DshFileBrowserV1Client,
        task: DshGenericFileTransfer,
    ): DshBrowserTransfer {
        val transferId = task.serverTransferId ?: return client.createDownload(task.sessionId, task.sourceReference)
        return try {
            client.transferStatus(task.sessionId, transferId)
        } catch (error: FileTransferHttpException) {
            if (error.statusCode != 404 && error.reasonCode !in MISSING_TRANSFER_ERRORS) throw error
            client.createDownload(task.sessionId, task.sourceReference)
        }
    }

    /** Returns false only when an explicit SKIP policy retains the existing target. */
    private fun copyToPhoneDestination(task: DshGenericFileTransfer, partial: File): Boolean {
        val rootUri = Uri.parse(task.destinationReference)
        val parent = localBrowser.ensureDirectory(rootUri, task.relativePath.substringBeforeLast('/', ""))
            ?: throw IllegalStateException("destination-directory-unavailable")
        val requestedName = task.relativePath.substringAfterLast('/')
        val existing = localBrowser.findChild(parent.uri, requestedName)
        if (existing != null && task.conflictPolicy == DshFileConflictPolicy.ERROR) {
            throw FileTransferHttpException("destination already exists", 409, reasonCode = "name-conflict")
        }
        if (existing != null && task.conflictPolicy == DshFileConflictPolicy.SKIP) return false
        if (existing != null && task.conflictPolicy == DshFileConflictPolicy.OVERWRITE) {
            replacePhoneFile(parent, existing, requestedName, partial)
            return true
        }
        val name = if (existing == null) requestedName else keepBothPhoneName(parent, requestedName)
        writeNewPhoneFile(parent, name, partial)
        return true
    }

    private fun writeNewPhoneFile(parent: DocumentFile, name: String, partial: File): DocumentFile {
        val target = localBrowser.createFile(parent.uri, "application/octet-stream", name)
            ?: throw IllegalStateException("destination-create-failed")
        try {
            localBrowser.resolver().openOutputStream(target.uri, "w")?.use { output ->
                FileInputStream(partial).use { input -> input.copyTo(output, COPY_BUFFER_BYTES) }
            } ?: throw IllegalStateException("destination-write-failed")
            return target
        } catch (error: Throwable) {
            localBrowser.delete(target.uri)
            throw error
        }
    }

    /**
     * SAF has no portable replace call. Stage the complete bytes first, then keep the old
     * document under a rollback name while the staged document takes its final name. A provider
     * without create/rename/delete support is refused instead of deleting the user's old file.
     */
    private fun replacePhoneFile(
        parent: DocumentFile,
        existing: DocumentFile,
        requestedName: String,
        partial: File,
    ) {
        val parentCapabilities = localBrowser.capabilities(parent.uri)
        val existingCapabilities = localBrowser.capabilities(existing.uri)
        if (!parentCapabilities.supportsCreate || !existingCapabilities.supportsRename || !existingCapabilities.supportsDelete) {
            throw FileTransferHttpException("provider cannot safely replace destination", 409, reasonCode = "name-conflict")
        }
        val nonce = UUID.randomUUID().toString().replace("-", "")
        val staging = writeNewPhoneFile(parent, "dsh-transfer-$nonce.tmp", partial)
        val stagingCapabilities = localBrowser.capabilities(staging.uri)
        if (!stagingCapabilities.supportsRename || !stagingCapabilities.supportsDelete) {
            localBrowser.delete(staging.uri)
            throw FileTransferHttpException("provider cannot safely replace destination", 409, reasonCode = "name-conflict")
        }
        val backupName = "dsh-replaced-$nonce.bak"
        val backup = localBrowser.rename(existing.uri, backupName)
        if (backup == null) {
            localBrowser.delete(staging.uri)
            throw FileTransferHttpException("provider cannot safely stage existing destination", 409, reasonCode = "name-conflict")
        }
        val replacement = localBrowser.rename(staging.uri, requestedName)
        if (replacement == null) {
            localBrowser.rename(backup.uri, requestedName)
            localBrowser.delete(staging.uri)
            throw IllegalStateException("destination-replace-failed")
        }
        // A failed cleanup can leave a harmless backup, but never destroys either complete copy.
        localBrowser.delete(backup.uri)
    }

    private fun keepBothPhoneName(parent: DocumentFile, requestedName: String): String {
        val dot = requestedName.lastIndexOf('.').takeIf { it > 0 } ?: requestedName.length
        val stem = requestedName.substring(0, dot)
        val extension = requestedName.substring(dot)
        for (index in 1..MAX_NAME_ATTEMPTS) {
            val candidate = "$stem ($index)$extension"
            if (localBrowser.findChild(parent.uri, candidate) == null) return candidate
        }
        throw IllegalStateException("name-conflict")
    }

    private fun keepBothPhoneDirectoryName(parent: DocumentFile, requestedName: String): String {
        for (index in 1..MAX_NAME_ATTEMPTS) {
            val candidate = "$requestedName ($index)"
            if (localBrowser.findChild(parent.uri, candidate) == null) return candidate
        }
        throw IllegalStateException("name-conflict")
    }

    private suspend fun resolveBatchConflict(
        ref: DshSessionRef,
        conflict: DshGenericFileTransfer,
        policy: DshFileConflictPolicy,
    ) {
        val tasks = persistence.transfersForSession(ref.hostId.value, ref.sessionId)
            .filter { it.batchId == conflict.batchId && it.state !in TERMINAL_STATES && it.isRetryable }
        if (tasks.isEmpty()) return
        tasks.forEach { stopRunningTask(ref, it.transferId) }
        tasks.forEach { task ->
            persistence.getTransfer(ref.hostId.value, ref.sessionId, task.transferId)?.serverTransferId?.let { serverId ->
                runtimes.fileBrowserClient(ref.hostId)?.runCatching { cancelTransfer(ref.sessionId, serverId) }
            }
        }
        val latest = tasks.mapNotNull { persistence.getTransfer(ref.hostId.value, ref.sessionId, it.transferId) }
        val client = requireClient(ref.hostId)
        val windows = client.describe(ref.sessionId).platform.equals("win32", ignoreCase = true)
        val groupedRoots = if (policy == DshFileConflictPolicy.KEEP_BOTH) {
            latest.filter { it.direction == DshBrowserTransferDirection.UPLOAD }
                .mapNotNull { task -> directoryRoot(task.relativePath)?.let { it to task } }
                .groupBy({ it.first }, { it.second })
        } else {
            emptyMap()
        }
        val remappedRoots = linkedMapOf<String, UniqueRemoteDirectory>()
        groupedRoots.forEach { (root, group) ->
            remappedRoots[root] = createUniqueRemoteDirectory(
                client,
                ref.sessionId,
                uploadBatchBase(group.first(), windows),
                root,
                windows,
            )
        }
        val created = remappedRoots.values.mapTo(mutableSetOf()) { it.path }
        val restarted = latest.map { task ->
            val root = if (task.direction == DshBrowserTransferDirection.UPLOAD) directoryRoot(task.relativePath) else null
            val remapped = root?.let(remappedRoots::get)
            val relative = remapped?.let { remapUploadRelativePath(task.relativePath, it.name) } ?: task.relativePath
            val destination = if (remapped == null) {
                task.destinationReference
            } else {
                ensureRemoteDirectory(
                    client,
                    ref.sessionId,
                    uploadBatchBase(task, windows),
                    relative.substringBeforeLast('/', ""),
                    windows,
                    created,
                )
            }
            task.copy(
                serverTransferId = null,
                destinationReference = destination,
                relativePath = relative,
                conflictPolicy = if (remapped == null) policy else DshFileConflictPolicy.ERROR,
                state = DshGenericTransferState.QUEUED,
                confirmedOffset = 0L,
                errorCode = null,
                updatedAt = System.currentTimeMillis(),
            )
        }
        for (task in restarted) persistence.saveTransfer(task)
        restarted.forEach(::start)
    }

    private suspend fun restartWithPolicy(ref: DshSessionRef, original: DshGenericFileTransfer, policy: DshFileConflictPolicy) {
        stopRunningTask(ref, original.transferId)
        val latest = latestTaskOr(original)
        latest.serverTransferId?.let { serverId ->
            runtimes.fileBrowserClient(ref.hostId)?.runCatching { cancelTransfer(ref.sessionId, serverId) }
        }
        val restarted = latest.copy(
            serverTransferId = null,
            conflictPolicy = policy,
            state = DshGenericTransferState.QUEUED,
            confirmedOffset = 0L,
            errorCode = null,
            updatedAt = System.currentTimeMillis(),
        )
        persistence.saveTransfer(restarted)
        start(restarted)
    }

    private suspend fun stopRunningTask(ref: DshSessionRef, transferId: String) {
        jobs.remove(jobKey(ref.hostId.value, ref.sessionId, transferId))?.cancelAndJoin()
    }

    private suspend fun latestTaskOr(fallback: DshGenericFileTransfer): DshGenericFileTransfer = persistence.getTransfer(fallback.hostId, fallback.sessionId, fallback.transferId) ?: fallback

    private suspend fun ensureRemoteDirectory(
        client: DshFileBrowserV1Client,
        sessionId: String,
        base: String,
        relativeDirectory: String,
        windows: Boolean,
        created: MutableSet<String>,
    ): String {
        var current = base.trimEnd('/', '\\')
        for (component in relativeDirectory.split('/').filter { it.isNotBlank() }) {
            current = remoteJoin(current, component, windows)
            if (!created.add(current)) continue
            try {
                client.createDirectory(sessionId, remoteParent(current, windows), component)
            } catch (error: FileTransferHttpException) {
                if (error.statusCode != 409) throw error
                if (client.stat(sessionId, current).kind != DshBrowserEntryKind.DIRECTORY) throw error
            }
        }
        return current
    }

    /** Atomically reserves a root directory, so a directory KEEP_BOTH policy cannot rename leaves independently. */
    private suspend fun createUniqueRemoteDirectory(
        client: DshFileBrowserV1Client,
        sessionId: String,
        parent: String,
        requestedName: String,
        windows: Boolean,
    ): UniqueRemoteDirectory {
        for (index in 0..MAX_NAME_ATTEMPTS) {
            val candidate = if (index == 0) requestedName else "$requestedName ($index)"
            try {
                val created = client.createDirectory(sessionId, parent, candidate)
                return UniqueRemoteDirectory(created.name, created.path)
            } catch (error: FileTransferHttpException) {
                if (error.statusCode != 409) throw error
            }
        }
        throw FileTransferHttpException("could not allocate a unique directory name", reasonCode = "name-conflict")
    }

    private fun enumeratePhoneDirectory(
        directoryUri: Uri,
        relativeDirectory: String,
        rootName: String,
        directories: MutableList<PhoneDirectory>,
        output: MutableList<PhoneSource>,
    ) {
        localBrowser.list(directoryUri).forEach { child ->
            val relativePath = "$relativeDirectory/${child.name}"
            when {
                child.isDirectory -> {
                    directories += PhoneDirectory(relativePath, rootName)
                    enumeratePhoneDirectory(child.uri, relativePath, rootName, directories, output)
                }

                else -> localBrowser.document(child.uri)
                    ?.takeIf { it.isFile }
                    ?.let { output += PhoneSource(it, relativePath, rootName) }
            }
        }
    }

    private fun partialFile(task: DshGenericFileTransfer): File = File(context.noBackupFilesDir, "dsh-file-browser-partials/${task.hostId.hashCode().toUInt()}/${task.transferId}.part")

    private fun requireClient(hostId: HostId): DshFileBrowserV1Client = runtimes.fileBrowserClient(hostId)
        ?: throw FileTransferHttpException("Host runtime is unavailable", reasonCode = "host-offline")

    private fun notify(task: DshGenericFileTransfer, stage: DshFileTransferNotificationStage) {
        notifications.showFileTransferStatus(
            session = DshSessionRef(HostId(task.hostId), task.sessionId),
            transferId = task.transferId,
            stage = stage,
        )
    }

    private fun jobKey(hostId: String, sessionId: String, transferId: String) = "$hostId\u0000$sessionId\u0000$transferId"

    private data class PhoneSource(val document: DocumentFile, val relativePath: String, val directoryRoot: String?)
    private data class PhoneDirectory(val relativePath: String, val directoryRoot: String)
    private data class UniqueRemoteDirectory(val name: String, val path: String)

    private companion object {
        const val FILE_BROWSER_LOG_TAG = "DshFileBrowser"
        const val HOST_PARALLEL_FILES = 2
        const val GLOBAL_PARALLEL_FILES = 4
        const val MAX_FILE_BYTES = 1024L * 1024 * 1024
        const val MIN_CHUNK_BYTES = 64 * 1024
        const val MAX_CHUNK_BYTES = 4 * 1024 * 1024
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val MAX_NAME_ATTEMPTS = 10_000
        val TERMINAL_STATES = setOf(
            DshGenericTransferState.COMPLETED,
            DshGenericTransferState.SKIPPED,
            DshGenericTransferState.CANCELLED,
        )
    }
}

/** Automatic startup recovery never bypasses a user-owned conflict decision. */
internal val DshGenericFileTransfer.isAutomaticallyRecoverable: Boolean
    get() = isRetryable && state in setOf(
        DshGenericTransferState.QUEUED,
        DshGenericTransferState.RUNNING,
        DshGenericTransferState.PAUSED,
    )

/** Replaces only a selected upload directory's root, retaining all descendants. */
internal fun remapUploadRelativePath(relativePath: String, replacementRoot: String): String = replacementRoot + relativePath.substringAfter('/', missingDelimiterValue = "").let {
    if (it.isBlank()) "" else "/$it"
}

internal fun directoryRoot(relativePath: String): String? = relativePath.substringBefore('/').takeIf { '/' in relativePath }

/** Preserves server transfer identity and confirmed progress from the latest durable snapshot. */
internal fun transferAfterBrowserError(
    latest: DshGenericFileTransfer,
    reasonCode: String,
    waitingForConflict: Boolean,
): DshGenericFileTransfer = latest.copy(
    state = when {
        waitingForConflict -> DshGenericTransferState.WAITING_CONFLICT
        reasonCode in NON_RETRYABLE_TRANSFER_ERRORS -> DshGenericTransferState.FAILED
        else -> DshGenericTransferState.PAUSED
    },
    errorCode = reasonCode,
    updatedAt = System.currentTimeMillis(),
)

internal fun downloadPartialMustReset(
    persisted: DshGenericFileTransfer,
    server: DshBrowserTransfer,
    partialLength: Long,
): Boolean {
    if (partialLength <= 0L) return false
    if (partialLength > server.size) return true
    if (persisted.serverTransferId == null || persisted.serverTransferId != server.transferId) return true
    if (persisted.totalBytes != server.size) return true
    val persistedHash = persisted.sha256 ?: return false
    val serverHash = server.sha256 ?: return true
    return !persistedHash.equals(serverHash, ignoreCase = true)
}

internal fun resetDownloadProgress(task: DshGenericFileTransfer): DshGenericFileTransfer = task.copy(
    serverTransferId = null,
    confirmedOffset = 0L,
    sha256 = null,
)

private val MISSING_TRANSFER_ERRORS = setOf("not-found", "transfer-not-found", "unknown-transfer")

private fun uploadBatchBase(task: DshGenericFileTransfer, windows: Boolean): String {
    var base = task.destinationReference
    task.relativePath.substringBeforeLast('/', "").split('/').filter { it.isNotBlank() }.asReversed().forEach {
        base = remoteParent(base, windows)
    }
    return base
}

private fun remoteJoin(parent: String, child: String, windows: Boolean): String = parent.trimEnd('/', '\\') + if (windows) "\\$child" else "/$child"

private fun remoteParent(path: String, windows: Boolean): String = path.substringBeforeLast(if (windows) '\\' else '/', path)

private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

private fun hashFile(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().hex()
}
