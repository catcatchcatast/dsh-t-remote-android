package com.labteto.dshmobile.core.wire

import kotlinx.coroutines.runBlocking
import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.readString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class PeerMeshTest {

    @Test
    fun `PeerMeshIds encodes, decodes dunder, at, and legacy rh1`() {
        assertEquals("sess-1__ubuntu-dell", PeerMeshIds.encode("ubuntu-dell", "sess-1"))
        assertEquals("ubuntu-dell" to "sess-1", PeerMeshIds.decode("sess-1__ubuntu-dell"))
        assertEquals("ubuntu-dell" to "sess-1", PeerMeshIds.decode("sess-1@ubuntu-dell"))
        // rh1.dWJ1bnR1LWRlbGw.c2Vzcy0x == ("ubuntu-dell", "sess-1")
        assertEquals("ubuntu-dell" to "sess-1", PeerMeshIds.decode("rh1.dWJ1bnR1LWRlbGw.c2Vzcy0x"))
        assertNull(PeerMeshIds.decode("plain-session-id"))
    }

    @Test
    fun `PeerMeshRpcTransport fans out session list, tolerates offline host, and routes 1-hop direct`() = runBlocking {
        val hits = mutableMapOf<String, MutableList<Pair<String, String>>>()

        class FakeTransport(val peerId: String, val fail: Boolean = false, val items: List<Pair<String, Long>> = emptyList()) : RpcTransport {
            override suspend fun post(path: String, body: String): RpcHttpResponse {
                hits.getOrPut(peerId) { mutableListOf() }.add(path to body)
                if (fail) throw RpcTransportException(0, "$peerId offline")
                val req = WireJson.parseToJsonElement(body).jsonObject
                val rpcId = req["rpcId"]?.jsonPrimitive?.content ?: "r1"
                return when (path) {
                    "/api/session/list" -> {
                        val arr = JsonArray(items.map { (id, ts) ->
                            buildJsonObject {
                                put("sessionId", id)
                                put("title", "$peerId-$id")
                                put("updatedAt", ts)
                            }
                        })
                        val resp = buildJsonObject {
                            put("type", "server-response")
                            put("rpcId", rpcId)
                            put("result", buildJsonObject {
                                put("ok", true)
                                put("value", buildJsonObject { put("items", arr) })
                            })
                        }
                        RpcHttpResponse(200, WireJson.encodeToString(JsonObject.serializer(), resp), "application/json")
                    }
                    "/api/workspaceFiles/readBytes" -> {
                        RpcHttpResponse(200, "", "multipart/mixed; boundary=b", byteArrayOf(1, 2, 3, 4))
                    }
                    else -> {
                        val resp = buildJsonObject {
                            put("type", "server-response")
                            put("rpcId", rpcId)
                            put("result", buildJsonObject {
                                put("ok", true)
                                put("value", buildJsonObject {
                                    put("handledBy", peerId)
                                    put("sessionId", "s-echo")
                                })
                            })
                        }
                        RpcHttpResponse(200, WireJson.encodeToString(JsonObject.serializer(), resp), "application/json")
                    }
                }
            }

            override suspend fun <T> download(
                path: String,
                consume: (contentType: String?, contentDisposition: String?, body: Source) -> T,
            ): T {
                hits.getOrPut(peerId) { mutableListOf() }.add("GET:$path" to "")
                val buf = Buffer().apply { write("bytes-from-$peerId".encodeToByteArray()) }
                return consume("application/octet-stream", null, buf)
            }

            override suspend fun upload(
                path: String,
                contentType: String,
                contentLength: Long,
                body: Source,
                onProgress: ((sent: Long) -> Unit)?,
            ): RpcHttpResponse {
                hits.getOrPut(peerId) { mutableListOf() }.add("UP:$path" to body.readString())
                return RpcHttpResponse(200, """{"ok":true,"value":{"sessionId":"s-up"}}""")
            }
        }

        val peers = listOf(
            PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
            PeerEndpoint("ubuntu-dell", "Ubuntu Dell", "https://ubuntu.ts.net:58942", "tok"),
            PeerEndpoint("home", "Home", "https://home.ts.net:58942", "tok"),
        )
        val fakes = mapOf(
            "laptop" to FakeTransport("laptop", items = listOf("s-lap" to 200L)),
            "ubuntu-dell" to FakeTransport("ubuntu-dell", items = listOf("s-ubu" to 300L)),
            "home" to FakeTransport("home", fail = true), // offline!
        )
        val mesh = PeerMeshRpcTransport(
            peers = peers,
            client = OkHttpClient(),
            peerClientIds = { mapOf("ubuntu-dell" to "real-ubu-client-id") },
            transportFactory = { fakes.getValue(it.id) },
        )

        // 1. session/list merges laptop + ubuntu-dell sorted descending despite home being offline
        val listResp = mesh.post("/api/session/list", """{"type":"client-request","rpcId":"1","method":"session/list","payload":{"args":{}}}""")
        val listItems = WireJson.parseToJsonElement(listResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonObject["items"]!!.jsonArray
        assertEquals(listOf("s-ubu__ubuntu-dell", "s-lap__laptop"), listItems.map { it.jsonObject["sessionId"]!!.jsonPrimitive.content })

        // 2. 1-hop direct routing strips __ubuntu-dell outbound and re-attaches inbound
        val promptResp = mesh.post("/api/session/prompt", """{"type":"client-request","rpcId":"2","method":"session/prompt","payload":{"args":{"sessionId":"s-ubu__ubuntu-dell"}}}""")
        assertTrue(hits["ubuntu-dell"]!!.last().second.contains("\"sessionId\":\"s-ubu\""))
        assertTrue(promptResp.body.contains("\"sessionId\":\"s-echo__ubuntu-dell\""))

        // 3. Multipart binary workspaceFiles/readBytes routes directly and preserves raw bytes
        val binResp = mesh.post("/api/workspaceFiles/readBytes", """{"type":"client-request","rpcId":"3","method":"workspaceFiles/readBytes","payload":{"args":{"workspaceFileScopeId":"s-lap__laptop","path":"README.md"}}}""")
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), binResp.multipart)
        assertTrue(hits["laptop"]!!.last().second.contains("\"workspaceFileScopeId\":\"s-lap\""))

        // 4. Download and upload route 1-hop directly with stripped sessionId query param
        val dl = mesh.download("/api/session/export?sessionId=s-ubu__ubuntu-dell") { _, _, src -> src.readString() }
        assertEquals("bytes-from-ubuntu-dell", dl)
        assertEquals("GET:/api/session/export?sessionId=s-ubu", hits["ubuntu-dell"]!!.last().first)

        val upBuf = Buffer().apply { write("hello-file".encodeToByteArray()) }
        val upResp = mesh.upload("/api/session/uploadFileBinary?sessionId=s-lap__laptop&name=a.txt", "application/octet-stream", 10L, upBuf, null)
        assertEquals("UP:/api/session/uploadFileBinary?sessionId=s-lap&name=a.txt", hits["laptop"]!!.last().first)
        assertTrue(upResp.body.contains("s-up__laptop"))

        // 5. $events/result rewrites clientId + strips requestId suffix
        mesh.post("/api/\$events/result", """{"type":"client-request","rpcId":"4","method":"${'$'}events/result","payload":{"args":{"clientId":"mesh-client","requestId":"req-9__ubuntu-dell"}}}""")
        val evBody = hits["ubuntu-dell"]!!.last().second
        assertTrue(evBody.contains("\"clientId\":\"real-ubu-client-id\""))
        assertTrue(evBody.contains("\"requestId\":\"req-9\""))
    }

    @Test
    fun `PeerMeshMuxSocket merges workspaces across peers and isolates single-peer disconnect`() {
        val peerSinks = mutableMapOf<String, WsChannelSink>()
        val peerSent = mutableMapOf<String, CopyOnWriteArrayList<String>>()
        val states = mutableMapOf<String, PeerConnectionState>()
        val received = CopyOnWriteArrayList<String>()
        var opened = false

        val peers = listOf(
            PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
            PeerEndpoint("ubuntu-dell", "Ubuntu Dell", "https://ubuntu.ts.net:58942", "tok"),
        )
        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() { opened = true }
                override fun onMessage(text: String) { received.add(text) }
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerStateChange = { id, st -> states[id] = st },
            socketFactory = { peer, sink ->
                peerSinks[peer.id] = sink
                val list = peerSent.getOrPut(peer.id) { CopyOnWriteArrayList() }
                object : MuxSocket {
                    override fun start() { sink.onOpen() }
                    override fun send(text: String): Boolean { list.add(text); return true }
                    override fun close() {}
                }
            },
        )
        try {
            mesh.start()
            assertTrue(opened)
            assertEquals(PeerConnectionState.CONNECTED, states["laptop"])
            assertEquals(PeerConnectionState.CONNECTED, states["ubuntu-dell"])

            // Open workspace/follow -> fans out to both peers
            mesh.send("""{"type":"open","streamId":"ws-c","endpoint":"workspace/follow","payload":{"args":{}}}""")
            val lapSid = WireJson.parseToJsonElement(peerSent["laptop"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            val ubuSid = WireJson.parseToJsonElement(peerSent["ubuntu-dell"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content

            peerSinks["laptop"]!!.onMessage("""{"type":"item","streamId":"$lapSid","value":{"type":"baseline","workspaces":[{"workspaceId":"w1","title":"maa","path":"D:/maa","sessionIds":["s1"],"createdAt":"2026-12-03T00:00:00Z","updatedAt":"2026-12-03T00:00:00Z"}],"workspaceIds":["w1"],"archivedSessionIds":[],"pinnedSessionIds":[]}}""")
            peerSinks["ubuntu-dell"]!!.onMessage("""{"type":"item","streamId":"$ubuSid","value":{"type":"baseline","workspaces":[{"workspaceId":"w2","title":"gold","path":"/home/gold","sessionIds":["s2"],"createdAt":"2026-12-03T00:00:00Z","updatedAt":"2026-12-03T00:00:00Z"}],"workspaceIds":["w2"],"archivedSessionIds":[],"pinnedSessionIds":[]}}""")

            // Second merged baseline contains BOTH laptop's w1__laptop and ubuntu-dell's w2__ubuntu-dell in real WorkspaceFollowFrame wire shape!
            val lastBaseline = WireJson.parseToJsonElement(received.last()).jsonObject["value"]!!.jsonObject
            val wids = lastBaseline["workspaceIds"]!!.jsonArray.map { it.jsonPrimitive.content }
            val wsArr = lastBaseline["workspaces"]!!.jsonArray
            assertEquals(listOf("w1__laptop", "w2__ubuntu-dell"), wids)
            assertEquals(2, wsArr.size)

            // Disconnect ubuntu-dell -> only ubuntu-dell becomes OFFLINE, laptop stays CONNECTED
            peerSinks["ubuntu-dell"]!!.onClosed(null)
            assertEquals(PeerConnectionState.OFFLINE, states["ubuntu-dell"])
            assertEquals(PeerConnectionState.CONNECTED, states["laptop"])
        } finally {
            mesh.close()
        }
    }

    @Test
    fun `contextual activeHostProvider and explicit PeerTargetHost override primaryPeer`() = runBlocking {
        val hitByPeer = CopyOnWriteArrayList<String>()
        var currentActiveHost: String? = "ubuntu-dell"
        val mesh = PeerMeshRpcTransport(
            peers = listOf(
                PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
                PeerEndpoint("ubuntu-dell", "Ubuntu Dell", "https://ubuntu.ts.net:58942", "tok"),
                PeerEndpoint("home", "Home", "https://home.ts.net:58942", "tok"),
            ),
            client = OkHttpClient(),
            activeHostProvider = { currentActiveHost },
            transportFactory = { peer ->
                object : RpcTransport {
                    override suspend fun post(path: String, body: String): RpcHttpResponse {
                        hitByPeer.add("${peer.id}:$path")
                        return RpcHttpResponse(200, """{"type":"server-response","rpcId":"r","result":{"ok":true,"value":{"host":"${peer.id}"}}}""", "application/json")
                    }

                    override suspend fun <T> download(
                        path: String,
                        consume: (contentType: String?, contentDisposition: String?, body: Source) -> T,
                    ): T = throw UnsupportedOperationException()

                    override suspend fun upload(
                        path: String,
                        contentType: String,
                        contentLength: Long,
                        body: Source,
                        onProgress: ((sent: Long) -> Unit)?,
                    ): RpcHttpResponse = throw UnsupportedOperationException()
                }
            },
        )

        // Session-less RPC follows activeHostProvider (ubuntu-dell), NOT primaryPeer (laptop)
        mesh.post("/api/session/modelCatalog", """{"type":"client-request","rpcId":"1","payload":{"args":{}}}""")
        assertEquals("ubuntu-dell:/api/session/modelCatalog", hitByPeer.last())

        // Explicit PeerTargetHost overrides activeHostProvider
        kotlinx.coroutines.withContext(PeerTargetHost("home")) {
            mesh.post("/api/session/create", """{"type":"client-request","rpcId":"2","payload":{"args":{}}}""")
        }
        assertEquals("home:/api/session/create", hitByPeer.last())

        // Composite workspaceId in payload still wins over activeHostProvider
        mesh.post("/api/session/create", """{"type":"client-request","rpcId":"3","payload":{"args":{"workspaceId":"ws-1__laptop"}}}""")
        assertEquals("laptop:/api/session/create", hitByPeer.last())

        // Switching activeHostProvider routes subsequent catalogs to new host
        currentActiveHost = "home"
        mesh.post("/api/skills/list", """{"type":"client-request","rpcId":"4","payload":{"args":{}}}""")
        assertEquals("home:/api/skills/list", hitByPeer.last())
    }

    @Test
    fun `PeerPairingCodec parses pair and direct URIs and SubagentCatalog defaults parentAvailable`() {
        val pair = PeerPairingCodec.parse("dsh-peer://pair?id=ubuntu-dell&label=Ubuntu+Dell&url=https%3A%2F%2Fubuntu.example.ts.net%3A58942&code=AbCdEfGh12345678")
        assertTrue(pair is PeerPairingPayload.CodePairing)
        pair as PeerPairingPayload.CodePairing
        assertEquals("ubuntu-dell", pair.id)
        assertEquals("Ubuntu Dell", pair.label)
        assertEquals("https://ubuntu.example.ts.net:58942", pair.baseUrl)
        assertEquals("AbCdEfGh12345678", pair.code)

        val direct = PeerPairingCodec.parse("dsh-peer://direct?id=home&label=Home&url=https://home.example.ts.net:58942&token=secret-token-123456")
        assertTrue(direct is PeerPairingPayload.DirectToken)
        assertEquals("secret-token-123456", (direct as PeerPairingPayload.DirectToken).token)

        val catalog = WireJson.decodeFromString(
            com.labteto.dshmobile.core.wire.dto.SubagentCatalog.serializer(),
            """{"entries":[]}""",
        )
        assertTrue(catalog.parentAvailable)
    }

    @Test
    fun `tagRemoteEventFrame tags positional api-session events and waterfall eventId and agentId`() {
        val statusFrame = WireJson.parseToJsonElement(
            """{"type":"emit","event":"api-session/status","args":["session-abc",true]}""",
        ).jsonObject
        val taggedStatus = PeerMeshIds.tagRemoteEventFrame(statusFrame, "laptop-95jl95q4")
        assertEquals(
            "session-abc__laptop-95jl95q4",
            taggedStatus["args"]!!.jsonArray[0].jsonPrimitive.content,
        )
        assertEquals("true", taggedStatus["args"]!!.jsonArray[1].jsonPrimitive.content)

        val activityFrame = WireJson.parseToJsonElement(
            """{"type":"emit","event":"api-session/activity","args":["session-xyz",1796346642664]}""",
        ).jsonObject
        val taggedActivity = PeerMeshIds.tagRemoteEventFrame(activityFrame, "ubuntu-dell")
        assertEquals(
            "session-xyz__ubuntu-dell",
            taggedActivity["args"]!!.jsonArray[0].jsonPrimitive.content,
        )

        val waterfallFrame = WireJson.parseToJsonElement(
            """{"type":"waterfall","eventId":"ev-1","agentId":"session-abc","event":"approval/request","request":{}}""",
        ).jsonObject
        val taggedWaterfall = PeerMeshIds.tagRemoteEventFrame(waterfallFrame, "home")
        assertEquals("ev-1__home", taggedWaterfall["eventId"]!!.jsonPrimitive.content)
        assertEquals("session-abc__home", taggedWaterfall["agentId"]!!.jsonPrimitive.content)

        val eventResultReq = WireJson.parseToJsonElement(
            """{"type":"client-request","rpcId":"r1","payload":{"args":{"clientId":"mesh","eventId":"ev-1__home","outcome":{"kind":"allow"}}}}""",
        ).jsonObject
        assertEquals("home", PeerMeshIds.extractHostId(eventResultReq, includeRequestId = true))
        val stripped = PeerMeshIds.stripHostIds(eventResultReq, "home", includeRequestId = true).jsonObject
        assertEquals(
            "ev-1",
            stripped["payload"]!!.jsonObject["args"]!!.jsonObject["eventId"]!!.jsonPrimitive.content,
        )
    }
}
