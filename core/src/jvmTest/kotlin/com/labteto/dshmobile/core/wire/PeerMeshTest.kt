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

        // 5. $events/result rewrites clientId + strips eventId suffix
        mesh.post("/api/\$events/result", """{"type":"client-request","rpcId":"4","method":"${'$'}events/result","payload":{"args":{"clientId":"mesh-client","eventId":"ev-9__ubuntu-dell"}}}""")
        val evBody = hits["ubuntu-dell"]!!.last().second
        assertTrue(evBody.contains("\"clientId\":\"real-ubu-client-id\""))
        assertTrue(evBody.contains("\"eventId\":\"ev-9\""))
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
            offlineGraceForegroundMs = 0L,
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
        // emit frames carry hostId and do NOT rewrite plugin-manager requestId
        val pluginLog = WireJson.parseToJsonElement(
            """{"type":"emit","event":"plugin-manager/install-log","args":[{"requestId":"pm-req-42","chunk":"ok"}]}""",
        ).jsonObject
        val taggedPluginLog = PeerMeshIds.tagRemoteEventFrame(pluginLog, "ubuntu-dell")
        assertEquals("ubuntu-dell", taggedPluginLog["hostId"]!!.jsonPrimitive.content)
        assertEquals(
            "pm-req-42",
            taggedPluginLog["args"]!!.jsonArray[0].jsonObject["requestId"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `PeerMeshIds copy-on-write rewrite tags subagentCatalog, agentTeam members, childId and leaves tasks untouched`() {
        // Unchanged payload returns the exact same object reference (zero copy)
        val plain = WireJson.parseToJsonElement("""{"text":"hello","count":3,"nested":{"k":"v"}}""")
        val rewrittenPlain = PeerMeshIds.attachHostIds(plain, "ubuntu-dell")
        assertTrue("Copy-on-Write should return identical reference when nothing changes", plain === rewrittenPlain)

        val payload = WireJson.parseToJsonElement(
            """{
                "childId":"child-1",
                "subagentCatalog":{"entries":[{"id":"sub-1","title":"worker"}]},
                "agentTeam":{
                    "members":[{"id":"mem-1","name":"coder"}],
                    "tasks":[{"id":"task-99","title":"not a session"}]
                }
            }""",
        )
        val tagged = PeerMeshIds.attachHostIds(payload, "ubuntu-dell").jsonObject
        assertEquals("child-1__ubuntu-dell", tagged["childId"]!!.jsonPrimitive.content)
        assertEquals(
            "sub-1__ubuntu-dell",
            tagged["subagentCatalog"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "mem-1__ubuntu-dell",
            tagged["agentTeam"]!!.jsonObject["members"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "task-99",
            tagged["agentTeam"]!!.jsonObject["tasks"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `tagSessionControlFrame tags baseline map keys, 0_2_2 projection changes, and 0_2_1 legacy projection`() {
        val baseline = WireJson.parseToJsonElement(
            """{"type":"baseline","value":{
                "queues":{"s1":[{"id":"q1"}]},
                "jobs":{"s1":[{"id":"j1"}]},
                "projections":{"s1":{"subagentCatalog":{"entries":[{"id":"sub1"}]}}}
            }}""",
        ).jsonObject
        val taggedBase = PeerMeshIds.tagSessionControlFrame(baseline, "home")
        assertEquals("home", taggedBase["hostId"]!!.jsonPrimitive.content)
        val value = taggedBase["value"]!!.jsonObject
        assertTrue("s1__home" in value["queues"]!!.jsonObject)
        assertTrue("s1__home" in value["jobs"]!!.jsonObject)
        val projEntry = value["projections"]!!.jsonObject["s1__home"]!!
            .jsonObject["subagentCatalog"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject
        assertEquals("sub1__home", projEntry["id"]!!.jsonPrimitive.content)

        val proj022 = WireJson.parseToJsonElement(
            """{"type":"projection","sessionId":"s1","changes":[{"key":"subagentCatalog","val":{"entries":[{"id":"sub2"}]}}]}""",
        ).jsonObject
        val tagged022 = PeerMeshIds.tagSessionControlFrame(proj022, "home")
        assertEquals("s1__home", tagged022["sessionId"]!!.jsonPrimitive.content)
        assertEquals(
            "sub2__home",
            tagged022["changes"]!!.jsonArray[0].jsonObject["val"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )

        val proj021 = WireJson.parseToJsonElement(
            """{"type":"projection","sessionId":"s1","key":"agentTeam","value":{"members":[{"id":"m1"}],"tasks":[{"id":"t1"}]}}""",
        ).jsonObject
        val tagged021 = PeerMeshIds.tagSessionControlFrame(proj021, "home")
        assertEquals(
            "m1__home",
            tagged021["value"]!!.jsonObject["members"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
        assertEquals(
            "t1",
            tagged021["value"]!!.jsonObject["tasks"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun `PeerMeshIds schedule helpers prioritize args request id and tag catalog arrays`() {
        val editReq = WireJson.parseToJsonElement(
            """{"type":"client-request","rpcId":"r1","payload":{"args":{"request":{"id":"sched-1__home","action":"update","patch":{"target":{"sessionId":"s1__laptop"}}}}}}""",
        ).jsonObject
        assertEquals("home", PeerMeshIds.extractScheduleHostId(editReq))
        val stripped = PeerMeshIds.stripScheduleIds(editReq, "home").jsonObject
        assertEquals(
            "sched-1",
            stripped["payload"]!!.jsonObject["args"]!!.jsonObject["request"]!!.jsonObject["id"]!!.jsonPrimitive.content,
        )

        val catalogArr = WireJson.parseToJsonElement(
            """[{"id":"sched-1","sessionId":"s1","target":{"kind":"session","sessionId":"s1"}}]""",
        )
        val taggedArr = PeerMeshIds.tagScheduleValue("/api/schedule/catalog", catalogArr, "home").jsonArray
        val first = taggedArr[0].jsonObject
        assertEquals("sched-1__home", first["id"]!!.jsonPrimitive.content)
        assertEquals("s1__home", first["sessionId"]!!.jsonPrimitive.content)
        assertEquals("s1__home", first["target"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `PeerMeshMuxSocket fans out session control, merges replace workspaces, and synthesizes cancel on disconnect`() {
        val peerSinks = mutableMapOf<String, WsChannelSink>()
        val peerSent = mutableMapOf<String, CopyOnWriteArrayList<String>>()
        val received = CopyOnWriteArrayList<String>()
        val disconnected = CopyOnWriteArrayList<String>()

        val peers = listOf(
            PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
            PeerEndpoint("home", "Home", "https://home.ts.net:58942", "tok"),
        )
        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() {}
                override fun onMessage(text: String) { received.add(text) }
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerDisconnected = { disconnected.add(it) },
            offlineGraceForegroundMs = 0L,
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
            // 1. session/control fans out and tags 1:1 with hostId
            mesh.send("""{"type":"open","streamId":"ctrl-c","endpoint":"session/control","payload":{"args":{}}}""")
            val lapCtrl = WireJson.parseToJsonElement(peerSent["laptop"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            val homeCtrl = WireJson.parseToJsonElement(peerSent["home"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            peerSinks["laptop"]!!.onMessage("""{"type":"item","streamId":"$lapCtrl","value":{"type":"baseline","value":{"queues":{"s1":[]},"jobs":{},"projections":{}}}}""")
            val ctrlMsg = WireJson.parseToJsonElement(received.last()).jsonObject["value"]!!.jsonObject
            assertEquals("laptop", ctrlMsg["hostId"]!!.jsonPrimitive.content)
            assertTrue("s1__laptop" in ctrlMsg["value"]!!.jsonObject["queues"]!!.jsonObject)

            // 2. workspace/follow handles "replace" frames and supportsPinning when pinnedSessionIds is empty []
            mesh.send("""{"type":"open","streamId":"ws-c","endpoint":"workspace/follow","payload":{"args":{}}}""")
            val lapWs = WireJson.parseToJsonElement(peerSent["laptop"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            val homeWs = WireJson.parseToJsonElement(peerSent["home"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            peerSinks["laptop"]!!.onMessage("""{"type":"item","streamId":"$lapWs","value":{"type":"replace","workspaces":[{"workspaceId":"w1","title":"A","path":"D:/a","sessionIds":["s1"]}],"archivedSessionIds":[],"pinnedSessionIds":[]}}""")
            peerSinks["home"]!!.onMessage("""{"type":"item","streamId":"$homeWs","value":{"type":"replace","workspaces":[{"workspaceId":"w2","title":"B","path":"D:/b","sessionIds":["s2"]}],"archivedSessionIds":["s2"],"pinnedSessionIds":[]}}""")
            val mergedWs = WireJson.parseToJsonElement(received.last()).jsonObject["value"]!!.jsonObject
            assertEquals(listOf("w1__laptop", "w2__home"), mergedWs["workspaceIds"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue("pinnedSessionIds should be preserved even when empty", mergedWs["pinnedSessionIds"] is JsonArray)
            assertEquals(listOf("s2__home"), mergedWs["archivedSessionIds"]!!.jsonArray.map { it.jsonPrimitive.content })

            // 3. $events waterfall tracked and synthetically cancelled when peer disconnects
            mesh.send("""{"type":"open","streamId":"ev-c","endpoint":"${'$'}events","payload":{"args":{}}}""")
            val homeEv = WireJson.parseToJsonElement(peerSent["home"]!!.last()).jsonObject["streamId"]!!.jsonPrimitive.content
            peerSinks["home"]!!.onMessage("""{"type":"item","streamId":"$homeEv","value":{"type":"waterfall","eventId":"ev-77","agentId":"s2","event":"approval/request","request":{}}}""")
            peerSinks["home"]!!.onClosed(null)
            assertTrue("home" in disconnected)
            val cancelFrame = received.mapNotNull { runCatching { WireJson.parseToJsonElement(it).jsonObject["value"]?.jsonObject }.getOrNull() }
                .lastOrNull { it["type"]?.jsonPrimitive?.content == "cancel" }
            assertEquals("ev-77__home", cancelFrame?.get("eventId")?.jsonPrimitive?.content)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun `PeerMeshRpcTransport supports 1-host delta session list, search and schedule fan-out, and OFFLINE fail-fast 503`() = runBlocking {
        val peerStates = mutableMapOf(
            "laptop" to PeerConnectionState.CONNECTED,
            "home" to PeerConnectionState.OFFLINE,
        )
        val hitPeers = CopyOnWriteArrayList<String>()
        val mesh = PeerMeshRpcTransport(
            peers = listOf(
                PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
                PeerEndpoint("home", "Home", "https://home.ts.net:58942", "tok"),
            ),
            client = OkHttpClient(),
            peerStateCheck = { peerStates[it] ?: PeerConnectionState.OFFLINE },
            transportFactory = { peer ->
                object : RpcTransport {
                    override suspend fun post(path: String, body: String): RpcHttpResponse {
                        hitPeers.add("${peer.id}:$path")
                        return when (path) {
                            "/api/session/list" -> RpcHttpResponse(
                                200,
                                """{"type":"server-response","rpcId":"1","result":{"ok":true,"value":{"items":[{"sessionId":"s1","updatedAt":100}]}}}""",
                                "application/json",
                            )
                            "/api/session/search" -> RpcHttpResponse(
                                200,
                                """{"type":"server-response","rpcId":"2","result":{"ok":true,"value":{"items":[{"sessionId":"s1","title":"hit"}],"hasMore":false}}}""",
                                "application/json",
                            )
                            "/api/schedule/catalog" -> RpcHttpResponse(
                                200,
                                """{"type":"server-response","rpcId":"3","result":{"ok":true,"value":[{"id":"t1","sessionId":"s1","updatedAt":200}]}}""",
                                "application/json",
                            )
                            "/api/subagents/list" -> RpcHttpResponse(
                                200,
                                """{"type":"server-response","rpcId":"4","result":{"ok":true,"value":{"entries":[{"id":"sub1","title":"r"}]}}}""",
                                "application/json",
                            )
                            else -> RpcHttpResponse(
                                200,
                                """{"type":"server-response","rpcId":"9","result":{"ok":true,"value":{}}}""",
                                "application/json",
                            )
                        }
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

        // 1. Fan-out session/list skips OFFLINE home and populates meshRespondedHosts = ["laptop"]
        val listResp = mesh.post("/api/session/list", """{"type":"client-request","rpcId":"1","payload":{"args":{}}}""")
        val listVal = WireJson.parseToJsonElement(listResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonObject
        assertEquals(listOf("laptop"), listVal["meshRespondedHosts"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(hitPeers.none { it.startsWith("home:") })

        // 2. Single-host delta session/list via PeerTargetHost
        peerStates["home"] = PeerConnectionState.CONNECTED
        hitPeers.clear()
        val deltaResp = kotlinx.coroutines.withContext(PeerTargetHost("home")) {
            mesh.post("/api/session/list", """{"type":"client-request","rpcId":"1","payload":{"args":{}}}""")
        }
        assertEquals(listOf("home:/api/session/list"), hitPeers.toList())
        val deltaVal = WireJson.parseToJsonElement(deltaResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonObject
        assertEquals(listOf("home"), deltaVal["meshRespondedHosts"]!!.jsonArray.map { it.jsonPrimitive.content })

        // 3. session/search and schedule/catalog fan out to both connected peers and tag IDs
        val searchResp = mesh.post("/api/session/search", """{"type":"client-request","rpcId":"2","payload":{"args":{"query":"hi"}}}""")
        val searchItems = WireJson.parseToJsonElement(searchResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonObject["items"]!!.jsonArray
        assertEquals(setOf("s1__laptop", "s1__home"), searchItems.map { it.jsonObject["sessionId"]!!.jsonPrimitive.content }.toSet())

        val catResp = mesh.post("/api/schedule/catalog", """{"type":"client-request","rpcId":"3","payload":{"args":{}}}""")
        val catItems = WireJson.parseToJsonElement(catResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonArray
        assertEquals(setOf("t1__laptop", "t1__home"), catItems.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet())

        // 4. subagents/list tags entries[].id
        val subResp = mesh.post("/api/subagents/list", """{"type":"client-request","rpcId":"4","payload":{"args":{"sessionId":"s1__laptop"}}}""")
        val subEntry = WireJson.parseToJsonElement(subResp.body).jsonObject["result"]!!.jsonObject["value"]!!.jsonObject["entries"]!!.jsonArray[0].jsonObject
        assertEquals("sub1__laptop", subEntry["id"]!!.jsonPrimitive.content)

        // 5. OFFLINE peer fail-fast 503 on read RPC; ScopedRpcTransport pins to specified peer
        peerStates["home"] = PeerConnectionState.OFFLINE
        val scoped = ScopedRpcTransport(mesh, "home")
        var failedStatus = 0
        try {
            scoped.post("/api/settings/describe", """{"type":"client-request","rpcId":"5","payload":{"args":{}}}""")
        } catch (e: RpcTransportException) {
            failedStatus = e.status
        }
        assertEquals(503, failedStatus)
    }

    @Test
    fun `DshApiClient tries 0_3_0 endpoints first and falls back to 0_2_2 on 404`() = runBlocking {
        val seenPaths = mutableListOf<String>()
        fun fakeClient(handlers: Map<String, () -> RpcHttpResponse>): DshApiClient = DshApiClient(
            object : RpcTransport {
                override suspend fun post(path: String, body: String): RpcHttpResponse {
                    seenPaths.add(path)
                    val handler = handlers[path] ?: throw RpcTransportException(404, "not found")
                    return handler()
                }
                override suspend fun <T> download(path: String, consume: (String?, String?, Source) -> T): T =
                    throw UnsupportedOperationException()
                override suspend fun upload(path: String, contentType: String, contentLength: Long, body: Source, onProgress: ((Long) -> Unit)?): RpcHttpResponse =
                    throw UnsupportedOperationException()
            },
        )

        val catalogJson = """{"type":"server-response","rpcId":"r1","result":{"ok":true,"value":{"default":{"provider":"deepseek","model":"deepseek-chat"},"routableProviders":["deepseek"],"groups":[],"failures":[]}}}"""
        val interruptJson = """{"type":"server-response","rpcId":"r2","result":{"ok":true,"value":{"interrupted":true}}}"""
        val canOpenJson = """{"type":"server-response","rpcId":"r3","result":{"ok":true,"value":true}}"""

        // 0.3.0 host: hits models/catalog, subagents/interruptByUser, desktopFiles/canOpen directly
        val c030 = fakeClient(
            mapOf(
                "/api/models/catalog" to { RpcHttpResponse(200, catalogJson) },
                "/api/subagents/interruptByUser" to { RpcHttpResponse(200, interruptJson) },
                "/api/desktopFiles/canOpen" to { RpcHttpResponse(200, canOpenJson) },
            ),
        )
        assertTrue(c030.sessionModelCatalog() is RpcResult.Ok)
        assertTrue(c030.subagentInterrupt("child-1", "parent-1") is RpcResult.Ok)
        assertEquals(RpcResult.Ok(true), c030.sessionCanOpenWorkspacePath())
        assertEquals(listOf("/api/models/catalog", "/api/subagents/interruptByUser", "/api/desktopFiles/canOpen"), seenPaths)

        // 0.2.2 host: 404 on new endpoints falls back cleanly to legacy endpoints
        seenPaths.clear()
        val c022 = fakeClient(
            mapOf(
                "/api/session/modelCatalog" to { RpcHttpResponse(200, catalogJson) },
                "/api/subagents/interruptByParent" to { RpcHttpResponse(200, interruptJson) },
                "/api/session/canOpenWorkspacePath" to { RpcHttpResponse(200, canOpenJson) },
            ),
        )
        assertTrue(c022.sessionModelCatalog() is RpcResult.Ok)
        assertTrue(c022.subagentInterrupt("child-1", "parent-1") is RpcResult.Ok)
        assertEquals(RpcResult.Ok(true), c022.sessionCanOpenWorkspacePath())
        assertEquals(
            listOf(
                "/api/models/catalog",
                "/api/session/modelCatalog",
                "/api/subagents/interruptByUser",
                "/api/subagents/interruptByParent",
                "/api/desktopFiles/canOpen",
                "/api/session/canOpenWorkspacePath",
            ),
            seenPaths,
        )
    }

    @Test
    fun `PeerMeshMuxSocket holds CONNECTED during transient grace reconnect and PeerMeshRpcTransport nudges on prompt`() = runBlocking {
        val peerSinks = mutableMapOf<String, WsChannelSink>()
        val transitions = CopyOnWriteArrayList<Pair<String, PeerConnectionState>>()
        val nudged = CopyOnWriteArrayList<String>()
        val sentToLaptop = CopyOnWriteArrayList<String>()
        var connectCount = 0

        val peers = listOf(
            PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
        )
        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() {}
                override fun onMessage(text: String) {}
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerStateChange = { id, st -> transitions.add(id to st) },
            offlineGraceForegroundMs = 1_500L,
            socketFactory = { peer, sink ->
                connectCount++
                peerSinks[peer.id] = sink
                object : MuxSocket {
                    override fun start() {
                        if (connectCount == 1) sink.onOpen()
                    }
                    override fun send(text: String): Boolean {
                        sentToLaptop.add(text)
                        return true
                    }
                    override fun close() {}
                }
            },
        )
        try {
            mesh.start()
            assertEquals(PeerConnectionState.CONNECTED, transitions.last().second)

            // Transient drop: must NOT immediately flash OFFLINE while inside grace window
            peerSinks["laptop"]!!.onClosed(null)
            assertEquals(PeerConnectionState.CONNECTED, transitions.last().second)

            // Queue direct stream during grace reconnect, then recover on reconnect -> flushed seamlessly
            mesh.send("""{"type":"open","streamId":"f1","endpoint":"session/follow","payload":{"args":{"sessionId":"s1__laptop"}}}""")
            kotlinx.coroutines.delay(400L)
            peerSinks["laptop"]!!.onOpen()
            assertTrue(sentToLaptop.any { it.contains("session/follow") })
            assertTrue(transitions.none { it.second == PeerConnectionState.OFFLINE })

            // Verify prompt attempts HTTP directly & nudges peer even when peerStateCheck reports OFFLINE
            var promptReached = false
            val rpc = PeerMeshRpcTransport(
                peers = peers,
                client = OkHttpClient(),
                peerStateCheck = { PeerConnectionState.OFFLINE },
                onNudgePeer = { nudged.add(it) },
                transportFactory = {
                    object : RpcTransport {
                        override suspend fun post(path: String, body: String): RpcHttpResponse {
                            promptReached = true
                            return RpcHttpResponse(200, """{"type":"server-response","rpcId":"p1","result":{"ok":true,"value":{"accepted":true}}}""")
                        }
                        override suspend fun <T> download(path: String, consume: (String?, String?, Source) -> T): T = throw UnsupportedOperationException()
                        override suspend fun upload(path: String, contentType: String, contentLength: Long, body: Source, onProgress: ((Long) -> Unit)?): RpcHttpResponse = throw UnsupportedOperationException()
                    }
                },
            )
            rpc.post("/api/session/prompt", """{"type":"client-request","rpcId":"p1","method":"session/prompt","payload":{"args":{"sessionId":"s1__laptop"}}}""")
            assertTrue(promptReached)
            assertEquals(listOf("laptop"), nudged.toList())
        } finally {
            mesh.close()
        }
    }

    @Test
    fun `PeerMeshMuxSocket recycles half-open zombie socket on stalled session_follow and ignores stale onClosed`() = runBlocking {
        val peers = listOf(PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"))
        val transitions = java.util.concurrent.CopyOnWriteArrayList<Pair<String, PeerConnectionState>>()
        val clientReceived = java.util.concurrent.CopyOnWriteArrayList<String>()
        val socketsByAttempt = java.util.concurrent.ConcurrentHashMap<Int, WsChannelSink>()
        val sentByAttempt = java.util.concurrent.ConcurrentHashMap<Int, MutableList<String>>()
        val attemptCounter = java.util.concurrent.atomic.AtomicInteger(0)

        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() {}
                override fun onMessage(text: String) { clientReceived.add(text) }
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerStateChange = { id, st -> transitions.add(id to st) },
            offlineGraceForegroundMs = 1_500L,
            directOpenTimeoutMs = 200L,
            socketFactory = { _, sink ->
                val attempt = attemptCounter.incrementAndGet()
                socketsByAttempt[attempt] = sink
                val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
                sentByAttempt[attempt] = sent
                object : MuxSocket {
                    override fun start() {
                        sink.onOpen()
                    }
                    override fun send(text: String): Boolean {
                        sent.add(text)
                        // Attempt 1 is a silent half-open zombie: swallows session/follow forever.
                        // Attempt 2 is healthy and replies immediately with a snapshot frame.
                        if (attempt == 2 && text.contains("session/follow")) {
                            val req = WireJson.parseToJsonElement(text).jsonObject
                            val sid = req["streamId"]!!.jsonPrimitive.content
                            sink.onMessage("""{"type":"item","streamId":"$sid","value":{"type":"snapshot","cursor":5}}""")
                        }
                        return true
                    }
                    override fun close() {}
                }
            },
        )
        try {
            mesh.start()
            assertEquals(1, attemptCounter.get())
            assertEquals(PeerConnectionState.CONNECTED, transitions.last().second)

            // Open session/follow on the zombie socket -> watchdog fires after 200ms, recycles silently, replays on attempt 2
            mesh.send("""{"type":"open","streamId":"f1","endpoint":"session/follow","payload":{"args":{"sessionId":"s1__laptop"}}}""")
            kotlinx.coroutines.delay(500L)

            assertEquals("Watchdog must trigger replacement socket", 2, attemptCounter.get())
            assertTrue("Replacement socket must receive replayed session/follow", sentByAttempt[2]!!.any { it.contains("session/follow") })
            assertTrue("Client must receive snapshot seamlessly", clientReceived.any { it.contains("\"streamId\":\"f1\"") && it.contains("\"cursor\":5") })
            assertTrue("Silent recycle must not flash OFFLINE", transitions.none { it.second == PeerConnectionState.OFFLINE })

            // Stale onClosed from attempt 1 arriving late must be ignored and never kill attempt 2
            socketsByAttempt[1]!!.onClosed(RuntimeException("stale zombie close"))
            kotlinx.coroutines.delay(100L)
            assertEquals("Stale socket close must not trigger attempt 3", 2, attemptCounter.get())
            assertEquals(PeerConnectionState.CONNECTED, transitions.last().second)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun `PeerMeshMuxSocket onNetworkChanged forceAll recycles freshly-active sockets and aborts stuck dials`() = runBlocking {
        val peers = listOf(
            PeerEndpoint("laptop", "Laptop", "https://laptop.ts.net:58942", "tok"),
            PeerEndpoint("home", "Home", "https://home.ts.net:58942", "tok"),
        )
        val transitions = CopyOnWriteArrayList<Pair<String, PeerConnectionState>>()
        val attemptsByPeer = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val closedCountByPeer = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() {}
                override fun onMessage(text: String) {}
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerStateChange = { id, st -> transitions.add(id to st) },
            offlineGraceForegroundMs = 1_500L,
            socketFactory = { peer, sink ->
                val attempt = attemptsByPeer.computeIfAbsent(peer.id) { java.util.concurrent.atomic.AtomicInteger(0) }
                    .incrementAndGet()
                val closedCounter = closedCountByPeer.computeIfAbsent(peer.id) { java.util.concurrent.atomic.AtomicInteger(0) }
                object : MuxSocket {
                    override fun start() {
                        // laptop connects immediately on every attempt; home hangs on attempt 1 (stuck dial), succeeds on attempt 2
                        if (peer.id == "laptop" || attempt >= 2) {
                            sink.onOpen()
                        }
                    }
                    override fun send(text: String): Boolean = true
                    override fun close() { closedCounter.incrementAndGet() }
                }
            },
        )
        try {
            mesh.start()
            assertEquals(1, attemptsByPeer["laptop"]!!.get())
            assertEquals(1, attemptsByPeer["home"]!!.get())

            // Even though laptop just received onOpen (<5s ago), forceAll = true recycles BOTH laptop and stuck home
            mesh.onNetworkChanged(staleThresholdMs = 5_000L, forceAll = true)

            assertEquals("laptop must recycle on confirmed network handoff", 2, attemptsByPeer["laptop"]!!.get())
            assertEquals("stuck home dial must abort and redial immediately", 2, attemptsByPeer["home"]!!.get())
            assertEquals("old laptop socket closed", 1, closedCountByPeer["laptop"]!!.get())
            assertEquals("old stuck home socket closed", 1, closedCountByPeer["home"]!!.get())
            assertTrue("laptop must not flash OFFLINE during silent handoff recycle", transitions.none { it.first == "laptop" && it.second == PeerConnectionState.OFFLINE })
            assertEquals(PeerConnectionState.CONNECTED, transitions.last { it.first == "home" }.second)
        } finally {
            mesh.close()
        }
    }

    @Test
    fun `PeerMeshMuxSocket invokes onPeerSocketReopened on silent grace reconnect while holding CONNECTED`() = runBlocking {
        val peers = listOf(
            PeerEndpoint("a", "Host A", "https://a.ts.net:58942", "tok"),
            PeerEndpoint("b", "Host B", "https://b.ts.net:58942", "tok"),
        )
        val transitions = CopyOnWriteArrayList<Pair<String, PeerConnectionState>>()
        val reopened = CopyOnWriteArrayList<String>()
        val clientReceived = CopyOnWriteArrayList<String>()
        val sentByPeerAttempt = java.util.concurrent.ConcurrentHashMap<String, MutableList<String>>()
        val attemptsByPeer = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val sinksByPeer = java.util.concurrent.ConcurrentHashMap<String, WsChannelSink>()

        val mesh = PeerMeshMuxSocket(
            peers = peers,
            client = OkHttpClient(),
            sink = object : WsChannelSink {
                override fun onOpen() {}
                override fun onMessage(text: String) { clientReceived.add(text) }
                override fun onClosed(cause: Throwable?) {}
            },
            onPeerStateChange = { id, st -> transitions.add(id to st) },
            onPeerSocketReopened = { id -> reopened.add(id) },
            offlineGraceForegroundMs = 1_500L,
            socketFactory = { peer, sink ->
                val attempt = attemptsByPeer.computeIfAbsent(peer.id) { java.util.concurrent.atomic.AtomicInteger(0) }
                    .incrementAndGet()
                sinksByPeer[peer.id] = sink
                val key = "${peer.id}:$attempt"
                val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
                sentByPeerAttempt[key] = sent
                object : MuxSocket {
                    override fun start() {
                        // Delay attempt 3 for peer "a" so we can assert onOpen triggers reopened cleanly on explicit reconnect.
                        if (peer.id == "a" && attempt == 3) return
                        sink.onOpen()
                    }
                    override fun send(text: String): Boolean {
                        sent.add(text)
                        return true
                    }
                    override fun close() {}
                }
            },
        )
        try {
            mesh.start()
            assertEquals("Initial connect must not trigger onPeerSocketReopened", 0, reopened.size)
            assertTrue(mesh.send("""{"type":"open","streamId":"ctl-1","endpoint":"session/control"}"""))
            assertTrue(mesh.send("""{"type":"open","streamId":"f-1","endpoint":"session/follow","payload":{"args":{"sessionId":"s1__a"}}}"""))

            // 1. forceReconnectPeer inside grace window -> direct stream gets host-disconnected,
            //    peerStates stays CONNECTED, session/control re-opens, and onPeerSocketReopened fires for "a".
            mesh.forceReconnectPeer("a")
            assertTrue("a must hold CONNECTED during silent recycle", transitions.none { it.first == "a" && it.second == PeerConnectionState.OFFLINE })
            assertTrue(
                "session/follow must receive peer-mesh/host-disconnected on forceReconnectPeer",
                clientReceived.any { it.contains("\"streamId\":\"f-1\"") && it.contains("peer-mesh/host-disconnected") },
            )
            assertEquals("onPeerSocketReopened must fire for a on attempt 2", listOf("a"), reopened.toList())
            assertTrue(
                "session/control must re-open on replacement socket",
                sentByPeerAttempt["a:2"]!!.any { it.contains("session/control") },
            )

            // 2. onClosed inside grace window -> fast reconnect also fires onPeerSocketReopened while holding CONNECTED.
            clientReceived.clear()
            assertTrue(mesh.send("""{"type":"open","streamId":"f-2","endpoint":"session/follow","payload":{"args":{"sessionId":"s1__a"}}}"""))
            sinksByPeer["a"]!!.onClosed(RuntimeException("brief jitter"))
            assertTrue(
                "session/follow must receive peer-mesh/host-disconnected on onClosed",
                clientReceived.any { it.contains("\"streamId\":\"f-2\"") && it.contains("peer-mesh/host-disconnected") },
            )
            kotlinx.coroutines.delay(500L)
            assertEquals(3, attemptsByPeer["a"]!!.get())
            sinksByPeer["a"]!!.onOpen()
            assertTrue("a must still hold CONNECTED during fast jitter recovery", transitions.none { it.first == "a" && it.second == PeerConnectionState.OFFLINE })
            assertEquals("onPeerSocketReopened must fire again for a on attempt 3", listOf("a", "a"), reopened.toList())
            assertTrue(
                "session/control must re-open on attempt 3 socket",
                sentByPeerAttempt["a:3"]!!.any { it.contains("session/control") },
            )
        } finally {
            mesh.close()
        }
    }
}
