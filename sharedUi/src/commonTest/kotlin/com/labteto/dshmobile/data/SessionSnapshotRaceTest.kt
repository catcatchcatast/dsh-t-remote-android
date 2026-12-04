package com.labteto.dshmobile.data

import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.connection.ConnectionUiState
import com.labteto.dshmobile.connection.HarnessConnection
import com.labteto.dshmobile.connection.HostConfig
import com.labteto.dshmobile.core.wire.DshApiClient
import com.labteto.dshmobile.core.wire.HostGeneration
import com.labteto.dshmobile.core.wire.MuxSocket
import com.labteto.dshmobile.core.wire.PeerMeshIds
import com.labteto.dshmobile.core.wire.RemoteStreamMux
import com.labteto.dshmobile.core.wire.RpcHttpResponse
import com.labteto.dshmobile.core.wire.RpcTransport
import com.labteto.dshmobile.core.wire.WireJson
import com.labteto.dshmobile.core.wire.WsChannelSink
import com.labteto.dshmobile.core.wire.dto.HostDescription
import com.labteto.dshmobile.core.wire.dto.RemoteEventFrame
import com.labteto.dshmobile.core.wire.dto.SessionListValue
import com.labteto.dshmobile.core.wire.dto.SessionSummary
import com.labteto.dshmobile.testing.assertEquals
import com.labteto.dshmobile.testing.assertNotNull
import com.labteto.dshmobile.testing.assertNull
import com.labteto.dshmobile.testing.assertTrue
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.Source
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * Regression tests for the multi-host / reconnect race where `session/control` frames (`baseline`
 * or `projection`) arrive before `session/follow`'s opening `snapshot` — or where a peer reconnects
 * after `openSession` initially failed while offline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionSnapshotRaceTest {

    @BeforeTest
    fun mainDispatcher() {
        Dispatchers.setMain(Dispatchers.Default)
    }

    @AfterTest
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    @Test
    fun `control baseline before follow snapshot does not publish an empty transcript`() = runTest {
        val rig = Rig()
        withContext(Dispatchers.Default) {
            rig.link.up()
            val controlSid = rig.mux.awaitControlStreamId()
            val followSid = rig.mux.awaitFollowStreamId(SESSION_A)

            // Control baseline lands first with full projections (46 turns) before follow snapshot.
            rig.mux.emitControlBaseline(controlSid, SESSION_A)
            delay(200)

            assertNull(
                "conversation must stay null (loading skeleton) until follow snapshot arrives",
                rig.store.currentConversation.value,
            )

            // Now follow snapshot lands with real user message.
            rig.mux.emitFollowSnapshot(followSid, SESSION_A, "hello from ubuntu")
            val conv = withTimeout(WAIT_MS) {
                rig.store.currentConversation.first { it != null && it.nodes.isNotEmpty() }
            }
            assertNotNull(conv)
            assertTrue("projections from control baseline survive into snapshot", "sessionStats" in conv!!.projections)
        }
    }

    @Test
    fun `reopening the same session preserves painted messages until new snapshot arrives`() = runTest {
        val rig = Rig()
        withContext(Dispatchers.Default) {
            rig.link.up()
            val controlSid = rig.mux.awaitControlStreamId()
            val firstFollowSid = rig.mux.awaitFollowStreamId(SESSION_A)
            rig.mux.emitFollowSnapshot(firstFollowSid, SESSION_A, "existing message")
            withTimeout(WAIT_MS) {
                rig.store.currentConversation.first { it != null && it.nodes.isNotEmpty() }
            }

            // Re-open same session (e.g. reconnect baseline) and let control baseline arrive first.
            rig.store.openSession(SESSION_A)
            rig.mux.awaitFollowStreamId(SESSION_A, afterStreamId = firstFollowSid)
            rig.mux.emitControlBaseline(controlSid, SESSION_A)
            delay(200)

            val conv = rig.store.currentConversation.value
            assertNotNull(conv)
            assertTrue(
                "reopening the same session must not wipe existing nodes to empty welcome state",
                conv!!.nodes.isNotEmpty(),
            )
        }
    }

    @Test
    fun `peer coming online recovers both follow stream and model catalog`() = runTest {
        val rig = Rig(failInitialFollow = true, failInitialModels = true)
        withContext(Dispatchers.Default) {
            rig.link.up()
            val firstFollowSid = rig.mux.awaitFollowStreamId(SESSION_A)
            // Initial follow failed while peer was offline, models also stayed null.
            delay(200)
            assertNull("conversation stays null while peer offline", rig.store.currentConversation.value)
            assertNull("models stay null while peer offline", rig.store.models.value)

            // Peer comes online -> allow RPCs & follow and trigger onPeerBecameOnline.
            rig.transport.failModels = false
            rig.mux.failNextFollow = false
            rig.store.onPeerBecameOnline(HOST_ID)

            val recoveredFollowSid = rig.mux.awaitFollowStreamId(SESSION_A, afterStreamId = firstFollowSid)
            rig.mux.emitFollowSnapshot(recoveredFollowSid, SESSION_A, "recovered after peer online")

            val conv = withTimeout(WAIT_MS) {
                rig.store.currentConversation.first { it != null && it.nodes.isNotEmpty() }
            }
            assertNotNull(conv)
            val models = withTimeout(WAIT_MS) {
                rig.store.models.first { it != null }
            }
            assertNotNull(models)
            assertEquals("gemini-4", models!!.current.model)
        }
    }

    // ------------------------------------------------------------------ fakes

    private class Rig(failInitialFollow: Boolean = false, failInitialModels: Boolean = false) {
        val transport = ScriptedTransport(failModels = failInitialModels)
        val mux = ScriptedMux(failNextFollow = failInitialFollow)
        val link = Link(DshApiClient(transport), mux.mux)
        val store = SessionStore(Platform(), link, FixedLastSessions(SESSION_A))
    }

    private class MemoryStore : KeyValueStore {
        private val lock = SynchronizedObject()
        private val values = HashMap<String, String>()
        override fun getString(key: String): String? = synchronized(lock) { values[key] }
        override fun edit(changes: Map<String, String?>) = synchronized(lock) {
            changes.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
        }
    }

    private class Platform : StorePlatform {
        override val noCurrentGoalMessage = "No goal"
        override val migrationRequiredMessage = "Migration"
        override val subagentReadOnlyMessage = "Read only"
        override val timeZoneId = "UTC"
        override val timeZoneOffsetSeconds = 0
        override val languageTag = "en-US"
        override val language = "en"
        override val appVersion = "0.0.0-test"
        override val pluginOperationStore: KeyValueStore = MemoryStore()
        override val composerDraftStore: KeyValueStore = MemoryStore()
        override fun log(message: String, throwable: Throwable?) = Unit
    }

    private class FixedLastSessions(private val remembered: String) : LastSessionStore {
        override suspend fun lastSessionId(host: HostConfig): String = remembered
        override suspend fun setLastSessionId(hostKey: String, sessionId: String) = Unit
    }

    private class ScriptedTransport(var failModels: Boolean = false) : RpcTransport {
        override suspend fun post(path: String, body: String): RpcHttpResponse {
            val rpcId = WireJson.parseToJsonElement(body).jsonObject["rpcId"]
            val result = when {
                path.endsWith("/session/list") ->
                    """{"ok":true,"value":${WireJson.encodeToString(SessionListValue.serializer(), LIST)}}"""
                path.endsWith("/session/modelCatalog") && !failModels ->
                    """{"ok":true,"value":{"default":{"provider":"google","model":"gemini-4","reasoningEffort":"high"},"routableProviders":["google"],"groups":[],"failures":[]}}"""
                path.endsWith("/session/modelCatalog") ->
                    """{"ok":false,"error":{"code":"peer-mesh/host-offline","message":"offline","details":{}}}"""
                else ->
                    """{"ok":false,"error":{"code":"gateway/internal","message":"unregistered","details":{}}}"""
            }
            return RpcHttpResponse(200, """{"type":"server-response","rpcId":$rpcId,"result":$result}""")
        }

        override suspend fun <T> download(path: String, consume: (String?, String?, Source) -> T): T = error("unused")
        override suspend fun upload(
            path: String,
            contentType: String,
            contentLength: Long,
            body: Source,
            onProgress: ((Long) -> Unit)?,
        ): RpcHttpResponse = error("unused")
    }

    private class ScriptedMux(var failNextFollow: Boolean = false) {
        private val lock = SynchronizedObject()
        private var sinkRef: WsChannelSink? = null
        private var controlStreamId: String? = null
        private val followStreams = mutableListOf<Pair<String, String>>() // (streamId, sessionId)

        val mux = RemoteStreamMux { sink ->
            synchronized(lock) { sinkRef = sink }
            object : MuxSocket {
                override fun start() = sink.onOpen()
                override fun close() = Unit
                override fun send(text: String): Boolean {
                    val frame = WireJson.parseToJsonElement(text).jsonObject
                    val type = frame["type"]?.jsonPrimitive?.content ?: return true
                    val streamId = frame["streamId"]?.jsonPrimitive?.content ?: return true
                    if (type == "open") {
                        val endpoint = frame["endpoint"]?.jsonPrimitive?.content
                        if (endpoint == "session/control") {
                            synchronized(lock) { controlStreamId = streamId }
                        } else if (endpoint == "session/follow") {
                            val sid = followedSession(frame["payload"]?.jsonObject)
                            val shouldFail = synchronized(lock) {
                                followStreams += streamId to sid
                                failNextFollow
                            }
                            if (shouldFail) {
                                sink.onMessage(
                                    """{"type":"error","streamId":"$streamId","error":{"code":"peer-mesh/host-offline","message":"offline"}}""",
                                )
                            }
                        }
                    }
                    return true
                }
            }
        }.also { it.start() }

        private fun followedSession(payload: JsonObject?): String {
            val address = payload?.get("args")?.jsonObject?.get("request")?.jsonObject?.get("address")?.jsonObject
            return address?.get("sessionId")?.jsonPrimitive?.content ?: "?"
        }

        suspend fun awaitControlStreamId(): String = withTimeout(WAIT_MS) {
            while (true) {
                synchronized(lock) { controlStreamId }?.let { return@withTimeout it }
                delay(20)
            }
            error("unreachable")
        }

        suspend fun awaitFollowStreamId(sessionId: String, afterStreamId: String? = null): String = withTimeout(WAIT_MS) {
            while (true) {
                val found = synchronized(lock) {
                    val idx = if (afterStreamId == null) -1 else followStreams.indexOfLast { it.first == afterStreamId }
                    followStreams.drop(idx + 1).firstOrNull { it.second == sessionId }?.first
                }
                if (found != null) return@withTimeout found
                delay(20)
            }
            error("unreachable")
        }

        fun emitControlBaseline(streamId: String, sessionId: String) {
            val sink = synchronized(lock) { sinkRef } ?: return
            sink.onMessage(
                """{"type":"item","streamId":"$streamId","value":{"type":"baseline","hostId":"$HOST_ID","value":{"queues":{},"jobs":{},"projections":{"$sessionId":{"asOfSeq":50,"values":{"sessionStats":{"turns":46,"steps":740}}}}}}}""",
            )
        }

        fun emitFollowSnapshot(streamId: String, sessionId: String, userText: String) {
            val sink = synchronized(lock) { sinkRef } ?: return
            sink.onMessage(
                """{"type":"item","streamId":"$streamId","value":{"type":"snapshot","cursor":10,"hasMore":false,"records":[{"type":"event","event":{"seq":1,"type":"user/message","time":1000,"data":{"text":"$userText","source":{"kind":"user"}}}}],"projections":{"asOfSeq":10,"values":{}}}}""",
            )
        }
    }

    private class Link(private val api: DshApiClient, private val mux: RemoteStreamMux) : HarnessConnection {
        private val mutable = MutableStateFlow(ConnectionUiState())
        override val state: StateFlow<ConnectionUiState> = mutable.asStateFlow()
        override var generation: HostGeneration? = null
            private set
        override var connectedApi: DshApiClient? = null
            private set
        override val eventFrames = MutableSharedFlow<RemoteEventFrame>()

        suspend fun up() {
            withTimeout(WAIT_MS) { mutable.subscriptionCount.first { it >= 2 } }
            val description = HostDescription("/home/ubuntu")
            generation = HostGeneration(description, "client-1", mux)
            connectedApi = api
            mutable.value = ConnectionUiState(
                phase = ConnectionPhase.CONNECTED,
                host = HOST,
                description = description,
                hasConnected = true,
                connectedGeneration = 1,
            )
        }

        override suspend fun connect(config: HostConfig) = Unit
        override fun disconnect() = Unit
        override fun reconnectIfNeeded() = Unit
    }

    private companion object {
        const val WAIT_MS = 10_000L
        const val HOST_ID = "ubuntu-dell"
        val SESSION_A = PeerMeshIds.encode(HOST_ID, "sess-wx-01")
        val HOST = HostConfig(id = "mesh", name = "Tailnet", host = "mesh.tailnet.local", port = 58942)
        val LIST = SessionListValue(
            items = listOf(
                SessionSummary(sessionId = SESSION_A, updatedAt = 5_000, running = false, blank = false),
            ),
        )
    }
}
