package com.dsh.t.remote.filetransfer

import org.assertj.core.api.Assertions.assertThat
import org.junit.Test

class DshFileBrowserPersistenceModelTest {
    @Test
    fun `current SAF directory remains distinct from persisted authorization root`() {
        val location = DshFileBrowserLocation(
            hostId = "host-a",
            workspaceId = "workspace-a",
            phoneTreeUri = "content://provider/tree/root",
            phoneDirectoryUri = "content://provider/document/root%2Fcurrent",
            remotePath = "/workspace/current",
        )

        assertThat(location.phoneTreeUri).isEqualTo("content://provider/tree/root")
        assertThat(location.phoneDirectoryUri).isEqualTo("content://provider/document/root%2Fcurrent")
    }

    @Test
    fun `legacy location defaults its current directory to the authorization root`() {
        val location = DshFileBrowserLocation(
            hostId = "host-a",
            workspaceId = "workspace-a",
            phoneTreeUri = "content://provider/tree/root",
            remotePath = null,
        )

        assertThat(location.phoneDirectoryUri).isEqualTo(location.phoneTreeUri)
    }
}
