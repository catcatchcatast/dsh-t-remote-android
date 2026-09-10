package com.dsh.t.remote.data


import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encryption seam used for all cached DSH content that can contain user text or paths. */
interface DshSensitiveBlobCodec {
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray

    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray = ByteArray(0)): ByteArray
}

/** Resolves one alias without allowing decrypt to create a replacement key. */
internal class DshSensitiveKeyResolver(
    private val existingKey: (String) -> SecretKey?,
    private val createKey: (String) -> SecretKey,
) {
    fun resolveForEncryption(alias: String): SecretKey = synchronized(lockFor(alias)) {
        existingKey(alias) ?: createKey(alias)
    }

    fun resolveForDecryption(alias: String): SecretKey = existingKey(alias)
        ?: throw GeneralSecurityException("Android Keystore key is unavailable")

    private fun lockFor(alias: String): Any = CREATION_LOCKS.computeIfAbsent(alias) { Any() }

    private companion object {
        val CREATION_LOCKS = ConcurrentHashMap<String, Any>()
    }
}

/** Internal bounded-read result used by local cache preparation before materializing an AES blob. */
internal sealed interface DshBoundedBlobRead {
    data class Value(val bytes: ByteArray) : DshBoundedBlobRead

    data class TooLarge(val encryptedBytes: Long) : DshBoundedBlobRead

    object MissingOrUnreadable : DshBoundedBlobRead
}

private val TOOL_DETAIL_NAMED_KINDS = listOf(
    "tool-detail-cache-manifest",
    "tool-detail-manifest",
    "tool-detail-page",
    "tool-detail",
)

private val NAMED_BLOB_FILE_NAME = Regex("[A-Za-z0-9_-]{1,128}")

/** AES-GCM implementation with an injected key; JVM tests can use this without Android Keystore. */
class AesGcmSensitiveBlobCodec(
    private val key: SecretKey,
    private val random: SecureRandom = SecureRandom(),
) : DshSensitiveBlobCodec {
    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // Android Keystore deliberately rejects caller-provided IVs for GCM encryption when
        // randomized encryption is required. Let the provider generate the IV, then persist it
        // beside the ciphertext so the same format works for both Keystore and JVM keys.
        cipher.init(Cipher.ENCRYPT_MODE, key, random)
        val iv = cipher.iv
        require(iv.size == GCM_IV_BYTES) { "AES-GCM provider returned an invalid IV" }
        cipher.updateAAD(associatedData)
        return MAGIC + iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        require(ciphertext.size >= MAGIC.size + GCM_IV_BYTES + GCM_TAG_BYTES) { "encrypted DSH blob is invalid" }
        require(ciphertext.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "encrypted DSH blob is invalid" }
        val ivStart = MAGIC.size
        val iv = ciphertext.copyOfRange(ivStart, ivStart + GCM_IV_BYTES)
        val encrypted = ciphertext.copyOfRange(ivStart + GCM_IV_BYTES, ciphertext.size)
        return try {
            Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                updateAAD(associatedData)
            }.doFinal(encrypted)
        } finally {
            iv.fill(0)
            encrypted.fill(0)
        }
    }

    private companion object {
        val MAGIC = "DSH-BLOB-1".toByteArray(Charsets.US_ASCII)
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BYTES = 16
        const val GCM_TAG_BITS = 128
    }
}

/** Android Keystore-backed AES-GCM implementation for production cache data. */
class AndroidDshSensitiveBlobCodec(
    private val context: Context,
    private val alias: String = DEFAULT_KEY_ALIAS,
) : DshSensitiveBlobCodec {
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    private val keyResolver = DshSensitiveKeyResolver(
        existingKey = { keyAlias ->
            (keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry)?.secretKey
        },
        createKey = { createKey() },
    )

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = AesGcmSensitiveBlobCodec(keyResolver.resolveForEncryption(alias)).encrypt(plaintext, associatedData)

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = AesGcmSensitiveBlobCodec(keyResolver.resolveForDecryption(alias)).decrypt(ciphertext, associatedData)

    private fun createKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE).apply {
        init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
    }.generateKey()

    companion object {
        const val DEFAULT_KEY_ALIAS = "dsh_t_remote_session_cache_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}

/**
 * Encrypted file store rooted below noBackupFilesDir. Room stores only references to these files,
 * so user prompts, history and image URIs are not present in the database or device backups.
 */
class DshEncryptedBlobStore(
    private val rootDirectory: File,
    private val codec: DshSensitiveBlobCodec,
    private val inputStreamFactory: (File) -> InputStream = ::FileInputStream,
) {
    private val random = SecureRandom()

    init {
        require(!rootDirectory.exists() || rootDirectory.isDirectory) { "blob root must be a directory" }
    }

    @Synchronized
    fun write(hostId: String, kind: String, plaintext: ByteArray): String {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(kind.isNotBlank()) { "kind must not be blank" }
        val hostPath = encode(hostId)
        val safeKind = kind.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "blob" }
        val directory = File(rootDirectory, "dsh/v1/$hostPath").also { it.mkdirs() }
        check(directory.isDirectory) { "could not create encrypted DSH blob directory" }
        val fileName = "$safeKind-${UUID.randomUUID()}-${random.nextLong().toString(16)}.bin"
        val destination = File(directory, fileName)
        val temporary = File(directory, "$fileName.tmp")
        val encrypted = codec.encrypt(plaintext, hostId.toByteArray(Charsets.UTF_8))
        try {
            FileOutputStream(temporary).use { output ->
                output.write(encrypted)
                output.fd.sync()
            }
            check(temporary.renameTo(destination)) { "could not commit encrypted DSH blob" }
            return "dsh/v1/$hostPath/$fileName"
        } finally {
            encrypted.fill(0)
            if (temporary.exists()) temporary.delete()
        }
    }

    /**
     * Writes a stable named blob for small auxiliary caches such as v3 tool details. The name is
     * supplied by the caller as an already-hashed, filesystem-safe key; unlike [write], repeated
     * writes replace the same encrypted file instead of leaving an unbounded orphan chain.
     *
     */
    @Synchronized
    fun writeNamed(hostId: String, kind: String, name: String, plaintext: ByteArray): String {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(kind.isNotBlank()) { "kind must not be blank" }
        require(name.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "blob name is not filesystem-safe" }
        val hostPath = encode(hostId)
        val safeKind = kind.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "blob" }
        val directory = File(rootDirectory, "dsh/v1/$hostPath").also { it.mkdirs() }
        check(directory.isDirectory) { "could not create encrypted DSH blob directory" }
        val fileName = "$safeKind-$name.bin"
        val destination = File(directory, fileName)
        val temporary = File(directory, "$fileName.tmp")
        val encrypted = codec.encrypt(plaintext, hostId.toByteArray(Charsets.UTF_8))
        try {
            FileOutputStream(temporary).use { output ->
                output.write(encrypted)
                output.fd.sync()
            }
            java.nio.file.Files.move(
                temporary.toPath(),
                destination.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            return namedReference(hostId, kind, name)
        } finally {
            encrypted.fill(0)
            if (temporary.exists()) temporary.delete()
        }
    }

    /** Reads one atomically replaced auxiliary blob without exposing its on-disk reference. */
    @Synchronized
    fun readNamed(hostId: String, kind: String, name: String): ByteArray? = read(hostId, namedReference(hostId, kind, name))

    /** Returns the scoped stable reference used by [writeNamed] and [readNamed]. */
    fun namedReference(hostId: String, kind: String, name: String): String {
        require(hostId.isNotBlank()) { "hostId must not be blank" }
        require(kind.isNotBlank()) { "kind must not be blank" }
        require(name.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "blob name is not filesystem-safe" }
        val hostPath = encode(hostId)
        val safeKind = kind.filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "blob" }
        return "dsh/v1/$hostPath/$safeKind-$name.bin"
    }

    @Synchronized
    fun read(hostId: String, reference: String): ByteArray? {
        val file = resolve(hostId, reference) ?: return null
        val encrypted = try {
            inputStreamFactory(file).use { it.readBytes() }
        } catch (_: java.io.IOException) {
            return null
        }
        return try {
            codec.decrypt(encrypted, hostId.toByteArray(Charsets.UTF_8))
        } catch (_: GeneralSecurityException) {
            // Android Keystore entries can be unavailable temporarily (for example after a
            // device security change). Keep the ciphertext so a later read can recover it.
            null
        } catch (_: IllegalArgumentException) {
            // Invalid magic/length is unreadable cache data, but the caller decides when to
            // reclaim it through the explicit delete/replacement APIs.
            null
        } finally {
            encrypted.fill(0)
        }
    }

    /** Tests a scoped cache reference without reading or decrypting its body. */
    @Synchronized
    fun contains(hostId: String, reference: String): Boolean = resolve(hostId, reference) != null

    /**
     * Returns the physical encrypted byte count after validating the scoped reference boundary.
     * This is quota-only metadata: it neither decrypts nor authenticates the payload. Callers
     * must still use [read], [size], or [readBounded] before treating cached content as readable.
     */
    @Synchronized
    fun physicalSize(hostId: String, reference: String): Long? = resolve(hostId, reference)?.length()

    /**
     * Streams physical metadata for exactly one protected tool-detail named namespace across all
     * hosts. It only visits direct regular .bin files below dsh/v1/encoded-host and neither reads
     * nor decrypts a payload. The callback is invoked one file at a time so a complete quota scan
     * is not truncated or materialized in memory.
     *
     * The known tool-detail kinds overlap textually (tool-detail and tool-detail-page), so each
     * filename is classified by the longest valid kind first. That prevents the controller's four
     * exact scans from double-counting page, manifest, or index files. Symlinks/reparse targets
     * and canonical paths outside the direct host directory are excluded before the callback
     * receives a scoped reference.
     */
    @Synchronized
    fun forEachNamedPhysicalFile(
        kind: String,
        visitor: (hostId: String, reference: String, bytes: Long, lastModified: Long) -> Unit,
    ) {
        require(kind in TOOL_DETAIL_NAMED_KINDS) { "unsupported named blob namespace" }
        val namespace = File(rootDirectory, "dsh/v1")
        val namespacePath = namespace.toPath()
        if (!isDirectDirectory(namespacePath)) return
        val canonicalNamespace = namespace.canonicalFile
        Files.newDirectoryStream(namespacePath).use { hostDirectories ->
            for (hostPath in hostDirectories) {
                if (!isDirectDirectory(hostPath)) continue
                val encodedHostId = hostPath.fileName?.toString() ?: continue
                val hostId = decodeHostDirectory(encodedHostId) ?: continue
                val canonicalHostDirectory = hostPath.toFile().canonicalFile
                if (canonicalHostDirectory.parentFile?.canonicalPath != canonicalNamespace.path) continue
                Files.newDirectoryStream(hostPath).use { candidates ->
                    for (candidatePath in candidates) {
                        if (!isDirectRegularFile(candidatePath)) continue
                        val fileName = candidatePath.fileName?.toString() ?: continue
                        if (toolDetailKindFor(fileName) != kind) continue
                        val canonicalCandidate = candidatePath.toFile().canonicalFile
                        if (
                            canonicalCandidate.parentFile?.canonicalPath != canonicalHostDirectory.path ||
                            canonicalCandidate.name != fileName
                        ) {
                            continue
                        }
                        visitor(
                            hostId,
                            "dsh/v1/$encodedHostId/$fileName",
                            Files.size(candidatePath),
                            Files.getLastModifiedTime(candidatePath, LinkOption.NOFOLLOW_LINKS).toMillis(),
                        )
                    }
                }
            }
        }
    }

    /**
     * Returns the authenticated encrypted on-disk byte count for one scoped reference. A missing
     * or tampered blob is treated exactly like [read]: it is unavailable but remains on disk for
     * a later retry. The decrypted bytes exist only for the AES-GCM verification and are cleared.
     */
    @Synchronized
    fun size(hostId: String, reference: String): Long? {
        val file = resolve(hostId, reference) ?: return null
        val encrypted = try {
            inputStreamFactory(file).use { it.readBytes() }
        } catch (_: java.io.IOException) {
            return null
        }
        val byteCount = encrypted.size.toLong()
        return try {
            val plaintext = codec.decrypt(encrypted, hostId.toByteArray(Charsets.UTF_8))
            plaintext.fill(0)
            byteCount
        } catch (_: GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } finally {
            encrypted.fill(0)
        }
    }

    /**
     * Decrypts only a file whose encrypted length is within [maxEncryptedBytes]. This checks the
     * file before allocating its ciphertext buffer and verifies EOF after the bounded read, so a
     * concurrent growth cannot turn a preparation pass into an unbounded `readBytes()` allocation.
     */
    @Synchronized
    internal fun readBounded(
        hostId: String,
        reference: String,
        maxEncryptedBytes: Long,
    ): DshBoundedBlobRead {
        require(maxEncryptedBytes in 1..Int.MAX_VALUE.toLong()) { "bounded encrypted size is invalid" }
        val file = resolve(hostId, reference) ?: return DshBoundedBlobRead.MissingOrUnreadable
        val expectedLength = file.length()
        if (expectedLength > maxEncryptedBytes) return DshBoundedBlobRead.TooLarge(expectedLength)
        val encrypted = ByteArray(expectedLength.toInt())
        try {
            inputStreamFactory(file).use { input ->
                var offset = 0
                while (offset < encrypted.size) {
                    val count = input.read(encrypted, offset, encrypted.size - offset)
                    if (count <= 0) {
                        return DshBoundedBlobRead.MissingOrUnreadable
                    }
                    offset += count
                }
                // Reading one extra byte detects a file that grew after the pre-allocation check.
                if (input.read() != -1 || file.length() != expectedLength) {
                    return DshBoundedBlobRead.TooLarge(maxOf(file.length(), expectedLength + 1L))
                }
            }
            return try {
                DshBoundedBlobRead.Value(codec.decrypt(encrypted, hostId.toByteArray(Charsets.UTF_8)))
            } catch (_: GeneralSecurityException) {
                DshBoundedBlobRead.MissingOrUnreadable
            } catch (_: IllegalArgumentException) {
                DshBoundedBlobRead.MissingOrUnreadable
            }
        } catch (_: java.io.IOException) {
            return DshBoundedBlobRead.MissingOrUnreadable
        } finally {
            encrypted.fill(0)
        }
    }

    @Synchronized
    fun delete(hostId: String, reference: String) {
        resolve(hostId, reference)?.let { if (it.exists()) it.delete() }
    }

    @Synchronized
    fun deleteHost(hostId: String) {
        val directory = File(rootDirectory, "dsh/v1/${encode(hostId)}")
        if (directory.exists()) directory.deleteRecursively()
    }

    @Synchronized
    fun hasFiles(): Boolean = rootDirectory.walkTopDown().any { it.isFile }

    /**
     * Creates another handle for the same encrypted namespace with its own operation monitor.
     * Callers use this only for a disjoint named-file family, so a large history body cannot hold
     * the small preview's store lock while encryption and filesystem sync are in progress.
     */
    internal fun independentHandle(): DshEncryptedBlobStore = DshEncryptedBlobStore(rootDirectory, codec)

    /** A vanished entry is skipped; an existing but unreadable entry must fail the quota scan. */
    private fun directAttributesOrNull(path: java.nio.file.Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun isDirectDirectory(path: java.nio.file.Path): Boolean = directAttributesOrNull(path)?.let { attributes ->
        !attributes.isSymbolicLink && attributes.isDirectory
    } == true

    private fun isDirectRegularFile(path: java.nio.file.Path): Boolean = directAttributesOrNull(path)?.let { attributes ->
        !attributes.isSymbolicLink && attributes.isRegularFile
    } == true

    private fun decodeHostDirectory(encodedHostId: String): String? = runCatching {
        String(Base64.getUrlDecoder().decode(encodedHostId), Charsets.UTF_8)
            .takeIf { hostId -> hostId.isNotBlank() && encode(hostId) == encodedHostId }
    }.getOrNull()

    private fun toolDetailKindFor(fileName: String): String? = TOOL_DETAIL_NAMED_KINDS.firstOrNull { candidateKind ->
        val prefix = "$candidateKind-"
        fileName.startsWith(prefix) &&
            fileName.endsWith(".bin") &&
            NAMED_BLOB_FILE_NAME.matches(fileName.substring(prefix.length, fileName.length - ".bin".length))
    }

    private fun resolve(hostId: String, reference: String): File? {
        val expectedPrefix = "dsh/v1/${encode(hostId)}/"
        if (!reference.startsWith(expectedPrefix)) return null
        val file = File(rootDirectory, reference).canonicalFile
        val hostRoot = File(rootDirectory, expectedPrefix).canonicalFile
        if (!file.path.startsWith(hostRoot.path + File.separator) || !file.isFile) return null
        return file
    }

    private fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))
}
