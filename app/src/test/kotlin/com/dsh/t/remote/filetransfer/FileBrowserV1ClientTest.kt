package com.dsh.t.remote.filetransfer

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dsh.t.remote.dsh.HttpTransportResponse
import kotlinx.coroutines.CancellationException
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class FileBrowserV1ClientTest {
    @Test
    fun `describe and list preserve session scope and parse remote entries`() = kotlinx.coroutines.test.runTest {
        val transport = RecordingBrowserTransport(
            responses = ArrayDeque(
                listOf(
                    HttpTransportResponse(
                        200,
                        """{"protocol":"file-browser-v1","protocolVersion":1,"platform":"linux","permissionScope":"dsh-process-user","processUser":"dsh-runner","workspacePath":"/work","homePath":"/home/user","maxFileBytes":1073741824,"chunkBytes":4194304,"capabilities":{"list":true,"mkdir":true,"rename":true,"permanentDelete":true,"upload":true,"download":true,"recursiveManifest":true,"symlinkTransfer":false}}""",
                    ),
                    HttpTransportResponse(
                        200,
                        """{"path":"/work","parentPath":"/","entries":[{"name":"src","path":"/work/src","kind":"directory","size":null,"modifiedAt":10,"readable":true,"writable":true,"transferable":true},{"name":"a.txt","path":"/work/a.txt","kind":"file","size":3,"modifiedAt":20,"readable":true,"writable":true,"transferable":true}],"nextCursor":null,"totalEntries":2}""",
                    ),
                ),
            ),
        )
        val client = DshFileBrowserV1Client(transport)

        val description = client.describe("session-1")
        val listing = client.list("session-1", "/work")

        assertThat(description.workspacePath).isEqualTo("/work")
        assertThat(description.processUser).isEqualTo("dsh-runner")
        assertThat(description.canDownload).isTrue()
        assertThat(listing.entries.map { it.name }).containsExactly("src", "a.txt")
        assertThat(transport.requests.map { it.path }).containsExactly(
            "/api/file-browser/v1/describe",
            "/api/file-browser/v1/list",
        )
        assertThat(transport.requests).allMatch { it.headers["X-Session-ID"] == "session-1" }
    }

    @Test
    fun `describe accepts legacy hosts that do not send process user`() = kotlinx.coroutines.test.runTest {
        val transport = RecordingBrowserTransport(
            responses = ArrayDeque(
                listOf(
                    HttpTransportResponse(
                        200,
                        """{"protocol":"file-browser-v1","protocolVersion":1,"platform":"linux","permissionScope":"dsh-process-user","workspacePath":"/work","homePath":"/home/user","maxFileBytes":1073741824,"chunkBytes":4194304,"capabilities":{}}""",
                    ),
                ),
            ),
        )

        assertThat(DshFileBrowserV1Client(transport).describe("session-legacy").processUser).isNull()
    }

    @Test
    fun `describe rejects a server max file limit above one gibibyte`() = kotlinx.coroutines.test.runTest {
        val transport = RecordingBrowserTransport(
            responses = ArrayDeque(
                listOf(
                    HttpTransportResponse(
                        200,
                        """{"protocol":"file-browser-v1","protocolVersion":1,"platform":"linux","permissionScope":"dsh-process-user","workspacePath":"/work","homePath":"/home/user","maxFileBytes":1073741825,"chunkBytes":4194304,"capabilities":{}}""",
                    ),
                ),
            ),
        )

        val error = runCatching { DshFileBrowserV1Client(transport).describe("session-limit") }.exceptionOrNull()
        assertThat(error).isInstanceOf(FileTransferHttpException::class.java)
        assertThat((error as FileTransferHttpException).reasonCode).isEqualTo("protocol")
    }

    @Test
    fun `download chunk streams binary bytes without text conversion`() = kotlinx.coroutines.test.runTest {
        val bytes = byteArrayOf(0, 1, 2, 127, -128, -1)
        val transport = RecordingBrowserTransport(streamBytes = bytes)
        val output = ByteArrayOutputStream()

        val result = DshFileBrowserV1Client(transport).downloadChunk(
            sessionId = "session-2",
            transferId = "transfer_1234",
            start = 4,
            endInclusive = 9,
            output = output,
        )

        assertThat(output.toByteArray()).containsExactly(*bytes)
        assertThat(result.bytesWritten).isEqualTo(bytes.size.toLong())
        assertThat(transport.streamRequest?.headers?.get("Range")).isEqualTo("bytes=4-9")
        assertThat(transport.streamRequest?.headers?.get("X-Session-ID")).isEqualTo("session-2")
    }

    @Test
    fun `cancellation remains cancellation instead of becoming browser failure`() = kotlinx.coroutines.test.runTest {
        val cancellation = CancellationException("user cancelled download")
        val transport = object : FileTransferTransport {
            override suspend fun execute(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: FileTransferRequestBody?,
            ): HttpTransportResponse = throw cancellation
        }

        val error = runCatching { DshFileBrowserV1Client(transport).describe("session-1") }.exceptionOrNull()

        assertThat(error).isSameAs(cancellation)
    }
}

private data class BrowserRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
)

private class RecordingBrowserTransport(
    private val responses: ArrayDeque<HttpTransportResponse> = ArrayDeque(),
    private val streamBytes: ByteArray = byteArrayOf(),
) : FileTransferTransport {
    val requests = mutableListOf<BrowserRequest>()
    var streamRequest: BrowserRequest? = null

    override suspend fun execute(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: FileTransferRequestBody?,
    ): HttpTransportResponse {
        requests += BrowserRequest(method, path, headers)
        return responses.removeFirst()
    }

    override suspend fun executeTo(
        method: String,
        path: String,
        headers: Map<String, String>,
        output: java.io.OutputStream,
    ): FileTransferStreamResponse {
        streamRequest = BrowserRequest(method, path, headers)
        output.write(streamBytes)
        return FileTransferStreamResponse(206, emptyMap(), streamBytes.size.toLong())
    }
}
