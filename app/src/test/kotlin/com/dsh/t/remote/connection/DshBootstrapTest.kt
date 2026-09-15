package com.dsh.t.remote.connection


import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.connectbot.data.entity.Host
import org.connectbot.service.TerminalBridge
import org.connectbot.transport.SSH
import org.connectbot.transport.SshCommandTimeoutRunner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
class DshBootstrapTest {
    @Test
    fun boundChannelProviderDoesNotFallBackToAnotherBridge() {
        val host = HostId("42")
        val bridge = Mockito.mock(TerminalBridge::class.java)
        val ssh = Mockito.mock(SSH::class.java)
        Mockito.`when`(bridge.host).thenReturn(Host(id = 42L))
        Mockito.`when`(bridge.transport).thenReturn(ssh)
        Mockito.`when`(ssh.isDshAuthenticated()).thenReturn(true)

        val provider = TerminalManagerDshSshChannelProvider(bridge)

        assertTrue(provider.channel(host) != null)

        Mockito.`when`(bridge.isDisconnected).thenReturn(true)
        assertNull(provider.channel(host))
    }

    @Test
    fun commandCancellationClosesRegisteredSshResourcesBeforeReturning() = runBlocking {
        val closed = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)

        val command = launch(Dispatchers.Default) {
            SshCommandTimeoutRunner.run(
                timeoutMillis = 10_000L,
                onClose = {
                    closed.set(true)
                    release.countDown()
                },
            ) {
                entered.countDown()
                try {
                    release.await()
                } finally {
                    exited.countDown()
                }
                Unit
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        command.cancelAndJoin()
        assertTrue(closed.get())
        assertTrue(exited.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun quickCompletionCannotRaceTimeoutRegistration() = runBlocking {
        repeat(100) {
            val closed = AtomicBoolean(false)
            assertEquals(
                Unit,
                SshCommandTimeoutRunner.run(
                    timeoutMillis = 5_000L,
                    onClose = { closed.set(true) },
                    operation = {},
                ),
            )
            assertFalse(closed.get())
        }
    }

    @Test
    fun commandTimeoutClosesResourcesAndInterruptsOperation() = runBlocking {
        val closed = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val exited = CountDownLatch(1)

        val result = runCatching {
            SshCommandTimeoutRunner.run(
                // This checks interruption of a running command, not thread startup within 25ms.
                timeoutMillis = 5_000L,
                onClose = { closed.set(true) },
            ) {
                entered.countDown()
                try {
                    CountDownLatch(1).await()
                } finally {
                    exited.countDown()
                }
            }
        }

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(exited.await(5, TimeUnit.SECONDS))
        assertTrue(closed.get())
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun operationFailureDoesNotCloseConnectionOwnedByCaller() = runBlocking {
        val closed = AtomicBoolean(false)

        val result = runCatching {
            SshCommandTimeoutRunner.run(
                timeoutMillis = 5_000L,
                onClose = { closed.set(true) },
            ) {
                throw IllegalStateException("operation failed")
            }
        }

        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertFalse(closed.get())
    }

    @Test
    fun commandCompletionOwnsConnectionAgainstLateTimeout() = runBlocking {
        val closed = AtomicBoolean(false)
        SshCommandTimeoutRunner.run(
            timeoutMillis = 1_000L,
            onClose = { closed.set(true) },
            operation = {},
        )
        Thread.sleep(1_100L)
        assertFalse(closed.get())
    }

    @Test
    fun parsesOnlyTheBoundPortAndFixedFields() {
        val material = DshBootstrapMaterialParser.parse(validJson(), 3080)

        assertEquals(1, material.version)
        assertEquals(3080, material.port)
        assertEquals(42L, material.pid)
        assertEquals("instance-1", material.instanceId)
        assertEquals("https://remote.example:3080/?token=launch-token", material.authenticatedRootUrl)
        assertFalse(material.toString().contains("launch-token"))
    }

    @Test
    fun rejectsWrongPortWrongTypesUnknownFieldsAndOversizedOutput() {
        assertThrows(IllegalArgumentException::class.java) {
            DshBootstrapMaterialParser.parse(validJson(port = 3081), 3080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DshBootstrapMaterialParser.parse(validJson().replace("\"port\":3080", "\"port\":\"3080\""), 3080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DshBootstrapMaterialParser.parse(validJson().removeSuffix("}") + ",\"credential\":\"secret\"}", 3080)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DshBootstrapMaterialParser.parse(" ".repeat(DshBootstrapMaterialParser.MAX_STDOUT_BYTES + 1), 3080)
        }
    }

    @Test
    fun fixedReadCommandResolvesWindowsAndPosixHomesWithoutShellInput() {
        val command = DshBootstrapReadCommandBuilder.build(3080)
        assertEquals(listOf("node", "-e"), command.argv.take(2))
        assertEquals(3080, command.dshPort)
        val encoded = command.argv[2]
            .substringAfter("eval(Buffer.from('")
            .substringBefore("','base64')")
        val script = String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8)
        assertTrue(script.contains("require('node:os').homedir()") || script.contains("os=require('node:os')"))
        assertTrue(script.contains(".dsh-mobile"))
        assertTrue(script.contains("read-bootstrap.cjs"))
        assertTrue(script.contains("helper.readBootstrap(3080)"))
        assertTrue(command.asPortableShellCommand().startsWith("node -e \"eval(Buffer.from('"))
        try {
            DshBootstrapReadCommandBuilder.build(0)
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun sshReaderUsesDedicatedReadChannelAndPreservesRc8Absence() {
        runBlocking {
            val channel = Mockito.mock(DshSshChannel::class.java)
            Mockito.`when`(channel.readDshBootstrap(3080)).thenReturn(validJson())
            val provider = Mockito.mock(DshSshChannelProvider::class.java)
            Mockito.`when`(provider.channel(HostId("host-1"))).thenReturn(channel)

            val reader = SshDshBootstrapReader(HostId("host-1"), provider, Dispatchers.Unconfined)
            val material = reader.read(3080)

            assertEquals("instance-1", material?.instanceId)
            Mockito.verify(channel).readDshBootstrap(3080)
            Mockito.verify(channel, Mockito.never()).executeDshWebBackground(Mockito.anyInt())
        }
    }

    @Test
    fun sshReaderReturnsNullForRc8WithoutHelper() {
        runBlocking {
            val channel = Mockito.mock(DshSshChannel::class.java)
            Mockito.`when`(channel.readDshBootstrap(3080)).thenReturn(null)
            val provider = Mockito.mock(DshSshChannelProvider::class.java)
            Mockito.`when`(provider.channel(HostId("host-1"))).thenReturn(channel)

            val reader = SshDshBootstrapReader(HostId("host-1"), provider, Dispatchers.Unconfined)

            assertEquals(null, reader.read(3080))
        }
    }

    private fun validJson(port: Int = 3080): String = "{\"version\":1,\"port\":$port,\"pid\":42,\"instanceId\":\"instance-1\",\"authenticatedRootUrl\":\"https://remote.example:3080/?token=launch-token\"}"
}
