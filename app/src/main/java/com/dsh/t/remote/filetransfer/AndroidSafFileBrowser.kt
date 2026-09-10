package com.dsh.t.remote.filetransfer

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Provider-advertised SAF mutation operations. Do not infer these from [DocumentFile.canWrite]. */
data class AndroidSafFileCapabilities(
    val supportsCreate: Boolean,
    val supportsRename: Boolean,
    val supportsDelete: Boolean,
)

/**
 * Maps [DocumentsContract.Document.COLUMN_FLAGS] to the operations this UI may offer.
 *
 * A writable document does not necessarily allow creating children, renaming, or deleting it;
 * document providers are authoritative for those three independent capabilities.
 */
internal fun androidSafFileCapabilities(flags: Int, isDirectory: Boolean): AndroidSafFileCapabilities = AndroidSafFileCapabilities(
    supportsCreate = isDirectory && (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE != 0),
    supportsRename = flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME != 0,
    supportsDelete = flags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE != 0,
)

/** Returns the selected document id without collapsing a tree child back to its grant root. */
internal fun androidSafDocumentId(uri: Uri): String = if (uri.pathSegments.contains("document")) {
    DocumentsContract.getDocumentId(uri)
} else {
    DocumentsContract.getTreeDocumentId(uri)
}

/** Normalizes a bare tree grant to the provider document URI required by mutation APIs. */
internal fun androidSafDocumentUri(uri: Uri): Uri = if (uri.pathSegments.contains("document")) {
    uri
} else {
    DocumentsContract.buildDocumentUriUsingTree(uri, androidSafDocumentId(uri))
}

data class AndroidFileBrowserEntry(
    val uri: Uri,
    val name: String,
    val isDirectory: Boolean,
    val size: Long?,
    val modifiedAt: Long,
    val readable: Boolean,
    val writable: Boolean,
    val supportsCreate: Boolean,
    val supportsRename: Boolean,
    val supportsDelete: Boolean,
)

@Singleton
class AndroidSafFileBrowser @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun takeTreePermission(uri: Uri) {
        context.contentResolver.takePersistableUriPermission(
            uri,
            android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
    }

    fun tree(uri: Uri): DocumentFile? = DocumentFile.fromTreeUri(context, uri)

    fun document(uri: Uri): DocumentFile? = when {
        DocumentsContract.isDocumentUri(context, uri) || uri.pathSegments.contains("document") ->
            DocumentFile.fromSingleUri(context, uri)

        DocumentsContract.isTreeUri(uri) -> DocumentFile.fromTreeUri(context, uri)

        else -> DocumentFile.fromSingleUri(context, uri) ?: DocumentFile.fromTreeUri(context, uri)
    }

    fun capabilities(uri: Uri): AndroidSafFileCapabilities {
        val document = document(uri) ?: return AndroidSafFileCapabilities(false, false, false)
        return capabilities(document)
    }

    fun list(directoryUri: Uri): List<AndroidFileBrowserEntry> {
        val childUris = runCatching {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                directoryUri,
                androidSafDocumentId(directoryUri),
            )
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),
                null,
                null,
                null,
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                buildList {
                    while (cursor.moveToNext()) {
                        add(DocumentsContract.buildDocumentUriUsingTree(directoryUri, cursor.getString(idColumn)))
                    }
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
        return childUris
            .mapNotNull { uri -> document(uri)?.let(::toEntry) }
            .sortedWith(compareByDescending<AndroidFileBrowserEntry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    fun createDirectory(parentUri: Uri, name: String): AndroidFileBrowserEntry? {
        val parent = document(parentUri)?.takeIf { it.isDirectory } ?: return null
        if (!capabilities(parent).supportsCreate) return null
        val createdUri = runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                androidSafDocumentUri(parentUri),
                DocumentsContract.Document.MIME_TYPE_DIR,
                name,
            )
        }.getOrNull() ?: return null
        return document(createdUri)?.let(::toEntry)
    }

    fun createFile(parentUri: Uri, mimeType: String, name: String): DocumentFile? {
        val parent = document(parentUri)?.takeIf { it.isDirectory } ?: return null
        if (!capabilities(parent).supportsCreate) return null
        val createdUri = runCatching {
            DocumentsContract.createDocument(
                context.contentResolver,
                androidSafDocumentUri(parentUri),
                mimeType,
                name,
            )
        }.getOrNull() ?: return null
        return document(createdUri)
    }

    fun rename(uri: Uri, name: String): AndroidFileBrowserEntry? {
        val document = document(uri) ?: return null
        if (!capabilities(document).supportsRename || !document.renameTo(name)) return null
        return toEntry(document)
    }

    fun delete(uri: Uri): Boolean {
        val document = document(uri) ?: return false
        return capabilities(document).supportsDelete && document.delete()
    }

    fun findChild(parentUri: Uri, name: String): DocumentFile? = list(parentUri)
        .firstOrNull { it.name == name }
        ?.let { document(it.uri) }

    fun ensureDirectory(rootUri: Uri, relativeDirectory: String): DocumentFile? {
        if (document(rootUri)?.isDirectory != true) return null
        var currentUri = rootUri
        for (component in relativeDirectory.split('/').filter { it.isNotBlank() }) {
            val existing = findChild(currentUri, component)
            currentUri = when {
                existing == null -> {
                    createDirectory(currentUri, component)?.uri ?: return null
                }

                existing.isDirectory -> existing.uri

                else -> return null
            }
        }
        return document(currentUri)
    }

    fun resolver(): ContentResolver = context.contentResolver

    private fun capabilities(document: DocumentFile): AndroidSafFileCapabilities {
        val flags = runCatching {
            context.contentResolver.query(
                document.uri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getInt(0) else 0
            } ?: 0
        }.getOrDefault(0)
        return androidSafFileCapabilities(flags, document.isDirectory)
    }

    private fun toEntry(document: DocumentFile): AndroidFileBrowserEntry? {
        val name = document.name?.takeIf { it.isNotBlank() } ?: return null
        val operations = capabilities(document)
        return AndroidFileBrowserEntry(
            uri = document.uri,
            name = name,
            isDirectory = document.isDirectory,
            size = if (document.isFile) document.length().takeIf { it >= 0L } else null,
            modifiedAt = document.lastModified(),
            readable = document.canRead(),
            writable = document.canWrite(),
            supportsCreate = operations.supportsCreate,
            supportsRename = operations.supportsRename,
            supportsDelete = operations.supportsDelete,
        )
    }
}
