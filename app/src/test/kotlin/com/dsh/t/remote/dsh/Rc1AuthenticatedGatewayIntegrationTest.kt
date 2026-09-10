package com.dsh.t.remote.dsh


import com.dsh.t.remote.connection.DshBootstrapMaterialParser
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Opt-in read-only integration against an already running, isolated rc.1 instance. */
@RunWith(RobolectricTestRunner::class)
class Rc1AuthenticatedGatewayIntegrationTest {
    private fun launchUrl(): String {
        assumeTrue("Requires isolated rc.1 lab", System.getProperty("dsh.lab.enabled") == "true")
        val helper = Path.of(System.getProperty("user.home"), ".dsh-mobile", "read-bootstrap.cjs")
        val process = ProcessBuilder("node", helper.toString(), "3081").start()
        process.errorStream.close()
        try {
            check(process.waitFor(15, TimeUnit.SECONDS)) { "Isolated bootstrap timed out" }
            check(process.exitValue() == 0) { "Isolated bootstrap unavailable" }
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            return DshBootstrapMaterialParser.parse(stdout, 3081).authenticatedRootUrl
        } finally {
            process.destroy()
        }
    }

    @Test
    fun realOfficialExchangeAllowsGatewayWithoutChangingLegacyAnonymousBehavior() = runBlocking {
        // Keep the launch URL and cookie out of assertions, Gradle properties and reports.
        val launchUrl = launchUrl()
        val anonymous = LoopbackDshTransport(3081, Dispatchers.IO)
        val body = """{"type":"client-request","rpcId":"android-auth-gate","method":"session/list","payload":{"args":{"_request":{}}}}"""
        assertEquals(401, anonymous.post("/api/session/list", body).statusCode)

        val auth = LoopbackDshAuthSession(3081, launchUrl, Dispatchers.IO)
        val transport = LoopbackDshTransport(3081, Dispatchers.IO, authSession = auth)
        val response = transport.post("/api/session/list", body)
        assertEquals(200, response.statusCode)
        val envelope = JSONObject(response.body)
        assertEquals("android-auth-gate", envelope.getString("rpcId"))
        assertEquals(true, envelope.getJSONObject("result").getBoolean("ok"))
        assertEquals(401, anonymous.post("/api/session/list", body).statusCode)
    }

    @Test
    fun realAuthenticatedMuxCarriesTwoOfficialStreams() = runBlocking {
        val auth = LoopbackDshAuthSession(3081, launchUrl(), Dispatchers.IO)
        val mux = LoopbackDshRemoteMuxTransport(3081, authSession = auth)
        try {
            withTimeout(10_000) {
                val ready = async { mux.open("\$events", """{"args":{}}""").first() }
                val baseline = async { mux.open("workspace/follow", """{"args":{}}""").first() }
                assertEquals("ready", JSONObject(ready.await()).getString("type"))
                assertEquals("baseline", JSONObject(baseline.await()).getString("type"))
            }
        } finally {
            mux.close()
        }
    }

    @Test
    fun realCompatibilityResponsesDecodeInTheAndroidClient() = runBlocking {
        val auth = LoopbackDshAuthSession(3081, launchUrl(), Dispatchers.IO)
        val transport = LoopbackDshTransport(3081, Dispatchers.IO, authSession = auth)
        val api = DshMobileApiClient(HostId("isolated"), transport, transport, Dispatchers.Default)
        assertTrue(api.hostDescribe() is DshApiResult.Success)
        assertTrue(api.listWorkspaces() is DshApiResult.Success)
        assertTrue(api.listSessions(null) is DshApiResult.Success)
        assertTrue(api.sessionSyncDescription() is DshApiResult.Success)
        assertTrue(api.sessionSyncSnapshot() is DshApiResult.Success)
        assertTrue(api.sessionSyncV3Description() is DshApiResult.Success)
        assertTrue(api.sessionSyncV3Snapshot() is DshApiResult.Success)
    }
}
