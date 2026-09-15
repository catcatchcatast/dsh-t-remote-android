/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */

package com.dsh.t.remote.dsh


import com.dsh.t.remote.filetransfer.FileTransferRequestBody
import com.dsh.t.remote.filetransfer.FileTransferStreamResponse
import com.dsh.t.remote.filetransfer.FileTransferTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** HTTP/SSE implementation bound to one SSH loopback forward; redirects are never followed. */
class LoopbackDshTransport(
    private val localPort: Int,
    private val ioDispatcher: CoroutineDispatcher,
    private val connectTimeoutMillis: Int = 10_000,
    private val readTimeoutMillis: Int = 30_000,
    private val authSession: LoopbackDshAuthSession? = null,
) : HttpTransport,
    SseTransport,
    FileTransferTransport {
    init {
        require(localPort in 1024..65535) { "localPort must be between 1024 and 65535" }
        authSession?.let { session ->
            require(session.localPort == localPort) { "authSession must use this transport's localPort" }
        }
        require(connectTimeoutMillis in 1..60_000) { "connect timeout is invalid" }
        require(readTimeoutMillis in 1..300_000) { "read timeout is invalid" }
    }

    override suspend fun get(
        path: String,
        headers: Map<String, String>,
    ): HttpTransportResponse = executeRpc("GET", path, headers, null)

    override suspend fun post(
        path: String,
        body: String,
        headers: Map<String, String>,
    ): HttpTransportResponse {
        val bytes = body.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_REQUEST_BYTES) { "DSH request body is too large" }
        return executeRpc("POST", path, headers, bytes.toRequestBody(null))
    }

    private suspend fun executeRpc(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: RequestBody?,
    ): HttpTransportResponse {
        requirePath(path)
        val requestHeaders = loopbackAuthHeaders(headers, HTTP_ALLOWED_HEADERS, authSession)
        val request = Request.Builder()
            .url("http://$LOOPBACK_HOST:$localPort$path")
            .method(method, body)
            .header("Connection", "close")
            .apply {
                requestHeaders.forEach { (name, value) ->
                    require(!value.contains('\r') && !value.contains('\n')) {
                        "DSH transport header value is invalid"
                    }
                    header(name, value)
                }
            }
            .build()
        val call = rpcHttpClient.newCall(request)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            if (!continuation.isActive) return
                            try {
                                continuation.resume(
                                    HttpTransportResponse(
                                        statusCode = response.code,
                                        body = readOkHttpResponse(response),
                                        headers = response.headers.toMultimap()
                                            .mapValues { (_, values) -> values.joinToString(",") },
                                    ),
                                )
                            } catch (error: Throwable) {
                                if (continuation.isActive) continuation.resumeWithException(error)
                            }
                        }
                    }
                },
            )
        }
    }

    /**
     * Streams a bounded v2 file-transfer body through the existing SSH loopback forward.
     * OkHttp is used here because Android's HttpURLConnection rejects the PATCH verb.
     */
    override suspend fun execute(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: FileTransferRequestBody?,
    ): HttpTransportResponse = withContext(ioDispatcher) {
        require(method in FILE_TRANSFER_METHODS) { "unsupported file transfer HTTP method" }
        requirePath(path)
        val requestHeaders = loopbackAuthHeaders(headers, FILE_TRANSFER_ALLOWED_HEADERS, authSession)
        require(body == null || body.contentLength in 0..MAX_FILE_TRANSFER_REQUEST_BYTES) {
            "DSH file transfer request body is too large"
        }
        val requestBody = body?.let { streamingBody ->
            object : RequestBody() {
                override fun contentType(): MediaType? = null

                override fun contentLength(): Long = streamingBody.contentLength

                override fun writeTo(sink: okio.BufferedSink) {
                    streamingBody.writeTo(sink.outputStream())
                }
            }
        }
        val request = Request.Builder()
            .url("http://$LOOPBACK_HOST:$localPort$path")
            .method(method, requestBody)
            .apply {
                requestHeaders.forEach { (name, value) ->
                    require(!value.contains('\r') && !value.contains('\n')) { "DSH file transfer header value is invalid" }
                    header(name, value)
                }
            }
            .build()
        fileTransferHttpClient.newCall(request).execute().use { response ->
            HttpTransportResponse(
                statusCode = response.code,
                body = readOkHttpResponse(response),
                headers = response.headers.toMultimap().mapValues { (_, values) -> values.joinToString(",") },
            )
        }
    }

    override suspend fun executeTo(
        method: String,
        path: String,
        headers: Map<String, String>,
        output: java.io.OutputStream,
    ): FileTransferStreamResponse = withContext(ioDispatcher) {
        require(method == "GET") { "binary response streaming only supports GET" }
        requirePath(path)
        val requestHeaders = loopbackAuthHeaders(headers, FILE_TRANSFER_ALLOWED_HEADERS, authSession)
        val request = Request.Builder()
            .url("http://$LOOPBACK_HOST:$localPort$path")
            .get()
            .apply {
                requestHeaders.forEach { (name, value) ->
                    require(!value.contains('\r') && !value.contains('\n')) {
                        "DSH file transfer header value invalid"
                    }
                    header(name, value)
                }
            }
            .build()
        fileTransferHttpClient.newCall(request).execute().use { response ->
            val responseHeaders = response.headers.toMultimap().mapValues { (_, values) -> values.joinToString(",") }
            if (response.code !in 200..299) {
                return@use FileTransferStreamResponse(
                    statusCode = response.code,
                    headers = responseHeaders,
                    bytesWritten = 0L,
                    errorBody = readOkHttpResponse(response),
                )
            }
            var written = 0L
            response.body?.byteStream()?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (written + count > MAX_FILE_TRANSFER_RESPONSE_BYTES) {
                        throw IOException("DSH file transfer response chunk too large")
                    }
                    output.write(buffer, 0, count)
                    written += count
                }
            }
            output.flush()
            FileTransferStreamResponse(
                statusCode = response.code,
                headers = responseHeaders,
                bytesWritten = written,
            )
        }
    }

    override fun open(path: String, headers: Map<String, String>): Flow<String> = flow {
        val requestHeaders = loopbackAuthHeaders(headers, SSE_ALLOWED_HEADERS, authSession)
        val connection = open(path, "GET").apply {
            readTimeout = 0
            setRequestProperty("Accept", "text/event-stream")
        }
        try {
            applyHeaders(connection, requestHeaders, SSE_ALLOWED_HEADERS + "cookie")
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IOException("DSH event stream returned HTTP $status")
            }
            val contentType = connection.contentType.orEmpty().substringBefore(';').trim()
            if (!contentType.equals("text/event-stream", ignoreCase = true)) {
                throw IOException("DSH event stream returned an unexpected content type")
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(SSE_CHUNK_CHARS)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (count > 0) emit(String(buffer, 0, count))
                }
            }
        } finally {
            connection.disconnect()
        }
    }.flowOn(ioDispatcher)

    private fun open(path: String, method: String): HttpURLConnection {
        requirePath(path)
        return (URL("http", LOOPBACK_HOST, localPort, path).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = connectTimeoutMillis
            readTimeout = readTimeoutMillis
            setRequestProperty("Connection", "close")
        }
    }

    private fun readOkHttpResponse(response: Response): String {
        val stream = response.body?.byteStream() ?: return ""
        stream.use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8_192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_RESPONSE_BYTES) {
                    throw IOException("DSH response body is too large")
                }
                output.write(buffer, 0, count)
            }
            return output.toString(Charsets.UTF_8.name())
        }
    }

    private fun applyHeaders(
        connection: HttpURLConnection,
        headers: Map<String, String>,
        allowed: Set<String>,
    ) {
        headers.forEach { (name, value) ->
            val normalized = name.lowercase()
            require(normalized in allowed) { "DSH transport header is not allowed" }
            require(!value.contains('\r') && !value.contains('\n')) { "DSH transport header value is invalid" }
            connection.setRequestProperty(name, value)
        }
    }

    /**
     * v3 events/details carry bounded percent-encoded query fields; route validation remains
     * loopback-only and rejects path traversal.
     * ; history:
     */
    private fun requirePath(path: String) {
        val route = path.substringBefore('?')
        val query = path.substringAfter('?', missingDelimiterValue = "")
        require(route.startsWith("/api/") || route == "/api/respond") { "only DSH API paths are allowed" }
        require(".." !in route && '#' !in path && '\\' !in path) { "DSH API path is invalid" }
        require(query.length <= MAX_QUERY_CHARS && query.all { it.isLetterOrDigit() || it in "._~%=&-" }) {
            "DSH API query is invalid"
        }
        require(path.length <= MAX_PATH_CHARS) { "DSH API path is too long" }
    }
    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val MAX_PATH_CHARS = 256
        private const val MAX_QUERY_CHARS = 256
        private const val MAX_REQUEST_BYTES = 4 * 1024 * 1024
        private const val MAX_FILE_TRANSFER_REQUEST_BYTES = MAX_REQUEST_BYTES.toLong() + 16 * 1024
        private const val MAX_FILE_TRANSFER_RESPONSE_BYTES = 4L * 1024 * 1024 + 16 * 1024
        private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024
        private const val SSE_CHUNK_CHARS = 4_096
        private val HTTP_ALLOWED_HEADERS = setOf("content-type", "accept", "x-dsh-history-epoch")
        private val SSE_ALLOWED_HEADERS = setOf("accept", "last-event-id", "x-dsh-history-epoch")
        private val FILE_TRANSFER_METHODS = setOf("GET", "POST", "PATCH", "DELETE")
        private val FILE_TRANSFER_ALLOWED_HEADERS = setOf(
            "content-type",
            "x-session-id",
            "upload-offset",
            "x-chunk-sha256",
            "range",
            "if-match",
        )
    }

    private val fileTransferHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .build()

    private val rpcHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        .build()
}

/**
 * Production downlink transport for DSH network events. Current DSH web hosts expose
 * `/api/events.mux` and `/api/events.host` as receive-only WebSockets; the emitted JSON is
 * wrapped as an SSE data frame so the existing strict parser remains the single envelope parser.
 */
class LoopbackDshWebSocketTransport(
    private val localPort: Int,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .pingInterval(EVENT_STREAM_PING_SECONDS, TimeUnit.SECONDS)
        .build(),
    private val authSession: LoopbackDshAuthSession? = null,
) : SseTransport {
    init {
        require(localPort in 1024..65535) { "localPort must be between 1024 and 65535" }
        authSession?.let { session ->
            require(session.localPort == localPort) { "authSession must use this transport's localPort" }
        }
    }

    override fun open(path: String, headers: Map<String, String>): Flow<String> = callbackFlow {
        require(path == "/api/events.mux" || path == "/api/events.host") {
            "only DSH event paths are allowed"
        }
        val requestHeaders = loopbackAuthHeaders(headers, setOf("last-event-id"), authSession)
        val request = Request.Builder()
            .url("ws://127.0.0.1:$localPort$path")
            .apply { requestHeaders.forEach { (name, value) -> header(name, value) } }
            .build()
        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    trySend("data: $text\n\n")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, reason)
                    close()
                }

                override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                    val status = response?.code?.let { "HTTP $it: " }.orEmpty()
                    close(IOException("DSH WebSocket failed: $status${error.message.orEmpty()}", error))
                }
            },
        )
        awaitClose { socket.cancel() }
    }

    private companion object {
        const val EVENT_STREAM_PING_SECONDS = 15L
    }
}

/** Uses the network WebSocket carrier and falls back to SSE for compatible test/custom hosts. */
class NegotiatingDshEventTransport(
    private val webSocket: SseTransport,
    private val sse: SseTransport,
) : SseTransport {
    //v3 events are SSE by contract and
    // must not probe the legacy WebSocket carrier first. Legacy v2 paths retain the old fallback.
    override fun open(path: String, headers: Map<String, String>): Flow<String> {
        if (path.startsWith("/api/mobile/v3/events")) return sse.open(path, headers)
        return webSocket.open(path, headers).catch { error ->
            if (error is CancellationException) throw error
            sse.open(path, headers).collect(::emit)
        }
    }
}
