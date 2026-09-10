package com.dsh.t.remote.filetransfer

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AndroidSafFileBrowserTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val browser = AndroidSafFileBrowser(context)

    @Test
    fun `saf flags distinguish create rename and delete`() {
        val createOnly = androidSafFileCapabilities(
            DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE,
            isDirectory = true,
        )
        val renameDelete = androidSafFileCapabilities(
            DocumentsContract.Document.FLAG_SUPPORTS_RENAME or DocumentsContract.Document.FLAG_SUPPORTS_DELETE,
            isDirectory = false,
        )

        assertThat(createOnly.supportsCreate).isTrue()
        assertThat(createOnly.supportsRename).isFalse()
        assertThat(createOnly.supportsDelete).isFalse()
        assertThat(renameDelete.supportsCreate).isFalse()
        assertThat(renameDelete.supportsRename).isTrue()
        assertThat(renameDelete.supportsDelete).isTrue()
    }

    @Test
    fun `tree root uri is opened as a tree document`() {
        val treeUri = Uri.parse("content://com.android.providers.downloads.documents/tree/downloads")

        val document = browser.document(treeUri)

        assertThat(document).isNotNull
        assertThat(document!!.uri).isEqualTo(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri)),
        )
    }

    @Test
    fun `tree child document uri remains the selected child`() {
        val childUri = Uri.parse(
            "content://com.android.providers.downloads.documents/tree/downloads/document/downloads%2Fchild",
        )

        val document = browser.document(childUri)

        assertThat(document).isNotNull
        assertThat(document!!.uri).isEqualTo(childUri)
    }

    @Test
    fun `saf mutation uri keeps tree child identity`() {
        val treeUri = Uri.parse("content://com.android.providers.downloads.documents/tree/downloads")
        val childUri = Uri.parse(
            "content://com.android.providers.downloads.documents/tree/downloads/document/downloads%2Fchild",
        )

        assertThat(androidSafDocumentId(treeUri)).isEqualTo("downloads")
        assertThat(androidSafDocumentUri(treeUri)).isEqualTo(
            DocumentsContract.buildDocumentUriUsingTree(treeUri, "downloads"),
        )
        assertThat(androidSafDocumentId(childUri)).isEqualTo("downloads/child")
        assertThat(androidSafDocumentUri(childUri)).isEqualTo(childUri)
    }
}
