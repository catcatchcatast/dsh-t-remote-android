package com.dsh.t.remote.diagnostics

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.connectbot.di.CoroutineDispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persisted allow-list diagnostic log. Its API intentionally has no free-form message, body,
 * path, command, prompt, or payload field, so conversation content cannot enter an export.
 */
@Singleton
class SafeDiagnosticLog @Inject constructor(
    @ApplicationContext context: Context,
    private val dispatchers: CoroutineDispatchers,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val lock = Any()
    private val memory = ArrayDeque<String>(MEMORY_ROWS)
    private val directory = File(context.noBackupFilesDir, "diagnostics")
    private val saltFile = File(directory, "token.salt")
    private val salt = loadOrCreateSalt()
    private val activeFile = File(directory, "events.jsonl")
    private val rotatedFile = File(directory, "events.previous.jsonl")
    private val writes = Channel<WriteRequest>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (request in writes) {
                when (request) {
                    is WriteRequest.Record -> appendRecord(request.value)
                    is WriteRequest.Flush -> request.completed.complete(Unit)
                }
            }
        }
    }

    fun token(scope: String, rawValue: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt)
        digest.update(scope.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        digest.update(rawValue.toByteArray(Charsets.UTF_8))
        return digest.digest().take(10).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    fun record(
        category: String,
        operation: String,
        outcome: String,
        hostId: String? = null,
        sessionId: String? = null,
        eventType: String? = null,
        seq: Long? = null,
        generation: Long? = null,
        durationMs: Long? = null,
        statusCode: Int? = null,
        count: Int? = null,
        errorClass: String? = null,
        phase: String? = null,
        reasonCode: String? = null,
        currentSeq: Long? = null,
        targetSeq: Long? = null,
        attempt: Int? = null,
        correlationId: String? = null,
    ) {
        writes.trySend(
            WriteRequest.Record(
                DiagnosticRecord(
                    category, operation, outcome, hostId, sessionId, eventType, seq,
                    generation, durationMs, statusCode, count, errorClass, phase, reasonCode,
                    currentSeq, targetSeq, attempt, correlationId,
                ),
            ),
        )
    }

    /** Synchronous last-chance record containing only exception class and code locations. */
    fun recordCrash(throwable: Throwable) {
        val row = safeRow(
            category = "app",
            operation = "uncaught_exception",
            outcome = "failed",
            errorClass = throwable.javaClass.simpleName,
        ).apply {
            put(
                "stack",
                JSONArray().apply {
                    throwable.stackTrace.take(MAX_STACK_FRAMES).forEach { frame ->
                        put(
                            JSONObject()
                                .put("class", safeSymbol(frame.className, "unknown"))
                                .put("method", safeSymbol(frame.methodName, "unknown"))
                                .put("file", safeSymbol(frame.fileName ?: "unknown", "unknown"))
                                .put("line", frame.lineNumber),
                        )
                    }
                },
            )
        }.toString()
        synchronized(lock) {
            runCatching { appendLocked(row) }
        }
    }

    suspend fun snapshot(): List<String> = withContext(dispatchers.io) {
        val flushed = CompletableDeferred<Unit>()
        writes.send(WriteRequest.Flush(flushed))
        flushed.await()
        val persisted = synchronized(lock) {
            listOf(rotatedFile, activeFile).flatMap { file ->
                if (file.isFile) file.readLines(Charsets.UTF_8) else emptyList()
            }
        }
        val current = synchronized(lock) { memory.toList() }
        (persisted + current).distinctBy { row ->
            runCatching { JSONObject(row).optString("id") }.getOrDefault(row)
        }.takeLast(MAX_EXPORT_ROWS)
    }

    private fun appendRecord(record: DiagnosticRecord) {
        val row = safeRow(
            record.category, record.operation, record.outcome, record.hostId, record.sessionId,
            record.eventType, record.seq, record.generation, record.durationMs, record.statusCode,
            record.count, record.errorClass, record.phase, record.reasonCode, record.currentSeq,
            record.targetSeq, record.attempt, record.correlationId,
        ).toString()
        synchronized(lock) {
            while (memory.size >= MEMORY_ROWS) memory.removeFirst()
            memory.addLast(row)
            appendLocked(row)
        }
    }

    private fun appendLocked(row: String) {
        directory.mkdirs()
        if (activeFile.length() >= MAX_FILE_BYTES) {
            if (rotatedFile.exists()) rotatedFile.delete()
            activeFile.renameTo(rotatedFile)
        }
        activeFile.appendText(row + "\n", Charsets.UTF_8)
    }

    private fun loadOrCreateSalt(): ByteArray = synchronized(lock) {
        runCatching { saltFile.readBytes().takeIf { it.size == TOKEN_SALT_BYTES } }
            .getOrNull()
            ?: ByteArray(TOKEN_SALT_BYTES).also { generated ->
                SecureRandom().nextBytes(generated)
                directory.mkdirs()
                val temporary = File(directory, "token.salt.tmp")
                temporary.writeBytes(generated)
                if (!temporary.renameTo(saltFile)) {
                    saltFile.writeBytes(generated)
                    temporary.delete()
                }
            }
    }

    private fun safeRow(
        category: String,
        operation: String,
        outcome: String,
        hostId: String? = null,
        sessionId: String? = null,
        eventType: String? = null,
        seq: Long? = null,
        generation: Long? = null,
        durationMs: Long? = null,
        statusCode: Int? = null,
        count: Int? = null,
        errorClass: String? = null,
        phase: String? = null,
        reasonCode: String? = null,
        currentSeq: Long? = null,
        targetSeq: Long? = null,
        attempt: Int? = null,
        correlationId: String? = null,
    ): JSONObject = JSONObject()
        .put("schemaVersion", 2)
        .put("id", UUID.randomUUID().toString())
        .put("time", System.currentTimeMillis())
        .put("category", allowListedCode(category, ALLOWED_CATEGORIES, "other"))
        .put("operation", allowListedCode(operation, ALLOWED_OPERATIONS, "unknown"))
        .put("outcome", allowListedCode(outcome, ALLOWED_OUTCOMES, "unknown"))
        .apply {
            hostId?.let { put("host", token("host", it)) }
            sessionId?.let { put("session", token("session", "$hostId\u0000$it")) }
            eventType?.let { put("eventType", safeEventType(it)) }
            seq?.let { put("seq", it.coerceAtLeast(0L)) }
            generation?.let { put("generation", it.coerceAtLeast(0L)) }
            durationMs?.let { put("durationMs", it.coerceIn(0L, MAX_DURATION_MS)) }
            statusCode?.let { put("statusCode", it.coerceIn(0, 999)) }
            count?.let { put("count", it.coerceIn(0, 1_000_000)) }
            errorClass?.let { put("errorClass", safeErrorClass(it)) }
            phase?.let { put("phase", safeCode(it)) }
            reasonCode?.let { put("reasonCode", safeCode(it)) }
            currentSeq?.let { put("currentSeq", it.coerceAtLeast(0L)) }
            targetSeq?.let { put("targetSeq", it.coerceAtLeast(0L)) }
            attempt?.let { put("attempt", it.coerceIn(0, 10_000)) }
            correlationId?.let { put("correlation", token("correlation", it)) }
        }

    private fun allowListedCode(value: String, allowed: Set<String>, fallback: String): String = value.lowercase().takeIf(allowed::contains) ?: fallback

    private fun safeEventType(value: String): String = value.lowercase()
        .takeIf { SAFE_EVENT_TYPE.matches(it) } ?: "invalid/event-type"

    private fun safeCode(value: String): String = value.lowercase().takeIf(SAFE_CODE::matches) ?: "invalid"

    private fun safeSymbol(value: String, fallback: String): String = value.takeIf { SAFE_SYMBOL.matches(it) } ?: fallback

    private fun safeErrorClass(value: String): String = value.takeIf { candidate ->
        SAFE_SYMBOL.matches(candidate) && (
            candidate in ALLOWED_ERROR_CLASSES ||
                ERROR_CLASS_SUFFIXES.any(candidate::endsWith)
            )
    } ?: "Throwable"

    private companion object {
        const val MEMORY_ROWS = 1_000
        const val MAX_EXPORT_ROWS = 10_000
        const val MAX_STACK_FRAMES = 40
        const val TOKEN_SALT_BYTES = 32
        const val MAX_FILE_BYTES = 1_048_576L
        const val MAX_DURATION_MS = 86_400_000L
        val ALLOWED_CATEGORIES = setOf("app", "cache", "export", "protocol", "runtime", "translation")
        val ALLOWED_OPERATIONS = setOf(
            "api_failure",
            "blank_session_cleanup",
            "conversation_event",
            "describe",
            "event_stream",
            "diagnostic_bundle",
            "file_transfer",
            "host_state",
            "host_diagnostic",
            "history_compaction",
            "sync_snapshot",
            "sync_content",
            "history_complete",
            "history_preview",
            "process_start",
            "process_stop",
            "session_create",
            "session_model_select",
            "session_models",
            "session_prompt",
            "translate",
            "uncaught_exception",
        )
        val ALLOWED_OUTCOMES = setOf(
            "cache_hit",
            "action_required",
            "connecting",
            "disconnected",
            "error",
            "failed",
            "incompatible",
            "online",
            "projected",
            "received",
            "reconnecting",
            "success",
            "mismatch",
            "unavailable",
            "unknown",
            "unsupported",
        )
        val ALLOWED_ERROR_CLASSES = setOf("HostMismatch", "Protocol", "Rpc", "Transport")
        val ERROR_CLASS_SUFFIXES = setOf("Error", "Exception", "Failure", "Throwable")
        val SAFE_EVENT_TYPE = Regex("[a-z0-9_.-]{1,64}/[a-z0-9_.-]{1,64}")
        val SAFE_CODE = Regex("[a-z0-9_.-]{1,64}")
        val SAFE_SYMBOL = Regex("[A-Za-z0-9_.$-]{1,160}")
    }

    private data class DiagnosticRecord(
        val category: String,
        val operation: String,
        val outcome: String,
        val hostId: String?,
        val sessionId: String?,
        val eventType: String?,
        val seq: Long?,
        val generation: Long?,
        val durationMs: Long?,
        val statusCode: Int?,
        val count: Int?,
        val errorClass: String?,
        val phase: String?,
        val reasonCode: String?,
        val currentSeq: Long?,
        val targetSeq: Long?,
        val attempt: Int?,
        val correlationId: String?,
    )

    private sealed interface WriteRequest {
        data class Record(val value: DiagnosticRecord) : WriteRequest
        data class Flush(val completed: CompletableDeferred<Unit>) : WriteRequest
    }
}
