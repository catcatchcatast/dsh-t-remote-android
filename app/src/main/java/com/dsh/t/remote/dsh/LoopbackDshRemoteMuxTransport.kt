/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.dsh


import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** A Host-reported failure for one logical Remote stream. */
class LoopbackDshRemoteMuxStreamException(
    val code: String,
    override val message: String,
    val detailsJson: String,
) : IOException(message)

/** One shared loopback WebSocket carrying independently cancellable Remote streams. */
class LoopbackDshRemoteMuxTransport(
    private val localPort: Int,
    private val client: OkHttpClient = defaultClient(),
    private val authSession: LoopbackDshAuthSession? = null,
) {
    private val websocketClient = client.newBuilder()
        .proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()
    private val stateLock = Any()
    private val streams = ConcurrentHashMap<String, LogicalStream>()
    private var socket: WebSocket? = null
    private var connecting: CompletableDeferred<WebSocket>? = null
    private var connectingSocket: WebSocket? = null

    @Volatile private var closed = false

    init {
        require(localPort in 1024..65535) { "localPort must be between 1024 and 65535" }
        require(authSession == null || authSession.localPort == localPort) {
            "authSession must use this transport's localPort"
        }
    }

    /** Open one logical stream on the shared `/api/remote.mux` WebSocket. */
    fun open(endpoint: String, payloadJson: String): Flow<String> = callbackFlow {
        require(endpoint.isNotEmpty()) { "endpoint must not be empty" }
        val payload = try {
            parseJsonValue(payloadJson)
        } catch (error: Throwable) {
            throw IllegalArgumentException("payloadJson is not valid JSON", error)
        }
        val streamId = UUID.randomUUID().toString()
        val stream = LogicalStream(streamId, this)
        streams[streamId] = stream
        try {
            val webSocket = socketForRequest()
            if (!stream.isActive()) return@callbackFlow
            stream.webSocket = webSocket
            stream.openSent = true
            val frame = JSONObject()
                .put("type", "open")
                .put("streamId", streamId)
                .put("endpoint", endpoint)
                .put("payload", payload)
            if (!webSocket.send(frame.toString())) {
                throw IOException("DSH Remote mux WebSocket rejected open")
            }
        } catch (error: CancellationException) {
            stream.cancel()
            throw error
        } catch (error: Throwable) {
            stream.fail(asIOException(error))
        }
        awaitClose { stream.cancel() }
    }

    /** Permanently close the physical socket and terminate all active logical streams. */
    fun close() {
        val failure = IOException("DSH Remote mux transport is closed")
        val pending: CompletableDeferred<WebSocket>?
        val current: WebSocket?
        val handshaking: WebSocket?
        synchronized(stateLock) {
            if (closed) return
            closed = true
            pending = connecting
            connecting = null
            handshaking = connectingSocket
            connectingSocket = null
            current = socket
            socket = null
        }
        pending?.completeExceptionally(failure)
        failAll(failure)
        current?.close(1000, "closed")
        current?.cancel()
        if (handshaking !== current) handshaking?.cancel()
    }

    private suspend fun socketForRequest(): WebSocket {
        val cookie = authSession?.authenticate()
        var ready: WebSocket? = null
        var pending: CompletableDeferred<WebSocket>? = null
        var create = false
        synchronized(stateLock) {
            if (closed) throw IOException("DSH Remote mux transport is closed")
            val existing = socket
            if (existing != null) {
                ready = existing
            } else {
                pending = connecting
                if (pending == null) {
                    pending = CompletableDeferred()
                    connecting = pending
                    create = true
                }
            }
        }
        ready?.let { return it }
        val deferred = checkNotNull(pending)
        if (create) {
            try {
                val request = Request.Builder()
                    .url("ws://127.0.0.1:$localPort/api/remote.mux")
                    .apply { cookie?.let { header("Cookie", it) } }
                    .build()
                val candidate = websocketClient.newWebSocket(request, listenerFor(deferred))
                var cancelCandidate = false
                synchronized(stateLock) {
                    if (!closed && connecting === deferred) {
                        connectingSocket = candidate
                    } else if (socket !== candidate) {
                        cancelCandidate = true
                    }
                }
                if (cancelCandidate) candidate.cancel()
            } catch (error: Throwable) {
                val failure = asIOException(error)
                synchronized(stateLock) {
                    if (connecting === deferred) {
                        connecting = null
                        connectingSocket = null
                    }
                }
                deferred.completeExceptionally(failure)
                failAll(failure)
            }
        }
        return deferred.await()
    }

    private fun listenerFor(attempt: CompletableDeferred<WebSocket>): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            var accept = false
            synchronized(stateLock) {
                if (!closed && connecting === attempt) {
                    socket = webSocket
                    connecting = null
                    connectingSocket = null
                    accept = true
                }
            }
            if (accept) {
                attempt.complete(webSocket)
            } else {
                webSocket.cancel()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (!isCurrent(webSocket)) return
            try {
                dispatchFrame(webSocket, text)
            } catch (error: Throwable) {
                val failure = IOException("DSH Remote mux frame is invalid", error)
                failConnection(webSocket, failure, attempt)
                webSocket.close(4002, "invalid Remote mux frame")
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, "closed")
            failConnection(webSocket, IOException("DSH Remote mux WebSocket closed: $code"), attempt)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            failConnection(webSocket, IOException("DSH Remote mux WebSocket closed: $code"), attempt)
        }

        override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
            val status = response?.code?.let { "HTTP $it" } ?: "I/O failure"
            failConnection(webSocket, IOException("DSH Remote mux WebSocket failed: $status"), attempt)
        }
    }

    private fun dispatchFrame(webSocket: WebSocket, text: String) {
        val root = JSONObject(text)
        val type = root.optString("type").takeIf { it.isNotEmpty() } ?: error("missing frame type")
        val streamId = root.optString("streamId").takeIf { it.isNotEmpty() } ?: error("missing streamId")
        val stream = streams[streamId] ?: return
        when (type) {
            "item" -> {
                val value = if (root.has("value")) root.get("value") else JSONObject.NULL
                stream.item(if (value is String) JSONObject.quote(value) else value.toString())
            }

            "end" -> stream.complete()

            "error" -> {
                val failure = root.optJSONObject("error") ?: error("missing stream error")
                val code = (failure.opt("code") as? String) ?: error("missing stream error code")
                val message = (failure.opt("message") as? String) ?: error("missing stream error message")
                val details = failure.optJSONObject("details") ?: error("missing stream error details")
                stream.fail(LoopbackDshRemoteMuxStreamException(code, message, details.toString()))
            }

            else -> error("unknown frame type: $type")
        }
    }

    private fun isCurrent(webSocket: WebSocket): Boolean = synchronized(stateLock) { socket === webSocket }

    private fun failConnection(
        webSocket: WebSocket,
        failure: IOException,
        attempt: CompletableDeferred<WebSocket>,
    ) {
        var shouldFail = false
        var pending: CompletableDeferred<WebSocket>? = null
        synchronized(stateLock) {
            if (socket === webSocket) {
                socket = null
                shouldFail = true
            }
            if (connecting === attempt) {
                connecting = null
                connectingSocket = null
                pending = attempt
                shouldFail = true
            }
        }
        pending?.completeExceptionally(failure)
        if (shouldFail) failAll(failure)
    }

    private fun failAll(failure: Throwable) {
        streams.values.toList().forEach { it.fail(failure) }
    }

    private inner class LogicalStream(
        val streamId: String,
        private val channel: ProducerScope<String>,
    ) {
        @Volatile var webSocket: WebSocket? = null

        @Volatile var openSent = false

        @Volatile private var terminal = false

        fun isActive(): Boolean = !terminal && !channel.isClosedForSend

        fun item(value: String) {
            if (!terminal && channel.trySend(value).isFailure) {
                val current = webSocket
                fail(IOException("DSH Remote mux stream buffer is closed"))
                if (openSent && current != null) {
                    current.send(JSONObject().put("type", "cancel").put("streamId", streamId).toString())
                }
            }
        }

        fun complete() {
            if (markTerminal()) channel.close()
        }

        fun fail(failure: Throwable) {
            if (markTerminal()) channel.close(failure)
        }

        fun cancel() {
            val wasActive = synchronized(this) {
                if (terminal) {
                    false
                } else {
                    terminal = true
                    true
                }
            }
            streams.remove(streamId, this)
            if (wasActive && openSent) {
                val current = webSocket
                if (current != null) {
                    current.send(JSONObject().put("type", "cancel").put("streamId", streamId).toString())
                }
            }
        }

        private fun markTerminal(): Boolean = synchronized(this) {
            if (terminal) return false
            terminal = true
            streams.remove(streamId, this)
            true
        }
    }

    private companion object {
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .pingInterval(30, TimeUnit.SECONDS)
            .build()

        fun asIOException(error: Throwable): IOException = when (error) {
            is IOException -> error
            else -> IOException("DSH Remote mux request failed", error)
        }

        fun parseJsonValue(text: String): Any? {
            val tokener = JSONTokener(text)
            val value = tokener.nextValue()
            if (tokener.nextClean() != 0.toChar()) error("trailing JSON data")
            return value
        }
    }
}
