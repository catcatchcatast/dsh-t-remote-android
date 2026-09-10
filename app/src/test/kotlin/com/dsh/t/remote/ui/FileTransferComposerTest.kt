package com.dsh.t.remote.ui

import com.dsh.t.remote.data.DshFileUploadState
import com.dsh.t.remote.filetransfer.AttachmentHandling
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class FileTransferComposerTest {
    @Test
    fun genericCompletedFileInjectsProjectPathAndCopyInstructionOnlyWhenSending() {
        val file = PendingFileUi(
            transferId = "transfer-1",
            displayName = "archive.bin",
            totalBytes = 10,
            progressPercent = 100,
            state = DshFileUploadState.COMPLETED,
            handling = AttachmentHandling.GENERIC,
            serverPath = ".dsh-uploads/session-1/abc-archive.bin",
            genericPrompt = null,
            errorMessage = null,
        )

        assertThat(attachmentPromptText("请检查", listOf(file))).isEqualTo(
            "请检查\n\n附件：@.dsh-uploads/session-1/abc-archive.bin\n" +
                "该格式当前不能直接解析。请先将它复制到项目中合适的可见位置，\n" +
                "再按用户要求处理，并在回复中说明复制后的路径。",
        )
    }

    @Test
    fun cardSeamExposesEveryTransferPhaseAndPercentage() {
        assertThat(fileTransferStatusLabel(DshFileUploadState.UPLOADING)).isEqualTo("上传中")
        assertThat(fileTransferStatusLabel(DshFileUploadState.VERIFYING)).isEqualTo("校验中")
        assertThat(fileTransferStatusLabel(DshFileUploadState.COMPLETED)).isEqualTo("已完成")
        assertThat(fileTransferStatusLabel(DshFileUploadState.PAUSED)).isEqualTo("已暂停")
        assertThat(fileTransferStatusLabel(DshFileUploadState.FAILED)).isEqualTo("上传失败")
    }
}
