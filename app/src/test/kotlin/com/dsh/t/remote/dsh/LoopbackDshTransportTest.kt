package com.dsh.t.remote.dsh


import com.dsh.t.remote.filetransfer.FileTransferRequestBody
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis

class LoopbackDshTransportTest {
    private lateinit var server: HttpServer
    private lateinit var transport: LoopbackDshTransport

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.start()
        transport = LoopbackDshTransport(server.address.port, Dispatchers.IO)
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun postUsesOnlyTheBoundLoopbackApi() = runBlocking {
        server.createContext("/api/host.describe") { exchange ->
            val request = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            assertEquals("POST", exchange.requestMethod)
            assertEquals("{\"type\":\"client-request\"}", request)
            assertNull(exchange.requestHeaders.getFirst("Cookie"))
            val response = "{\"ok\":true}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val result = transport.post("/api/host.describe", "{\"type\":\"client-request\"}")
        assertEquals(200, result.statusCode)
        assertEquals("{\"ok\":true}", result.body)
    }

    @Test
    fun v3DetailsForwardsExpectedHistoryEpochToLocalServer() = runBlocking {
        server.createContext("/api/mobile/v3/details") { exchange ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("epoch-a", exchange.requestHeaders.getFirst("X-DSH-History-Epoch"))
            assertTrue(exchange.requestURI.query.orEmpty().contains("sessionId=s-1"))
            val response = """
                {"sessionId":"s-1","seq":5,"version":1,"field":"tool.call.arguments","offset":0,"limit":65536,"nextOffset":2,"totalBytes":2,"text":"{}","done":true,"historyEpoch":"epoch-a","historyEpochMode":"epoch"}
            """.trimIndent().toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val result = transport.get(
            "/api/mobile/v3/details?sessionId=s-1&seq=5&version=1&field=tool.call.arguments&offset=0&limit=65536",
            mapOf("accept" to "application/json", "x-dsh-history-epoch" to "epoch-a"),
        )

        assertEquals(200, result.statusCode)
        assertTrue(result.body.contains("\"historyEpoch\":\"epoch-a\""))
    }

    @Test
    fun v3EventsForwardsExpectedHistoryEpochToSseServer() = runBlocking {
        server.createContext("/api/mobile/v3/events") { exchange ->
            assertEquals("GET", exchange.requestMethod)
            assertEquals("epoch-a", exchange.requestHeaders.getFirst("X-DSH-History-Epoch"))
            assertTrue(exchange.requestURI.query.orEmpty().contains("sessionId=s-1"))
            val response = "data: {\"sessionId\":\"s-1\",\"seq\":6,\"time\":123,\"type\":\"tool/result\",\"historyEpoch\":\"epoch-a\",\"historyEpochMode\":\"epoch\"}\n\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val chunks = transport.open(
            "/api/mobile/v3/events?sessionId=s-1",
            mapOf("x-dsh-history-epoch" to "epoch-a"),
        ).toList().joinToString("")

        assertTrue(chunks.contains("data: {\"sessionId\":\"s-1\""))
    }

    @Test
    fun authenticatedSessionExchangesRootOnceAndSharesCookieAcrossHttpTransports() = runBlocking {
        val rootRequests = AtomicInteger()
        val apiRequests = AtomicInteger()
        server.createContext("/") { exchange ->
            rootRequests.incrementAndGet()
            assertEquals("GET", exchange.requestMethod)
            assertEquals("/?token=launch-token", exchange.requestURI.toString())
            assertNull(exchange.requestHeaders.getFirst("Cookie"))
            assertNull(exchange.requestHeaders.getFirst("Authorization"))
            exchange.responseHeaders.add("Location", "/")
            exchange.responseHeaders.add(
                "Set-Cookie",
                "dsh-auth-test=v1.test; Max-Age=60; Path=/; HttpOnly; SameSite=Strict",
            )
            exchange.sendResponseHeaders(303, -1)
            exchange.close()
        }
        server.createContext("/api/authenticated") { exchange ->
            apiRequests.incrementAndGet()
            assertEquals("dsh-auth-test=v1.test", exchange.requestHeaders.getFirst("Cookie"))
            assertNull(exchange.requestHeaders.getFirst("Authorization"))
            val response = "{}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val auth = LoopbackDshAuthSession(
            localPort = server.address.port,
            authenticatedRootUrl = "https://remote.example:3081/?token=launch-token",
            ioDispatcher = Dispatchers.IO,
        )
        val first = LoopbackDshTransport(server.address.port, Dispatchers.IO, authSession = auth)
        val second = LoopbackDshTransport(server.address.port, Dispatchers.IO, authSession = auth)

        assertEquals(200, first.post("/api/authenticated", "{}").statusCode)
        assertEquals(200, second.get("/api/authenticated").statusCode)
        assertEquals(1, rootRequests.get())
        assertEquals(2, apiRequests.get())
    }

    @Test
    fun authenticatedSessionInjectsCookieIntoSseAndFileTransfer() = runBlocking {
        val rootRequests = AtomicInteger()
        server.createContext("/") { exchange ->
            rootRequests.incrementAndGet()
            exchange.responseHeaders.add("Location", "/")
            exchange.responseHeaders.add("Set-Cookie", "dsh-auth-test=v1.test; Path=/; HttpOnly")
            exchange.sendResponseHeaders(303, -1)
            exchange.close()
        }
        server.createContext("/api/events.mux") { exchange ->
            assertEquals("dsh-auth-test=v1.test", exchange.requestHeaders.getFirst("Cookie"))
            val response = "data: {\"ok\":true}\n\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.createContext("/api/upload/v2/transfers/auth") { exchange ->
            assertEquals("dsh-auth-test=v1.test", exchange.requestHeaders.getFirst("Cookie"))
            exchange.requestBody.readBytes()
            val response = "{}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val auth = LoopbackDshAuthSession(
            localPort = server.address.port,
            authenticatedRootUrl = "http://remote.example:3081/?token=launch-token",
            ioDispatcher = Dispatchers.IO,
        )
        val authenticated = LoopbackDshTransport(server.address.port, Dispatchers.IO, authSession = auth)
        val chunks = authenticated.open("/api/events.mux").toList().joinToString("")
        val fileResponse = authenticated.execute(
            method = "PATCH",
            path = "/api/upload/v2/transfers/auth",
            headers = emptyMap(),
            body = object : FileTransferRequestBody {
                override val contentLength = 1L

                override fun writeTo(output: java.io.OutputStream) {
                    output.write(7)
                }
            },
        )

        assertTrue(chunks.contains("data: {\"ok\":true}"))
        assertEquals(200, fileResponse.statusCode)
        assertEquals(1, rootRequests.get())
    }

    @Test
    fun authenticatedWebSocketInjectsCookieWithoutAuthorization() = runBlocking {
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", "/")
            exchange.responseHeaders.add("Set-Cookie", "dsh-auth-test=v1.test; Path=/; HttpOnly")
            exchange.sendResponseHeaders(303, -1)
            exchange.close()
        }
        val auth = LoopbackDshAuthSession(
            localPort = server.address.port,
            authenticatedRootUrl = "http://remote.example:3081/?token=launch-token",
            ioDispatcher = Dispatchers.IO,
        )
        auth.authenticate()
        val captured = AtomicReference<okhttp3.Request?>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                captured.set(chain.request())
                throw IOException("test WebSocket carrier failure")
            }
            .build()
        val events = LoopbackDshWebSocketTransport(
            localPort = server.address.port,
            client = client,
            authSession = auth,
        )

        assertThrows(IOException::class.java) {
            runBlocking { events.open("/api/events.mux").toList() }
        }
        val request = captured.get() ?: error("WebSocket request was not captured")
        assertEquals("dsh-auth-test=v1.test", request.header("Cookie"))
        assertNull(request.header("Authorization"))
    }

    @Test
    fun authenticated401IsReturnedWithoutReplayingRpc() = runBlocking {
        val apiRequests = AtomicInteger()
        server.createContext("/") { exchange ->
            exchange.responseHeaders.add("Location", "/")
            exchange.responseHeaders.add("Set-Cookie", "dsh-auth-test=v1.test; Path=/; HttpOnly")
            exchange.sendResponseHeaders(303, -1)
            exchange.close()
        }
        server.createContext("/api/side-effect") { exchange ->
            apiRequests.incrementAndGet()
            exchange.sendResponseHeaders(401, -1)
            exchange.close()
        }
        val auth = LoopbackDshAuthSession(
            localPort = server.address.port,
            authenticatedRootUrl = "http://remote.example:3081/?token=launch-token",
            ioDispatcher = Dispatchers.IO,
        )
        val response = LoopbackDshTransport(server.address.port, Dispatchers.IO, authSession = auth)
            .post("/api/side-effect", "{}")

        assertEquals(401, response.statusCode)
        assertEquals(1, apiRequests.get())
    }

    @Test
    fun invalidLaunchUrlDoesNotEchoToken() {
        val token = "secret-token"
        val error = assertThrows(IllegalArgumentException::class.java) {
            LoopbackDshAuthSession(
                localPort = server.address.port,
                authenticatedRootUrl = "http://remote.example:3081/?token=$token&extra=1",
                ioDispatcher = Dispatchers.IO,
            )
        }
        assertTrue(token !in error.message.orEmpty())
    }

    @Test
    fun authSessionCannotBeAttachedToAnotherForwardedPort() {
        val otherPort = if (server.address.port == 65_535) 65_534 else server.address.port + 1
        val auth = LoopbackDshAuthSession(
            localPort = server.address.port,
            authenticatedRootUrl = "http://remote.example:3081/?token=launch-token",
            ioDispatcher = Dispatchers.IO,
        )

        assertThrows(IllegalArgumentException::class.java) {
            LoopbackDshTransport(otherPort, Dispatchers.IO, authSession = auth)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LoopbackDshWebSocketTransport(otherPort, authSession = auth)
        }
    }

    @Test
    fun fileTransferPatchStreamsRawChunkThroughTheBoundLoopbackRoute() = runBlocking {
        server.createContext("/api/upload/v2/transfers/up-1") { exchange ->
            assertEquals("PATCH", exchange.requestMethod)
            assertEquals("session-1", exchange.requestHeaders.getFirst("X-Session-ID"))
            assertEquals("2", exchange.requestHeaders.getFirst("Upload-Offset"))
            assertEquals(byteArrayOf(0, 1, 2).toList(), exchange.requestBody.readBytes().toList())
            val response = "{\"offset\":5}".toByteArray()
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val response = transport.execute(
            method = "PATCH",
            path = "/api/upload/v2/transfers/up-1",
            headers = mapOf(
                "X-Session-ID" to "session-1",
                "Upload-Offset" to "2",
                "X-Chunk-SHA256" to "hash",
            ),
            body = object : FileTransferRequestBody {
                override val contentLength = 3L

                override fun writeTo(output: java.io.OutputStream) {
                    output.write(byteArrayOf(0, 1, 2))
                }
            },
        )

        assertEquals(200, response.statusCode)
        assertEquals("{\"offset\":5}", response.body)
    }

    @Test
    fun eventStreamRequiresSseAndEmitsChunks() = runBlocking {
        server.createContext("/api/events.mux") { exchange ->
            val response = "event: message\ndata: {\"ok\":true}\n\n".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        val chunks = transport.open("/api/events.mux").toList().joinToString("")
        assertTrue(chunks.contains("data: {\"ok\":true}"))
    }

    @Test
    fun cancellingRpcImmediatelyCancelsTheUnderlyingSocketCall() = runBlocking {
        val requestStarted = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        server.createContext("/api/session.history") { exchange ->
            requestStarted.countDown()
            releaseServer.await(5, TimeUnit.SECONDS)
            exchange.close()
        }

        val request = launch(Dispatchers.IO) { transport.post("/api/session.history", "{}") }
        assertTrue(requestStarted.await(2, TimeUnit.SECONDS))
        val cancelMillis = measureTimeMillis { request.cancelAndJoin() }
        releaseServer.countDown()

        assertTrue("RPC cancellation took ${cancelMillis}ms", cancelMillis < 1_000L)
    }

    @Test
    fun rejectsRedirectsPathsAndInjectedHeaders() {
        runBlocking {
            server.createContext("/api/redirect") { exchange ->
                exchange.responseHeaders.add("Location", "http://example.com/")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            val redirect = transport.post("/api/redirect", "{}")
            assertEquals(302, redirect.statusCode)
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { transport.post("http://example.com/api/x", "{}") }
            }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { transport.post("/api/host.describe", "{}", mapOf("Authorization" to "secret")) }
            }
        }
    }
}
