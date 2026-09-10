package com.dsh.t.remote.filetransfer

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class DshFileBrowserCoordinatorTest {
    @Test
    fun automaticRecoveryDoesNotBypassWaitingConflict() {
        assertThat(task(state = DshGenericTransferState.QUEUED).isAutomaticallyRecoverable).isTrue()
        assertThat(task(state = DshGenericTransferState.RUNNING).isAutomaticallyRecoverable).isTrue()
        assertThat(task(state = DshGenericTransferState.PAUSED).isAutomaticallyRecoverable).isTrue()
        assertThat(task(state = DshGenericTransferState.WAITING_CONFLICT).isAutomaticallyRecoverable).isFalse()
        assertThat(task(state = DshGenericTransferState.COMPLETED).isAutomaticallyRecoverable).isFalse()
    }

    @Test
    fun `error transition preserves latest server id and confirmed offset`() {
        val latest = task(serverTransferId = "server-transfer", confirmedOffset = 4L * 1024 * 1024)

        val paused = transferAfterBrowserError(latest, "transport", waitingForConflict = false)

        assertThat(paused.state).isEqualTo(DshGenericTransferState.PAUSED)
        assertThat(paused.serverTransferId).isEqualTo("server-transfer")
        assertThat(paused.confirmedOffset).isEqualTo(4L * 1024 * 1024)
    }

    @Test
    fun `oversize error is failed and is not retryable`() {
        val failed = transferAfterBrowserError(task(), FILE_TOO_LARGE_ERROR, waitingForConflict = false)

        assertThat(failed.state).isEqualTo(DshGenericTransferState.FAILED)
        assertThat(failed.isRetryable).isFalse()
    }

    @Test
    fun `keep both remaps an upload directory root as one unit`() {
        assertThat(remapUploadRelativePath("photos/2026/emoji-😀.png", "photos (1)"))
            .isEqualTo("photos (1)/2026/emoji-😀.png")
        assertThat(directoryRoot("photos/2026/emoji-😀.png")).isEqualTo("photos")
        assertThat(directoryRoot("single.bin")).isNull()
    }

    @Test
    fun `download partial resets when server transfer identity changes`() {
        val persisted = task(
            serverTransferId = "old-transfer",
            confirmedOffset = 1024L,
            direction = DshBrowserTransferDirection.DOWNLOAD,
            sha256 = "old-hash",
        )
        val server = serverDownload(transferId = "new-transfer", sha256 = "new-hash")

        assertThat(downloadPartialMustReset(persisted, server, partialLength = 1024L)).isTrue()
        val reset = resetDownloadProgress(persisted)
        assertThat(reset.serverTransferId).isNull()
        assertThat(reset.confirmedOffset).isZero()
        assertThat(reset.sha256).isNull()
    }

    @Test
    fun `download partial resumes only for the same server content identity`() {
        val persisted = task(
            serverTransferId = "transfer",
            confirmedOffset = 1024L,
            direction = DshBrowserTransferDirection.DOWNLOAD,
            sha256 = "same-hash",
        )
        val server = serverDownload(transferId = "transfer", sha256 = "same-hash")

        assertThat(downloadPartialMustReset(persisted, server, partialLength = 1024L)).isFalse()
        assertThat(downloadPartialMustReset(persisted, server.copy(sha256 = "changed"), partialLength = 1024L)).isTrue()
        assertThat(downloadPartialMustReset(persisted.copy(serverTransferId = null), server, partialLength = 1024L)).isTrue()
    }

    private fun task(
        serverTransferId: String? = null,
        confirmedOffset: Long = 0L,
        direction: DshBrowserTransferDirection = DshBrowserTransferDirection.UPLOAD,
        sha256: String? = null,
        state: DshGenericTransferState = DshGenericTransferState.QUEUED,
    ) = DshGenericFileTransfer(
        hostId = "host-a",
        sessionId = "session-a",
        transferId = "transfer-a",
        batchId = "batch-a",
        direction = direction,
        serverTransferId = serverTransferId,
        sourceReference = "content://provider/file",
        destinationReference = "/workspace",
        displayName = "file.bin",
        state = state,
        totalBytes = 10L * 1024 * 1024,
        confirmedOffset = confirmedOffset,
        sha256 = sha256,
    )

    private fun serverDownload(
        transferId: String,
        sha256: String,
    ) = DshBrowserTransfer(
        transferId = transferId,
        direction = DshBrowserTransferDirection.DOWNLOAD,
        status = "ready",
        size = 10L * 1024 * 1024,
        confirmedOffset = 0L,
        chunkBytes = 4 * 1024 * 1024,
        maxFileBytes = 1024L * 1024 * 1024,
        sha256 = sha256,
        sourcePath = "/workspace/file.bin",
        destinationPath = null,
    )
}
