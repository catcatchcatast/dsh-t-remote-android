package com.dsh.t.remote.dsh


import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class LoopbackDshRemoteMuxTransportTest {
    @Test
    fun multiplexesItemsByStreamAndEndsEachLogicalFlow() = runBlocking {
        val listener = AtomicReference<WebSocketListener>()
        val sent = CopyOnWriteArrayList<String>()
        val socket = Mockito.mock(WebSocket::class.java)
        val client = mockClient(listener, sent, socket)
        val transport = LoopbackDshRemoteMuxTransport(30_801, client)

        val first = async { transport.open("session/control", "{\"args\":{}} ").toList() }
        val second = async { transport.open("workspace/follow", "{\"args\":{}} ").toList() }
        withTimeout(2_000) {
            while (listener.get() == null) delay(1)
        }
        listener.get().onOpen(socket, Mockito.mock(Response::class.java))
        withTimeout(2_000) {
            while (sent.size < 2) delay(1)
        }

        val opens = sent.map(::JSONObject)
        val firstId = opens.first { it.getString("endpoint") == "session/control" }.getString("streamId")
        val secondId = opens.first { it.getString("endpoint") == "workspace/follow" }.getString("streamId")
        listener.get().onMessage(socket, "{\"type\":\"item\",\"streamId\":\"$secondId\",\"value\":{\"n\":2}}")
        listener.get().onMessage(socket, "{\"type\":\"item\",\"streamId\":\"$firstId\",\"value\":{\"n\":1}}")
        listener.get().onMessage(socket, "{\"type\":\"end\",\"streamId\":\"$firstId\"}")
        listener.get().onMessage(socket, "{\"type\":\"end\",\"streamId\":\"$secondId\"}")

        assertEquals(listOf("{\"n\":1}"), first.await())
        assertEquals(listOf("{\"n\":2}"), second.await())
        assertEquals(2, sent.count { it.contains("\"type\":\"open\"") })
        assertTrue(sent.all { !it.contains("\"type\":\"cancel\"") })
        transport.close()
    }

    @Test
    fun cancellationSendsOnlyThatStreamCancelFrame() = runBlocking {
        val listener = AtomicReference<WebSocketListener>()
        val sent = CopyOnWriteArrayList<String>()
        val socket = Mockito.mock(WebSocket::class.java)
        val client = mockClient(listener, sent, socket)
        val transport = LoopbackDshRemoteMuxTransport(30_802, client)
        val values = async { transport.open("session/control", "{}").take(1).toList() }
        withTimeout(2_000) { while (listener.get() == null) delay(1) }
        listener.get().onOpen(socket, Mockito.mock(Response::class.java))
        withTimeout(2_000) { while (sent.none { it.contains("\"type\":\"open\"") }) delay(1) }
        val id = JSONObject(sent.single()).getString("streamId")
        listener.get().onMessage(socket, "{\"type\":\"item\",\"streamId\":\"$id\",\"value\":\"ok\"}")
        assertEquals(listOf("\"ok\""), values.await())
        withTimeout(2_000) { while (sent.none { it.contains("\"type\":\"cancel\"") }) delay(1) }
        assertEquals(1, sent.count { it.contains("\"type\":\"cancel\"") && it.contains(id) })
        transport.close()
    }

    @Test
    fun hostErrorEndsOnlyThatLogicalFlowWithStructuredFailure() = runBlocking {
        val listener = AtomicReference<WebSocketListener>()
        val sent = CopyOnWriteArrayList<String>()
        val socket = Mockito.mock(WebSocket::class.java)
        val transport = LoopbackDshRemoteMuxTransport(30_803, mockClient(listener, sent, socket))
        val values = async { runCatching { transport.open("session/control", "{}").toList() } }
        withTimeout(2_000) { while (listener.get() == null) delay(1) }
        listener.get().onOpen(socket, Mockito.mock(Response::class.java))
        withTimeout(2_000) { while (sent.none { it.contains("\"type\":\"open\"") }) delay(1) }
        val id = JSONObject(sent.single()).getString("streamId")
        listener.get().onMessage(
            socket,
            "{\"type\":\"error\",\"streamId\":\"$id\",\"error\":{\"code\":\"bad\",\"message\":\"rejected\",\"details\":{\"field\":\"x\"}}}",
        )

        val failure = values.await().exceptionOrNull() as LoopbackDshRemoteMuxStreamException
        assertEquals("bad", failure.code)
        assertEquals("rejected", failure.message)
        assertEquals("{\"field\":\"x\"}", failure.detailsJson)
        transport.close()
    }

    @Test
    fun closeCancelsAHandshakeAndEndsThePendingFlow() = runBlocking {
        val listener = AtomicReference<WebSocketListener>()
        val sent = CopyOnWriteArrayList<String>()
        val socket = Mockito.mock(WebSocket::class.java)
        val transport = LoopbackDshRemoteMuxTransport(30_804, mockClient(listener, sent, socket))
        val values = async { runCatching { transport.open("session/control", "{}").toList() } }
        withTimeout(2_000) { while (listener.get() == null) delay(1) }
        transport.close()

        assertTrue(values.await().exceptionOrNull() is IOException)
        Mockito.verify(socket).cancel()
    }

    @Test
    fun aFullLogicalBufferFailsThatStreamAndSendsItsCancel() = runBlocking {
        val listener = AtomicReference<WebSocketListener>()
        val sent = CopyOnWriteArrayList<String>()
        val socket = Mockito.mock(WebSocket::class.java)
        val transport = LoopbackDshRemoteMuxTransport(30_805, mockClient(listener, sent, socket))
        val collector = launch {
            try {
                transport.open("session/control", "{}").collect { awaitCancellation() }
            } catch (_: IOException) {
                // The transport closes the flow when its callback buffer rejects an item.
            }
        }
        withTimeout(2_000) { while (listener.get() == null) delay(1) }
        listener.get().onOpen(socket, Mockito.mock(Response::class.java))
        withTimeout(2_000) { while (sent.none { it.contains("\"type\":\"open\"") }) delay(1) }
        val id = JSONObject(sent.single()).getString("streamId")
        repeat(1_024) {
            listener.get().onMessage(socket, "{\"type\":\"item\",\"streamId\":\"$id\",\"value\":$it}")
        }
        withTimeout(2_000) { while (sent.none { it.contains("\"type\":\"cancel\"") }) delay(1) }
        assertEquals(1, sent.count { it.contains("\"type\":\"cancel\"") && it.contains(id) })
        collector.cancelAndJoin()
        transport.close()
    }

    private fun mockClient(
        listener: AtomicReference<WebSocketListener>,
        sent: CopyOnWriteArrayList<String>,
        socket: WebSocket,
    ): OkHttpClient {
        val client = Mockito.mock(OkHttpClient::class.java)
        val builder = Mockito.mock(OkHttpClient.Builder::class.java, Mockito.RETURNS_SELF)
        Mockito.`when`(client.newBuilder()).thenReturn(builder)
        Mockito.`when`(builder.build()).thenReturn(client)
        Mockito.`when`(client.newWebSocket(any(Request::class.java) ?: Request.Builder().url("http://127.0.0.1/").build(), any(WebSocketListener::class.java) ?: object : WebSocketListener() {})).thenAnswer {
            listener.set(it.getArgument(1))
            socket
        }
        Mockito.`when`(socket.send(anyString())).thenAnswer {
            sent += it.getArgument<String>(0)
            true
        }
        return client
    }
}
