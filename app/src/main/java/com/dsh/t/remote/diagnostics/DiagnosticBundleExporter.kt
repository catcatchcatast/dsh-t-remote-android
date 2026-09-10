package com.dsh.t.remote.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.withContext
import org.connectbot.BuildConfig
import org.connectbot.di.CoroutineDispatchers
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DiagnosticBundleExporter @Inject constructor(
    @ApplicationContext private val context: Context,
    private val log: SafeDiagnosticLog,
    private val dispatchers: CoroutineDispatchers,
) {
    suspend fun export(): File = withContext(dispatchers.io) {
        val rows = log.snapshot()
        val entries = linkedMapOf<String, ByteArray>()
        entries["manifest.json"] = manifest(rows.size).toBytes()
        entries["environment.json"] = environment().toBytes()
        entries["events.jsonl"] = rows.joinToString("\n", postfix = if (rows.isEmpty()) "" else "\n").toByteArray()
        entries["README.txt"] = README.toByteArray(Charsets.UTF_8)
        entries["checksums.sha256"] = entries.entries.joinToString("\n", postfix = "\n") { (name, bytes) ->
            "${sha256(bytes)}  $name"
        }.toByteArray(Charsets.UTF_8)

        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        directory.listFiles { file -> file.name.startsWith("dsh-diagnostics-") && file.extension == "zip" }
            ?.sortedByDescending(File::lastModified)
            ?.drop(MAX_BUNDLES - 1)
            ?.forEach(File::delete)
        val output = File(directory, "dsh-diagnostics-${timestamp()}.zip")
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        log.record("export", "diagnostic_bundle", "success", count = rows.size)
        output
    }

    private fun manifest(eventCount: Int): JSONObject = JSONObject()
        .put("schemaVersion", 1)
        .put("generatedAt", System.currentTimeMillis())
        .put("eventCount", eventCount)
        .put(
            "contentPolicy",
            JSONObject()
                .put("conversationTextIncluded", false)
                .put("promptIncluded", false)
                .put("toolArgumentsIncluded", false)
                .put("hostAddressIncluded", false)
                .put("credentialsIncluded", false)
                .put("rawLogcatIncluded", false),
        )
        .put("files", JSONArray(listOf("manifest.json", "environment.json", "events.jsonl", "README.txt", "checksums.sha256")))

    private fun environment(): JSONObject {
        val activityManager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        val storage = StatFs(context.filesDir.absolutePath)
        return JSONObject()
            .put("applicationId", BuildConfig.APPLICATION_ID)
            .put("versionName", BuildConfig.VERSION_NAME)
            .put("versionCode", BuildConfig.VERSION_CODE)
            .put("buildType", BuildConfig.BUILD_TYPE)
            .put(
                "device",
                JSONObject()
                    .put("manufacturer", Build.MANUFACTURER)
                    .put("model", Build.MODEL)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("release", Build.VERSION.RELEASE)
                    .put("abis", JSONArray(Build.SUPPORTED_ABIS.toList())),
            )
            .put("locale", Locale.getDefault().toLanguageTag())
            .put(
                "memory",
                JSONObject()
                    .put("availableBytes", memory.availMem)
                    .put("totalBytes", memory.totalMem)
                    .put("thresholdBytes", memory.threshold)
                    .put("low", memory.lowMemory),
            )
            .put(
                "storage",
                JSONObject()
                    .put("availableBytes", storage.availableBytes)
                    .put("totalBytes", storage.totalBytes),
            )
    }

    private fun timestamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())

    private fun JSONObject.toBytes(): ByteArray = toString(2).toByteArray(Charsets.UTF_8)

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private companion object {
        const val MAX_BUNDLES = 3
        val README = """
            DSH T-remote privacy-safe diagnostics

            This archive contains allow-listed application, runtime, protocol and failure metadata.
            It intentionally excludes conversation text, prompts, assistant replies, reasoning text,
            tool arguments/results, paths, host addresses, usernames, credentials, authentication URLs,
            raw HTTP bodies and raw Android logcat output. Host/session references are one-way tokens.

            Use checksums.sha256 to verify all diagnostic entries before analysis.
        """.trimIndent()
    }
}
