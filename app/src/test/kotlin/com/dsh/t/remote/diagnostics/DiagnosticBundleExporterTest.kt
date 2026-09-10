package com.dsh.t.remote.diagnostics

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.connectbot.di.CoroutineDispatchers
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DiagnosticBundleExporterTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dispatchers = CoroutineDispatchers(
        default = Dispatchers.Unconfined,
        io = Dispatchers.Unconfined,
        main = Dispatchers.Unconfined,
    )

    @Before
    fun setUp() {
        diagnosticDirectories().forEach(File::deleteRecursively)
    }

    @After
    fun tearDown() {
        diagnosticDirectories().forEach(File::deleteRecursively)
    }

    @Test
    fun `host tokens remain correlatable across process instances without exposing raw ids`() {
        val rawHost = "private-host.example"
        val first = SafeDiagnosticLog(context, dispatchers).token("host", rawHost)
        val second = SafeDiagnosticLog(context, dispatchers).token("host", rawHost)

        assertThat(second).isEqualTo(first)
        assertThat(second).doesNotContain(rawHost)
    }

    @Test
    fun `stream failure records retain bounded operation and reason`() = runTest {
        val log = SafeDiagnosticLog(context, dispatchers)
        log.record(
            category = "runtime",
            operation = "event_stream",
            outcome = "failed",
            hostId = "private-host",
            generation = 4,
            phase = "mux",
            reasonCode = "stream_overflow",
        )
        val row = log.snapshot().map(::JSONObject).last()
        assertThat(row.getString("operation")).isEqualTo("event_stream")
        assertThat(row.getString("phase")).isEqualTo("mux")
        assertThat(row.getString("reasonCode")).isEqualTo("stream_overflow")
        assertThat(row.toString()).doesNotContain("private-host")
    }

    @Test
    fun `export contains useful allow-listed metadata but no conversation content`() = runTest {
        val sensitiveHost = "private-host.example"
        val sensitiveSession = "session-secret-123"
        val sensitiveConversation = "MY_PRIVATE_CHAT_BODY_8f49b6"
        val log = SafeDiagnosticLog(context, dispatchers)
        log.record(
            category = "runtime",
            operation = "host_state",
            outcome = "error",
            hostId = sensitiveHost,
            sessionId = sensitiveSession,
            eventType = "approval/asked",
            seq = 481,
            generation = 7,
            statusCode = 503,
            errorClass = "SocketTimeoutException",
        )
        log.record(
            category = sensitiveConversation,
            operation = sensitiveConversation,
            outcome = sensitiveConversation,
            errorClass = sensitiveConversation,
        )
        log.record(
            category = "cache",
            operation = "history_preview",
            outcome = "success",
            hostId = sensitiveHost,
            sessionId = sensitiveSession,
            durationMs = 42,
            count = 64,
        )
        log.recordCrash(IllegalStateException(sensitiveConversation))

        val archive = DiagnosticBundleExporter(context, log, dispatchers).export()
        assertThat(archive).exists()

        ZipFile(archive).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            assertThat(names).containsExactlyInAnyOrder(
                "manifest.json",
                "environment.json",
                "events.jsonl",
                "README.txt",
                "checksums.sha256",
            )
            assertThat(names).noneMatch { it.contains("logcat", ignoreCase = true) }

            val allText = names.joinToString("\n") { name ->
                zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
            }
            assertThat(allText)
                .doesNotContain(sensitiveHost)
                .doesNotContain(sensitiveSession)
                .doesNotContain(sensitiveConversation)
                .doesNotContain("IllegalStateException: $sensitiveConversation")
            assertThat(allText)
                .contains("SocketTimeoutException")
                .contains("IllegalStateException")
                .contains("conversationTextIncluded\": false")

            val eventRows = zip.getInputStream(zip.getEntry("events.jsonl"))
                .bufferedReader()
                .useLines { rows -> rows.filter(String::isNotBlank).map(::JSONObject).toList() }
            assertThat(eventRows.map { it.optString("eventType") }).contains("approval/asked")
            assertThat(eventRows.map { it.optString("category") }).contains("other")
            assertThat(eventRows.map { it.optString("category") }).contains("cache")
            assertThat(eventRows.map { it.optString("operation") }).contains("history_preview")

            val checksums = zip.getInputStream(zip.getEntry("checksums.sha256"))
                .bufferedReader()
                .useLines { rows ->
                    rows.filter(String::isNotBlank).associate { row ->
                        val (hash, name) = row.split("  ", limit = 2)
                        name to hash
                    }
                }
            checksums.forEach { (name, expected) ->
                val bytes = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
                assertThat(sha256(bytes)).isEqualTo(expected)
            }
        }
    }

    private fun diagnosticDirectories(): List<File> = listOf(
        File(context.cacheDir, "diagnostics"),
        File(context.noBackupFilesDir, "diagnostics"),
    )

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
