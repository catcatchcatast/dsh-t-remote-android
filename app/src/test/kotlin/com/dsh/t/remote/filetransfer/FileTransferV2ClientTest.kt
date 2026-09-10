package com.dsh.t.remote.filetransfer

import com.dsh.t.remote.dsh.HttpTransportResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayOutputStream
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
class FileTransferV2ClientTest {
    @Test
    fun v2RequestsUseSessionHeaderRoutesAndRawChunkBytes() {
        runBlocking {
            val transport = RecordingFileTransferTransport(
                responses = listOf(
                    HttpTransportResponse(200, """{"protocolVersion":2,"enabled":true,"chunkSize":4194304,"maxFileBytes":1073741824}"""),
                    HttpTransportResponse(201, """{"uploadId":"upload-1","offset":0,"chunkSize":4194304,"maxFileBytes":1073741824}"""),
                    HttpTransportResponse(200, """{"uploadId":"upload-1","offset":2}"""),
                    HttpTransportResponse(200, """{"offset":5}"""),
                    HttpTransportResponse(200, """{"attachmentPath":".dsh-uploads/session-1/abc-data.bin","handling":"generic","sha256":"abc"}"""),
                ),
            )
            val client = DshFileTransferV2Client(transport)

            val description = client.describe("session-1")
            val initialized = client.createTransfer(
                sessionId = "session-1",
                request = FileTransferInitRequest(
                    fileName = "data.bin",
                    mediaType = "application/octet-stream",
                    totalBytes = 5,
                ),
            )
            val status = client.transferStatus("session-1", "upload-1")
            val patched = client.patchChunk(
                sessionId = "session-1",
                uploadId = "upload-1",
                offset = 2,
                bytes = byteArrayOf(0, 1, 2),
            )
            val committed = client.commitTransfer("session-1", "upload-1", "f".repeat(64))

            assertThat(description).isEqualTo(FileTransferDescription(2, true, 4 * 1024 * 1024, 1024L * 1024 * 1024))
            assertThat(initialized.uploadId).isEqualTo("upload-1")
            assertThat(status.confirmedOffset).isEqualTo(2)
            assertThat(patched.confirmedOffset).isEqualTo(5)
            assertThat(committed).isEqualTo(
                FileTransferCommitResult(
                    path = ".dsh-uploads/session-1/abc-data.bin",
                    handling = AttachmentHandling.GENERIC,
                    sha256 = "abc",
                ),
            )

            assertThat(transport.calls.map { it.method to it.path }).containsExactly(
                "GET" to "/api/upload/v2/describe",
                "POST" to "/api/upload/v2/transfers",
                "GET" to "/api/upload/v2/transfers/upload-1",
                "PATCH" to "/api/upload/v2/transfers/upload-1",
                "POST" to "/api/upload/v2/transfers/upload-1/commit",
            )
            assertThat(transport.calls.map { it.headers["X-Session-ID"] }).containsOnly("session-1")
            val initJson = JSONObject(transport.calls[1].body.toString(Charsets.UTF_8))
            assertThat(initJson.getString("fileName")).isEqualTo("data.bin")
            assertThat(initJson.getString("name")).isEqualTo("data.bin")
            assertThat(initJson.getLong("size")).isEqualTo(5)
            assertThat(transport.calls[3].headers["Upload-Offset"]).isEqualTo("2")
            assertThat(transport.calls[3].headers["X-Chunk-SHA256"])
                .isEqualTo("ae4b3280e56e2faf83f414a6e3dabe9d5fbe18976544c05fed121accb85b53fc")
            assertThat(transport.calls[3].body).containsExactly(0, 1, 2)
            assertThat(transport.calls[3].body.toString(Charsets.UTF_8)).doesNotContain("AAEC")
            assertThat(JSONObject(transport.calls[4].body.toString(Charsets.UTF_8)).getString("sha256")).isEqualTo("f".repeat(64))
        }
    }

    @Test
    fun responseAliasesRemainCompatibleWithEarlyV2Hosts() {
        runBlocking {
            val transport = RecordingFileTransferTransport(
                responses = listOf(
                    HttpTransportResponse(200, """{"version":2,"chunkSizeBytes":4194304,"maxBytes":1073741824}"""),
                    HttpTransportResponse(200, """{"id":"upload-a","confirmedOffset":9}"""),
                    HttpTransportResponse(200, """{"relativePath":".dsh-uploads/s/a.dat","attachmentHandling":"readable","checksum":"d"}"""),
                ),
            )
            val client = DshFileTransferV2Client(transport)

            assertThat(client.describe("s").chunkSize).isEqualTo(4 * 1024 * 1024)
            assertThat(
                client.createTransfer(
                    "s",
                    FileTransferInitRequest("a.dat", "text/plain", 9),
                ),
            ).isEqualTo(FileTransferTransfer("upload-a", 9, 4 * 1024 * 1024, 1024L * 1024 * 1024))
            assertThat(client.commitTransfer("s", "upload-a", null)).isEqualTo(
                FileTransferCommitResult(
                    path = ".dsh-uploads/s/a.dat",
                    handling = AttachmentHandling.READABLE,
                    sha256 = "d",
                ),
            )
        }
    }

    @Test
    fun deployedPluginDescribeShapeIsAccepted() {
        runBlocking {
            val transport = RecordingFileTransferTransport(
                responses = listOf(
                    HttpTransportResponse(
                        200,
                        """{"protocol":"file-transfer-v2","maxFileBytes":1073741824,"chunkBytes":4194304,"supportsResume":true}""",
                    ),
                ),
            )

            assertThat(DshFileTransferV2Client(transport).describe("session-real"))
                .isEqualTo(FileTransferDescription(2, true, 4 * 1024 * 1024, 1024L * 1024 * 1024))
        }
    }

    @Test
    fun commitPrefersWorkspaceRelativePathOverServerAbsolutePath() {
        runBlocking {
            val transport = RecordingFileTransferTransport(
                responses = listOf(
                    HttpTransportResponse(
                        200,
                        """{"path":"/home/user/project/.dsh-uploads/s/file.bin","relativePath":".dsh-uploads/s/file.bin","handling":"generic"}""",
                    ),
                ),
            )

            assertThat(DshFileTransferV2Client(transport).commitTransfer("s", "upload-a", null).path)
                .isEqualTo(".dsh-uploads/s/file.bin")
        }
    }

    @Test
    fun cancellationRemainsCancellationInsteadOfBecomingTransferFailure() {
        runBlocking {
            val cancellation = CancellationException("user cancelled upload")
            val client = DshFileTransferV2Client(
                object : FileTransferTransport {
                    override suspend fun execute(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: FileTransferRequestBody?,
                    ): HttpTransportResponse = throw cancellation
                },
            )

            val error = runCatching { client.describe("session-1") }.exceptionOrNull()

            assertThat(error).isSameAs(cancellation)
        }
    }

    private class RecordingFileTransferTransport(
        private val responses: List<HttpTransportResponse>,
    ) : FileTransferTransport {
        val calls = mutableListOf<Call>()
        private var responseIndex = 0

        override suspend fun execute(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: FileTransferRequestBody?,
        ): HttpTransportResponse {
            val output = ByteArrayOutputStream()
            body?.writeTo(output)
            calls += Call(method, path, headers, output.toByteArray())
            return responses[responseIndex++]
        }
    }

    private data class Call(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )
}
