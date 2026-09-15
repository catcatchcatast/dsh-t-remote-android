/*
 * DSH T-remote: on-demand v3 tool detail loading.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package com.dsh.t.remote.dsh


import com.dsh.t.remote.data.DshEncryptedBlobStore
import com.dsh.t.remote.model.DshApiResult
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSyncV3DetailChunk
import com.dsh.t.remote.model.HostId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Host/session/detail identity used for both memory state and the encrypted on-disk cache. */
data class DshToolDetailsKey(
    val session: DshSessionRef,
    val ref: DshDetailsRef,
)

sealed interface DshToolDetailsLoadState {
    data object Idle : DshToolDetailsLoadState

    data class Loading(val cachedText: String? = null) : DshToolDetailsLoadState

    data class Ready(
        val text: String,
        val fromCache: Boolean,
        /** UTF-8 offset of the page currently shown by the UI. */
        val offset: Int = 0,
        /** Previously downloaded/fetchable page, if the cursor can move backwards. */
        val previousOffset: Int? = null,
        val hasMore: Boolean = false,
        val nextOffset: Int? = null,
        val totalBytes: Int? = null,
    ) : DshToolDetailsLoadState

    data class Offline(val cachedText: String? = null, val requestedOffset: Int = 0, val previous: Ready? = null) : DshToolDetailsLoadState

    data class Failed(val message: String, val cachedText: String? = null, val requestedOffset: Int = 0, val previous: Ready? = null) : DshToolDetailsLoadState
}

const val DSH_TOOL_DETAILS_CACHE_MAX_BYTES: Long = 128L * 1024L * 1024L

private data class DshToolDetailsCacheEntry(
    val hostId: String,
    val sessionId: String,
    val seq: Long,
    val version: Int,
    val field: String?,
    val historyEpoch: String?,
    val offset: Int?,
    val kind: String,
    val reference: String,
    val bytes: Long,
    val lastAccess: Long,
    val pinned: Boolean,
    val hasMore: Boolean = false,
    val nextOffset: Int? = null,
    val totalBytes: Int? = null,
) {
    fun identity(): String = listOf(hostId, sessionId, seq, version, field.orEmpty(), historyEpoch.orEmpty(), offset ?: -1, kind).joinToString("\u0000")

    fun matches(key: DshToolDetailsKey, requestedOffset: Int? = offset, requestedKind: String = kind): Boolean = hostId == key.session.hostId.value && sessionId == key.session.sessionId && seq == key.ref.seq &&
        version == key.ref.version && field == key.ref.field && historyEpoch == key.ref.historyEpoch && kind == requestedKind &&
        (offset == requestedOffset || (requestedOffset == 0 && offset == null && kind == "tool-detail"))

    fun belongsTo(key: DshToolDetailsKey): Boolean = hostId == key.session.hostId.value && sessionId == key.session.sessionId && seq == key.ref.seq &&
        version == key.ref.version && field == key.ref.field && historyEpoch == key.ref.historyEpoch

    fun toJson(): org.json.JSONObject = org.json.JSONObject()
        .put("hostId", hostId)
        .put("sessionId", sessionId)
        .put("seq", seq)
        .put("version", version)
        .put("field", field ?: org.json.JSONObject.NULL)
        .put("historyEpoch", historyEpoch ?: org.json.JSONObject.NULL)
        .put("offset", offset ?: org.json.JSONObject.NULL)
        .put("kind", kind)
        .put("reference", reference)
        .put("bytes", bytes)
        .put("lastAccess", lastAccess)
        .put("pinned", pinned)
        .put("hasMore", hasMore)
        .put("nextOffset", nextOffset ?: org.json.JSONObject.NULL)
        .put("totalBytes", totalBytes ?: org.json.JSONObject.NULL)

    companion object {
        private val ALLOWED_KINDS = setOf("tool-detail", "tool-detail-page")

        fun fromJson(value: org.json.JSONObject): DshToolDetailsCacheEntry? {
            val hostId = value.optString("hostId").takeIf { it.isNotBlank() } ?: return null
            val sessionId = value.optString("sessionId").takeIf { it.isNotBlank() } ?: return null
            val seq = value.optLong("seq", Long.MIN_VALUE).takeIf { it >= 0L } ?: return null
            val version = value.optInt("version", Int.MIN_VALUE).takeIf { it >= 0 } ?: return null
            val field = value.optString("field").takeIf { it.isNotBlank() }
            val historyEpoch = when {
                !value.has("historyEpoch") || value.isNull("historyEpoch") -> null

                else -> (value.opt("historyEpoch") as? String)
                    ?.takeIf { it.isNotBlank() }
                    ?: return null
            }
            val offset = when (val raw = value.opt("offset")) {
                null, org.json.JSONObject.NULL -> null
                is Number -> raw.toInt().takeIf { raw.toDouble() == it.toDouble() && it >= 0 }
                is String -> raw.toIntOrNull()?.takeIf { it >= 0 }
                else -> return null
            }
            val kind = value.optString("kind").takeIf { it in ALLOWED_KINDS } ?: return null
            if ((kind == "tool-detail-page") != (offset != null)) return null
            val reference = value.optString("reference").takeIf { it.isNotBlank() } ?: return null
            val expectedPrefix = "dsh/v1/${encodeHost(hostId)}/$kind-"
            if (!reference.startsWith(expectedPrefix)) return null
            val bytes = value.optLong("bytes", Long.MIN_VALUE).takeIf { it >= 0L } ?: return null
            val lastAccess = value.optLong("lastAccess", Long.MIN_VALUE).takeIf { it >= 0L } ?: return null
            val nextOffset = value.opt("nextOffset").let { raw ->
                when (raw) {
                    null, org.json.JSONObject.NULL -> null
                    is Number -> raw.toInt().takeIf { raw.toDouble() == it.toDouble() && it >= 0 }
                    is String -> raw.toIntOrNull()?.takeIf { it >= 0 }
                    else -> return null
                }
            }
            val totalBytes = value.opt("totalBytes").let { raw ->
                when (raw) {
                    null, org.json.JSONObject.NULL -> null
                    is Number -> raw.toInt().takeIf { raw.toDouble() == it.toDouble() && it >= 0 }
                    is String -> raw.toIntOrNull()?.takeIf { it >= 0 }
                    else -> return null
                }
            }
            return DshToolDetailsCacheEntry(
                hostId = hostId,
                sessionId = sessionId,
                seq = seq,
                version = version,
                field = field,
                historyEpoch = historyEpoch,
                offset = offset,
                kind = kind,
                reference = reference,
                bytes = bytes,
                lastAccess = lastAccess,
                pinned = value.optBoolean("pinned", false),
                hasMore = value.optBoolean("hasMore", false),
                nextOffset = nextOffset,
                totalBytes = totalBytes,
            )
        }

        private fun encodeHost(value: String): String = java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(value.toByteArray(Charsets.UTF_8))
    }
}

/**
 * A single encrypted, atomically replaced LRU index shared by every host. Body files remain under
 * their own host scope; the reserved index host stores metadata only and is never an eviction target.
 */
private class DshToolDetailsCacheIndex(
    private val blobs: DshEncryptedBlobStore,
) {
    private var initialized = false
    private var entriesCache: MutableList<DshToolDetailsCacheEntry>? = null
    private var nextAccess = 0L

    @Synchronized
    fun prepare() {
        ensureLoaded()
    }

    /** Reconciles persisted sizes/pins; the owning cache enforces the complete byte quota. */
    @Synchronized
    fun reconcile(): List<DshToolDetailsCacheEntry> {
        ensureLoaded()
        return emptyList()
    }

    private fun ensureLoaded() {
        if (initialized) return
        initialized = true
        val entries = readEntriesFromDisk()
        val repaired = entries
            .distinctBy(DshToolDetailsCacheEntry::identity)
            .mapNotNull { entry ->
                // A zero byte count marks an index record that was atomically published before
                // its body. Reconcile it after a process crash. A physical length is sufficient
                // for quota metadata; the real read path still authenticates/decrypts the body.
                val actualBytes = blobs.physicalSize(entry.hostId, entry.reference)
                actualBytes?.let { bytes ->
                    entry.copy(
                        bytes = bytes,
                        // Pins describe the currently displayed page and never survive a new
                        // process/cache instance.
                        pinned = false,
                    )
                }
            }
        nextAccess = repaired.maxOfOrNull { it.lastAccess } ?: 0L
        val retained = repaired.toMutableList()
        entriesCache = retained
        if (retained != entries) writeEntries(retained)
    }

    @Synchronized
    fun record(
        key: DshToolDetailsKey,
        offset: Int?,
        kind: String,
        reference: String,
        bytes: Long,
        pinned: Boolean = false,
        pageHasMore: Boolean? = null,
        pageNextOffset: Int? = null,
        pageTotalBytes: Int? = null,
    ): List<DshToolDetailsCacheEntry> {
        require(kind == "tool-detail" || kind == "tool-detail-page") { "unsupported tool cache kind" }
        require(bytes >= 0L) { "tool cache byte count must be non-negative" }
        prepare()
        val entries = readEntries().toMutableList()
        val identity = DshToolDetailsCacheEntry(
            hostId = key.session.hostId.value,
            sessionId = key.session.sessionId,
            seq = key.ref.seq,
            version = key.ref.version,
            field = key.ref.field,
            historyEpoch = key.ref.historyEpoch,
            offset = offset,
            kind = kind,
            reference = reference,
            bytes = bytes,
            lastAccess = 0L,
            pinned = pinned,
        ).identity()
        val previous = entries.firstOrNull { it.identity() == identity }
        entries.removeAll { it.identity() == identity }
        entries += DshToolDetailsCacheEntry(
            hostId = key.session.hostId.value,
            sessionId = key.session.sessionId,
            seq = key.ref.seq,
            version = key.ref.version,
            field = key.ref.field,
            historyEpoch = key.ref.historyEpoch,
            offset = offset,
            kind = kind,
            reference = reference,
            bytes = bytes,
            lastAccess = nextAccessValue(),
            pinned = pinned || previous?.pinned == true,
            hasMore = pageHasMore ?: previous?.hasMore ?: false,
            nextOffset = if (pageHasMore != null) pageNextOffset else previous?.nextOffset,
            totalBytes = if (pageHasMore != null) pageTotalBytes else previous?.totalBytes,
        )
        writeEntries(entries)
        return emptyList()
    }

    @Synchronized
    fun touch(
        key: DshToolDetailsKey,
        offset: Int?,
        kind: String,
        reference: String,
        bytes: Long,
    ): List<DshToolDetailsCacheEntry> {
        prepare()
        return record(
            key = key,
            offset = offset,
            kind = kind,
            reference = reference,
            bytes = bytes,
        )
    }

    @Synchronized
    fun entries(): List<DshToolDetailsCacheEntry> {
        prepare()
        return readEntries()
    }

    @Synchronized
    fun remove(entry: DshToolDetailsCacheEntry): List<DshToolDetailsCacheEntry> {
        prepare()
        val entries = readEntries()
        val removed = entries.filter { it.identity() == entry.identity() }
        if (removed.isNotEmpty()) writeEntries(entries - removed.toSet())
        return removed
    }

    @Synchronized
    fun indexBytes(): Long? = blobs.physicalSize(INDEX_HOST_ID, indexReference())

    @Synchronized
    fun indexIdentity(): Pair<String, String> = INDEX_HOST_ID to indexReference()

    @Synchronized
    fun find(key: DshToolDetailsKey, offset: Int): DshToolDetailsCacheEntry? {
        prepare()
        return readEntries().firstOrNull { it.matches(key, offset, "tool-detail-page") }
    }

    @Synchronized
    fun contains(key: DshToolDetailsKey, offset: Int?, kind: String): Boolean {
        prepare()
        return readEntries().any { it.matches(key, offset, kind) }
    }

    @Synchronized
    fun pagesFor(key: DshToolDetailsKey): List<DshToolDetailsCacheEntry> {
        prepare()
        return readEntries().asSequence()
            .filter { it.belongsTo(key) && it.kind == "tool-detail-page" && it.offset != null }
            .sortedBy { it.offset }
            .toList()
    }

    @Synchronized
    fun pin(key: DshToolDetailsKey, offset: Int): Boolean {
        prepare()
        val entries = readEntries().toMutableList()
        val index = entries.indexOfFirst { it.matches(key, offset, "tool-detail-page") }
            .takeIf { it >= 0 }
            ?: entries.indexOfFirst { it.matches(key, offset, "tool-detail") }
        if (index < 0) return false
        val current = entries[index]
        if (!current.pinned) {
            entries[index] = current.copy(pinned = true, lastAccess = nextAccessValue())
            writeEntries(entries)
        }
        return true
    }

    @Synchronized
    fun unpin(key: DshToolDetailsKey, offset: Int) {
        prepare()
        val entries = readEntries().toMutableList()
        var changed = false
        entries.indices.forEach { index ->
            val current = entries[index]
            if (current.matches(key, offset) && current.pinned) {
                entries[index] = current.copy(pinned = false)
                changed = true
            }
        }
        if (changed) writeEntries(entries)
    }

    @Synchronized
    fun removeKey(key: DshToolDetailsKey): List<DshToolDetailsCacheEntry> {
        prepare()
        val entries = readEntries()
        val removed = entries.filter { it.belongsTo(key) }
        if (removed.isNotEmpty()) writeEntries(entries - removed.toSet())
        return removed
    }

    @Synchronized
    fun removePage(key: DshToolDetailsKey, offset: Int) {
        prepare()
        val entries = readEntries()
        val retained = entries.filterNot { it.matches(key, offset, "tool-detail-page") }
        if (retained.size != entries.size) writeEntries(retained)
    }

    private fun readEntries(): List<DshToolDetailsCacheEntry> {
        ensureLoaded()
        return entriesCache.orEmpty().toList()
    }

    private fun readEntriesFromDisk(): List<DshToolDetailsCacheEntry> {
        val bytes = blobs.read(INDEX_HOST_ID, indexReference()) ?: return emptyList()
        return try {
            runCatching {
                val root = org.json.JSONObject(bytes.toString(Charsets.UTF_8))
                require(root.optInt("version", -1) == INDEX_VERSION)
                val array = root.optJSONArray("entries") ?: org.json.JSONArray()
                buildList {
                    for (index in 0 until array.length()) {
                        val entry = array.optJSONObject(index) ?: error("tool cache index entry is malformed")
                        add(requireNotNull(DshToolDetailsCacheEntry.fromJson(entry)))
                    }
                }
            }.getOrElse {
                blobs.delete(INDEX_HOST_ID, indexReference())
                emptyList()
            }
        } finally {
            bytes.fill(0)
        }
    }

    private fun writeEntries(entries: List<DshToolDetailsCacheEntry>) {
        entriesCache = entries.toMutableList()
        if (entries.isEmpty()) {
            blobs.delete(INDEX_HOST_ID, indexReference())
            return
        }
        val root = org.json.JSONObject()
            .put("version", INDEX_VERSION)
            .put("entries", org.json.JSONArray().apply { entries.forEach { put(it.toJson()) } })
        blobs.writeNamed(
            hostId = INDEX_HOST_ID,
            kind = INDEX_KIND,
            name = INDEX_NAME,
            plaintext = root.toString().toByteArray(Charsets.UTF_8),
        )
    }

    private fun nextAccessValue(): Long {
        if (nextAccess == Long.MAX_VALUE) nextAccess = 0L
        nextAccess += 1L
        return nextAccess
    }

    private fun indexReference(): String = "dsh/v1/${encodeHost(INDEX_HOST_ID)}/$INDEX_KIND-$INDEX_NAME.bin"

    private fun encodeHost(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private companion object {
        const val INDEX_HOST_ID = "__dsh_tool_details_lru__"
        const val INDEX_KIND = "tool-detail-cache-manifest"
        const val INDEX_NAME = "lru"
        const val INDEX_VERSION = 1
    }
}

private data class DshUnknownToolPhysicalFile(
    val hostId: String,
    val reference: String,
    val bytes: Long,
    val lastModified: Long,
)

private val TOOL_DETAIL_PHYSICAL_KINDS = listOf(
    "tool-detail",
    "tool-detail-page",
    "tool-detail-manifest",
    "tool-detail-cache-manifest",
)

/**
 * AES-GCM-backed detail cache. The encrypted blob store enforces the host directory boundary;
 * this cache adds session/sequence/version/field/offset to the stable key so two hosts cannot
 * collide, and applies one bounded LRU across all tool detail pages.
 *
 */
class DshToolDetailsCache(
    private val blobs: DshEncryptedBlobStore,
    val maxBytes: Long = DSH_TOOL_DETAILS_CACHE_MAX_BYTES,
) {
    init {
        require(maxBytes >= 0L) { "tool detail cache budget must be non-negative" }
    }

    private val lru = DshToolDetailsCacheIndex(blobs)
    private val measuredStoredBytes = mutableMapOf<Pair<String, String>, Long>()
    private var oldestUnknownFile: DshUnknownToolPhysicalFile? = null
    private var unindexedPhysicalBytes = 0L
    private var quotaInitialized = false

    /** Backward-compatible full-body read used by tests/legacy callers, not the UI controller. */
    @Synchronized
    fun read(key: DshToolDetailsKey): String? {
        ensureIndex()
        return readAllText(key)
    }

    @Synchronized
    fun write(key: DshToolDetailsKey, text: String, pinned: Boolean = false) {
        ensureIndex()
        val bytes = text.toByteArray(Charsets.UTF_8)
        val reference = reference(key)
        try {
            // Publish an index record before the body. A zero byte count is a crash-recovery
            // marker; the next prepare() obtains the actual encrypted file size.
            cleanupEvicted(
                lru.record(
                    key = key,
                    offset = null,
                    kind = "tool-detail",
                    reference = reference,
                    bytes = 0L,
                    pinned = pinned,
                ),
            )
            blobs.writeNamed(
                hostId = key.session.hostId.value,
                kind = "tool-detail",
                name = stableName(key),
                plaintext = bytes,
            )
            val storedBytes = blobs.physicalSize(key.session.hostId.value, reference)
            if (storedBytes == null) {
                cleanupEvicted(lru.removeKey(key))
                blobs.delete(key.session.hostId.value, reference)
                return
            }
            cleanupEvicted(
                lru.record(
                    key = key,
                    offset = null,
                    kind = "tool-detail",
                    reference = reference,
                    bytes = storedBytes,
                    pinned = pinned,
                ),
            )
            if (!enforceQuota()) {
                val candidate = lru.entries().firstOrNull { it.matches(key, null, "tool-detail") }
                cleanupEvicted(if (candidate == null) emptyList() else lru.remove(candidate))
                blobs.delete(key.session.hostId.value, reference)
                return
            }
            if (!lru.contains(key, null, "tool-detail")) {
                blobs.delete(key.session.hostId.value, reference)
            }
        } finally {
            bytes.fill(0)
        }
    }

    /** Stores one bounded response page; page bodies and the cursor manifest are encrypted. */
    @Synchronized
    fun writePage(key: DshToolDetailsKey, page: DshSessionSyncV3DetailChunk, pinned: Boolean = false) {
        ensureIndex()
        require(page.offset >= 0) { "detail page offset must be non-negative" }
        val bytes = page.text.toByteArray(Charsets.UTF_8)
        val reference = pageReference(key, page.offset)
        try {
            // Keep the index ahead of the body so a crash between the two writes leaves a
            // reconciliable zero-sized record instead of an untracked page.
            cleanupEvicted(
                lru.record(
                    key = key,
                    offset = page.offset,
                    kind = "tool-detail-page",
                    reference = reference,
                    bytes = 0L,
                    pinned = pinned,
                    pageHasMore = page.hasMore,
                    pageNextOffset = page.nextOffset,
                    pageTotalBytes = page.totalBytes,
                ),
            )
            blobs.writeNamed(
                hostId = key.session.hostId.value,
                kind = "tool-detail-page",
                name = stableName(key, page.offset),
                plaintext = bytes,
            )
            val storedBytes = blobs.physicalSize(key.session.hostId.value, reference)
            if (storedBytes == null) {
                lru.removePage(key, page.offset)
                removePageFromManifest(key, page.offset)
                blobs.delete(key.session.hostId.value, reference)
                return
            }
            cleanupEvicted(
                lru.record(
                    key = key,
                    offset = page.offset,
                    kind = "tool-detail-page",
                    reference = reference,
                    bytes = storedBytes,
                    pinned = pinned,
                    pageHasMore = page.hasMore,
                    pageNextOffset = page.nextOffset,
                    pageTotalBytes = page.totalBytes,
                ),
            )
            if (lru.find(key, page.offset) == null) {
                blobs.delete(key.session.hostId.value, reference)
                removePageFromManifest(key, page.offset)
                return
            }
            val manifest = readManifest(key)
            val pages = manifest?.pages.orEmpty()
                .filterNot { it.offset == page.offset }
                .plus(
                    DshToolDetailsPageMeta(
                        offset = page.offset,
                        hasMore = page.hasMore,
                        nextOffset = page.nextOffset,
                        totalBytes = page.totalBytes,
                    ),
                )
                .sortedBy { it.offset }
            writeManifest(
                key,
                DshToolDetailsManifest(
                    pages = pages,
                ),
            )
            if (!enforceQuota()) {
                val candidate = lru.find(key, page.offset)
                cleanupEvicted(if (candidate == null) emptyList() else lru.remove(candidate))
                blobs.delete(key.session.hostId.value, reference)
                removePageFromManifest(key, page.offset)
                return
            }
        } finally {
            bytes.fill(0)
        }
    }

    /** Returns one cached page without materializing every downloaded page. */
    @Synchronized
    fun readPage(key: DshToolDetailsKey, offset: Int): DshToolDetailsCachedBody? {
        ensureIndex()
        require(offset >= 0) { "detail offset must be non-negative" }
        val manifest = readManifest(key)
        if (manifest == null) {
            val indexedPages = lru.pagesFor(key)
            val indexed = indexedPages.firstOrNull { it.offset == offset }
            if (indexed != null) {
                val pageBytes = blobs.read(key.session.hostId.value, indexed.reference)
                if (pageBytes == null) {
                    lru.removePage(key, offset)
                    return null
                }
                val storedBytes = blobs.physicalSize(key.session.hostId.value, indexed.reference)
                if (storedBytes == null) {
                    lru.removePage(key, offset)
                    return null
                }
                val pageManifest = DshToolDetailsManifest(indexedPages.map { it.toPageMeta() })
                writeManifest(key, pageManifest)
                val text = pageBytes.toString(Charsets.UTF_8)
                cleanupEvicted(
                    lru.touch(
                        key = key,
                        offset = offset,
                        kind = "tool-detail-page",
                        reference = indexed.reference,
                        bytes = storedBytes,
                    ),
                )
                enforceQuota()
                val previousOffset = indexedPages
                    .mapNotNull(DshToolDetailsCacheEntry::offset)
                    .filter { it < offset }
                    .maxOrNull()
                return DshToolDetailsCachedBody(
                    text = text,
                    hasMore = indexed.hasMore,
                    nextOffset = indexed.nextOffset,
                    totalBytes = indexed.totalBytes,
                    offset = offset,
                    previousOffset = previousOffset,
                )
            }
            if (offset != 0) return null
            val legacyReference = reference(key)
            val legacy = blobs.read(key.session.hostId.value, legacyReference)
                ?.toString(Charsets.UTF_8)
                ?: run {
                    return null
                }
            val storedBytes = blobs.physicalSize(key.session.hostId.value, legacyReference)
                ?: run {
                    lru.removeKey(key)
                    return null
                }
            cleanupEvicted(
                lru.touch(
                    key = key,
                    offset = null,
                    kind = "tool-detail",
                    reference = legacyReference,
                    bytes = storedBytes,
                ),
            )
            enforceQuota()
            return DshToolDetailsCachedBody(
                text = legacy,
                hasMore = false,
                nextOffset = null,
                totalBytes = legacy.toByteArray(Charsets.UTF_8).size,
                offset = 0,
                previousOffset = null,
            )
        }
        val page = manifest.pages.firstOrNull { it.offset == offset } ?: run {
            val indexedPages = lru.pagesFor(key)
            if (indexedPages.none { it.offset == offset }) return null
            writeManifest(key, DshToolDetailsManifest(indexedPages.map { it.toPageMeta() }))
            return readPage(key, offset)
        }
        val pageReference = pageReference(key, offset)
        val textBytes = blobs.read(key.session.hostId.value, pageReference)
        if (textBytes == null) {
            lru.removePage(key, offset)
            removePageFromManifest(key, offset)
            return null
        }
        val storedBytes = blobs.physicalSize(key.session.hostId.value, pageReference)
        if (storedBytes == null) {
            lru.removePage(key, offset)
            removePageFromManifest(key, offset)
            return null
        }
        val text = textBytes.toString(Charsets.UTF_8)
        cleanupEvicted(
            lru.touch(
                key = key,
                offset = offset,
                kind = "tool-detail-page",
                reference = pageReference,
                bytes = storedBytes,
            ),
        )
        enforceQuota()
        val previousOffset = manifest.pages
            .asSequence()
            .map { it.offset }
            .filter { it < offset }
            .maxOrNull()
        return DshToolDetailsCachedBody(
            text = text,
            hasMore = page.hasMore,
            nextOffset = page.nextOffset,
            totalBytes = page.totalBytes,
            offset = offset,
            previousOffset = previousOffset,
        )
    }

    /** The controller's initial cache hit is page zero, not a full-body merge. */
    @Synchronized
    fun readSnapshot(key: DshToolDetailsKey): DshToolDetailsCachedBody? = readPage(key, 0)

    /** Preserves the old compatibility read by joining every currently available cached fragment. */
    @Synchronized
    private fun readAllText(key: DshToolDetailsKey): String? {
        val manifest = readManifest(key)
        if (manifest == null) {
            val reference = reference(key)
            val text = blobs.read(key.session.hostId.value, reference)?.toString(Charsets.UTF_8)
            if (text == null) cleanupEvicted(lru.removeKey(key))
            if (text != null) {
                val storedBytes = blobs.physicalSize(key.session.hostId.value, reference)
                if (storedBytes == null) {
                    cleanupEvicted(lru.removeKey(key))
                    return null
                }
                cleanupEvicted(
                    lru.touch(
                        key = key,
                        offset = null,
                        kind = "tool-detail",
                        reference = reference,
                        bytes = storedBytes,
                    ),
                )
                enforceQuota()
            }
            return text
        }
        val pages = mutableListOf<String>()
        for (page in manifest.pages) {
            val reference = pageReference(key, page.offset)
            val bytes = blobs.read(key.session.hostId.value, reference)
            if (bytes == null) {
                lru.removePage(key, page.offset)
                removePageFromManifest(key, page.offset)
                continue
            }
            val storedBytes = blobs.physicalSize(key.session.hostId.value, reference)
            if (storedBytes == null) {
                lru.removePage(key, page.offset)
                removePageFromManifest(key, page.offset)
                bytes.fill(0)
                continue
            }
            cleanupEvicted(
                lru.touch(
                    key = key,
                    offset = page.offset,
                    kind = "tool-detail-page",
                    reference = reference,
                    bytes = storedBytes,
                ),
            )
            enforceQuota()
            pages += bytes.toString(Charsets.UTF_8)
            bytes.fill(0)
        }
        if (pages.isEmpty() && manifest.pages.isNotEmpty()) return null
        return pages.joinToString("")
    }

    @Synchronized
    fun invalidate(key: DshToolDetailsKey) {
        ensureIndex()
        val indexed = lru.removeKey(key)
        val manifestPages = readManifest(key)?.pages.orEmpty()
        (manifestPages.map { pageReference(key, it.offset) } + indexed.map(DshToolDetailsCacheEntry::reference))
            .distinct()
            .forEach { reference ->
                blobs.delete(key.session.hostId.value, reference)
            }
        blobs.delete(key.session.hostId.value, manifestReference(key))
        blobs.delete(key.session.hostId.value, reference(key))
    }

    @Synchronized
    fun pin(key: DshToolDetailsKey, offset: Int) {
        ensureIndex()
        if (lru.pin(key, offset)) enforceQuota()
    }

    @Synchronized
    fun unpin(key: DshToolDetailsKey, offset: Int) {
        ensureIndex()
        lru.unpin(key, offset)
        enforceQuota()
    }

    private fun ensureIndex() {
        if (!quotaInitialized) {
            cleanupEvicted(lru.reconcile())
            enforceQuota()
            quotaInitialized = true
        } else {
            lru.prepare()
        }
    }

    /**
     * Enforces one quota over payload files and both encrypted metadata layers. A quota pass takes
     * one physical-size snapshot, removes the oldest unpinned entries in that snapshot, then
     * verifies once. If every entry is pinned, the caller must reject the new entry; displayed
     * pages are never selected as a fallback victim.
     */
    private fun enforceQuota(): Boolean {
        var entries = lru.entries()
        var total = totalStoredBytes(entries)
        var currentIndexBytes = lru.indexBytes() ?: 0L
        while (total > maxBytes) {
            val victims = entries.asSequence()
                .filterNot(DshToolDetailsCacheEntry::pinned)
                .sortedWith(compareBy<DshToolDetailsCacheEntry> { it.lastAccess }.thenBy { it.reference })
                .toList()
            if (victims.isEmpty()) {
                val orphan = oldestUnknownFile
                if (orphan == null || unindexedPhysicalBytes <= 0L) return false
                val before = total
                blobs.delete(orphan.hostId, orphan.reference)
                entries = lru.entries()
                total = totalStoredBytes(entries)
                val stillPresent = oldestUnknownFile?.let {
                    it.hostId == orphan.hostId && it.reference == orphan.reference
                } == true
                if (stillPresent && total >= before) return false
                currentIndexBytes = lru.indexBytes() ?: 0L
                continue
            }

            var removedAny = false
            for (victim in victims) {
                if (total <= maxBytes) break
                val manifestQuotaReference = if (victim.kind == "tool-detail-page" && victim.offset != null) {
                    manifestReference(keyFor(victim))
                } else {
                    null
                }
                val previousManifestBytes = manifestQuotaReference?.let { reference ->
                    measuredStoredBytes[victim.hostId to reference] ?: 0L
                } ?: 0L
                val previousIndexBytes = currentIndexBytes
                val removed = lru.remove(victim)
                if (removed.isEmpty()) continue
                removedAny = true
                cleanupEvicted(removed)
                var released = 0L
                removed.forEach { entry ->
                    released = saturatedAdd(
                        released,
                        measuredStoredBytes[entry.hostId to entry.reference] ?: entry.bytes,
                    )
                }
                currentIndexBytes = lru.indexBytes() ?: 0L
                val currentManifestBytes = manifestQuotaReference?.let { reference ->
                    blobs.physicalSize(victim.hostId, reference) ?: 0L
                } ?: 0L
                manifestQuotaReference?.let { reference ->
                    measuredStoredBytes[victim.hostId to reference] = currentManifestBytes
                }
                // Account for the metadata files changed by this removal as well as the payload.
                // This keeps the victim batch minimal without rescanning every payload after each
                // LRU mutation.
                total = subtractAtMost(total, released)
                total = subtractAtMost(total, previousIndexBytes)
                total = subtractAtMost(total, previousManifestBytes)
                total = saturatedAdd(total, currentIndexBytes)
                total = saturatedAdd(total, currentManifestBytes)
            }
            if (!removedAny) return false
            entries = lru.entries()
            total = totalStoredBytes(entries)
            currentIndexBytes = lru.indexBytes() ?: 0L
        }
        return true
    }

    private fun totalStoredBytes(entries: List<DshToolDetailsCacheEntry>): Long {
        var total = 0L
        measuredStoredBytes.clear()
        oldestUnknownFile = null
        unindexedPhysicalBytes = 0L
        val knownReferences = HashSet<Pair<String, String>>()
        entries.forEach { entry ->
            knownReferences += entry.hostId to entry.reference
        }
        val keys = entries
            .map { entry ->
                DshToolDetailsKey(
                    session = DshSessionRef(HostId(entry.hostId), entry.sessionId),
                    ref = DshDetailsRef(entry.seq, entry.version, entry.field, entry.historyEpoch),
                )
            }
            .distinct()
        keys.forEach { key ->
            val hostId = key.session.hostId.value
            val reference = manifestReference(key)
            knownReferences += hostId to reference
        }
        knownReferences += lru.indexIdentity()
        TOOL_DETAIL_PHYSICAL_KINDS.forEach { kind ->
            blobs.forEachNamedPhysicalFile(kind) { hostId, reference, bytes, lastModified ->
                val physicalBytes = bytes.coerceAtLeast(0L)
                total = saturatedAdd(total, physicalBytes)
                val identity = hostId to reference
                if (identity in knownReferences) {
                    measuredStoredBytes[identity] = physicalBytes
                } else {
                    unindexedPhysicalBytes = saturatedAdd(unindexedPhysicalBytes, physicalBytes)
                    val candidate = DshUnknownToolPhysicalFile(hostId, reference, physicalBytes, lastModified)
                    val current = oldestUnknownFile
                    if (current == null || compareUnknownFiles(candidate, current) < 0) {
                        oldestUnknownFile = candidate
                    }
                }
            }
        }
        return total
    }

    private fun compareUnknownFiles(
        left: DshUnknownToolPhysicalFile,
        right: DshUnknownToolPhysicalFile,
    ): Int {
        val modified = left.lastModified.compareTo(right.lastModified)
        if (modified != 0) return modified
        val host = left.hostId.compareTo(right.hostId)
        if (host != 0) return host
        return left.reference.compareTo(right.reference)
    }

    private fun saturatedAdd(left: Long, right: Long): Long = if (right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right

    private fun subtractAtMost(value: Long, amount: Long): Long = if (amount >= value) 0L else value - amount

    private fun keyFor(entry: DshToolDetailsCacheEntry): DshToolDetailsKey = DshToolDetailsKey(
        session = DshSessionRef(HostId(entry.hostId), entry.sessionId),
        ref = DshDetailsRef(entry.seq, entry.version, entry.field, entry.historyEpoch),
    )

    private fun cleanupEvicted(evicted: List<DshToolDetailsCacheEntry>) {
        evicted.forEach { entry ->
            if (entry.kind == "tool-detail-page" && entry.offset != null) {
                removePageFromManifest(
                    DshToolDetailsKey(
                        session = DshSessionRef(com.dsh.t.remote.model.HostId(entry.hostId), entry.sessionId),
                        ref = DshDetailsRef(entry.seq, entry.version, entry.field, entry.historyEpoch),
                    ),
                    entry.offset,
                )
            }
            blobs.delete(entry.hostId, entry.reference)
        }
    }

    private fun removePageFromManifest(key: DshToolDetailsKey, offset: Int) {
        val manifest = readManifest(key) ?: return
        val retained = manifest.pages.filterNot { it.offset == offset }
        if (retained.isEmpty()) {
            blobs.delete(key.session.hostId.value, manifestReference(key))
        } else if (retained.size != manifest.pages.size) {
            writeManifest(key, DshToolDetailsManifest(retained))
        }
    }

    private fun DshToolDetailsCacheEntry.toPageMeta(): DshToolDetailsPageMeta = DshToolDetailsPageMeta(
        offset = checkNotNull(offset),
        hasMore = hasMore,
        nextOffset = nextOffset,
        totalBytes = totalBytes,
    )

    private fun reference(key: DshToolDetailsKey): String = "dsh/v1/${encodeHost(key.session.hostId.value)}/tool-detail-${stableName(key)}.bin"

    private fun pageReference(key: DshToolDetailsKey, offset: Int): String = "dsh/v1/${encodeHost(key.session.hostId.value)}/tool-detail-page-${stableName(key, offset)}.bin"

    private fun manifestReference(key: DshToolDetailsKey): String = "dsh/v1/${encodeHost(key.session.hostId.value)}/tool-detail-manifest-${stableName(key)}.bin"

    private fun readManifest(key: DshToolDetailsKey): DshToolDetailsManifest? = blobs.read(key.session.hostId.value, manifestReference(key))?.let { bytes ->
        runCatching { DshToolDetailsManifest.fromJson(bytes.toString(Charsets.UTF_8)) }
            .onFailure {
                blobs.delete(key.session.hostId.value, manifestReference(key))
            }
            .getOrNull()
    }

    private fun writeManifest(key: DshToolDetailsKey, manifest: DshToolDetailsManifest) {
        blobs.writeNamed(
            hostId = key.session.hostId.value,
            kind = "tool-detail-manifest",
            name = stableName(key),
            plaintext = manifest.toJson().toByteArray(Charsets.UTF_8),
        )
    }

    private fun stableName(key: DshToolDetailsKey, offset: Int? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val material = buildString {
            append(key.session.hostId.value).append('\u0000')
            append(key.session.sessionId).append('\u0000')
            append(key.ref.seq).append('\u0000')
            append(key.ref.version).append('\u0000')
            append(key.ref.field.orEmpty())
            key.ref.historyEpoch?.let { append('\u0000').append(it) }
            offset?.let { append(it) }
        }
        return digest.digest(material.toByteArray(Charsets.UTF_8)).toHex()
    }

    private fun encodeHost(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun ByteArray.toHex(): String = joinToString("") { byte -> "%02x".format(byte) }
}

data class DshToolDetailsCachedBody(
    val text: String,
    val hasMore: Boolean,
    val nextOffset: Int?,
    val totalBytes: Int?,
    val offset: Int = 0,
    val previousOffset: Int? = null,
)

private data class DshToolDetailsPageMeta(
    val offset: Int,
    val hasMore: Boolean,
    val nextOffset: Int?,
    val totalBytes: Int?,
)

private data class DshToolDetailsManifest(
    val pages: List<DshToolDetailsPageMeta>,
) {
    fun toJson(): String = org.json.JSONObject()
        .put(
            "pages",
            org.json.JSONArray().apply {
                pages.forEach { page ->
                    put(
                        org.json.JSONObject()
                            .put("offset", page.offset)
                            .put("hasMore", page.hasMore)
                            .apply { page.nextOffset?.let { put("nextOffset", it) } }
                            .apply { page.totalBytes?.let { put("totalBytes", it) } },
                    )
                }
            },
        )
        .toString()

    companion object {
        fun fromJson(value: String): DshToolDetailsManifest {
            val root = org.json.JSONObject(value)
            val pagesArray = root.optJSONArray("pages")
            if (pagesArray != null) {
                val pages = buildList {
                    for (index in 0 until pagesArray.length()) {
                        val page = pagesArray.optJSONObject(index) ?: continue
                        val offset = page.optInt("offset", -1).takeIf { it >= 0 } ?: continue
                        add(
                            DshToolDetailsPageMeta(
                                offset = offset,
                                hasMore = page.optBoolean("hasMore", false),
                                nextOffset = page.optInt("nextOffset", Int.MIN_VALUE)
                                    .takeIf { it != Int.MIN_VALUE },
                                totalBytes = page.optInt("totalBytes", Int.MIN_VALUE)
                                    .takeIf { it != Int.MIN_VALUE },
                            ),
                        )
                    }
                }
                return DshToolDetailsManifest(pages.sortedBy { it.offset })
            }
            // Read manifests written by the first implementation, which stored offsets plus
            // one global cursor. Infer page metadata conservatively for already downloaded pages.
            val offsetsArray = root.optJSONArray("offsets") ?: org.json.JSONArray()
            val offsets = buildList {
                for (index in 0 until offsetsArray.length()) {
                    offsetsArray.optInt(index, -1).takeIf { it >= 0 }?.let(::add)
                }
            }.distinct().sorted()
            val globalHasMore = root.optBoolean("hasMore", false)
            val globalNext = root.optInt("nextOffset", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
            val totalBytes = root.optInt("totalBytes", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
            return DshToolDetailsManifest(
                offsets.mapIndexed { index, offset ->
                    val next = offsets.getOrNull(index + 1) ?: globalNext
                    DshToolDetailsPageMeta(
                        offset = offset,
                        hasMore = next != null && (index < offsets.lastIndex || globalHasMore),
                        nextOffset = next,
                        totalBytes = totalBytes,
                    )
                },
            )
        }
    }
}

/**
 * Fetches one bounded v3 detail page per explicit UI action and persists encrypted segments. It
 * has no cursor or synchronization authority of its own; callers pass only detail refs from
 * applied native events.
 */
class DshToolDetailsController(
    private val loadPage: suspend (DshSessionRef, DshDetailsRef, Int, Int) -> DshApiResult<DshSessionSyncV3DetailChunk>,
    private val cache: DshToolDetailsCache,
    private val ioDispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
    private val unpinDispatcher: CoroutineDispatcher = ioDispatcher,
) : Closeable {
    constructor(
        api: DshMobileApi,
        cache: DshToolDetailsCache,
        ioDispatcher: CoroutineDispatcher,
        scope: CoroutineScope,
        unpinDispatcher: CoroutineDispatcher = ioDispatcher,
    ) : this(api::sessionSyncV3Details, cache, ioDispatcher, scope, unpinDispatcher)

    private val jobs = ConcurrentHashMap<DshToolDetailsKey, Job>()
    private val generations = ConcurrentHashMap<DshToolDetailsKey, Long>()
    private val pinnedOffsets = ConcurrentHashMap<DshToolDetailsKey, Int>()
    private val pinLock = Any()
    private val pinRevisions = mutableMapOf<DshToolDetailsKey, Long>()
    private val nextGeneration = AtomicLong(0L)
    private val nextPinRevision = AtomicLong(0L)
    private val _states = MutableStateFlow<Map<DshToolDetailsKey, DshToolDetailsLoadState>>(emptyMap())
    val states: StateFlow<Map<DshToolDetailsKey, DshToolDetailsLoadState>> = _states.asStateFlow()

    /** Starts (or restarts) one detail load; the returned Job is safe for a UI lifecycle owner. */
    fun load(key: DshToolDetailsKey): Job = start(key, current = null, targetOffset = 0)

    fun retry(key: DshToolDetailsKey): Job = when (val failed = _states.value[key]) {
        is DshToolDetailsLoadState.Failed -> start(key, failed.previous, failed.requestedOffset)
        is DshToolDetailsLoadState.Offline -> start(key, failed.previous, failed.requestedOffset)
        else -> load(key)
    }

    /** Loads exactly one subsequent bounded page; callers invoke this from an explicit expand action. */
    fun loadMore(key: DshToolDetailsKey): Job? {
        val current = _states.value[key] as? DshToolDetailsLoadState.Ready ?: return null
        if (!current.hasMore || current.nextOffset == null) return null
        return start(key, current = current, targetOffset = current.nextOffset)
    }

    /** Shows one previously downloaded/fetchable page without growing the in-memory body. */
    fun loadPrevious(key: DshToolDetailsKey): Job? {
        val current = _states.value[key] as? DshToolDetailsLoadState.Ready ?: return null
        val previous = current.previousOffset ?: return null
        return start(key, current = current, targetOffset = previous)
    }

    private fun start(
        key: DshToolDetailsKey,
        current: DshToolDetailsLoadState.Ready?,
        targetOffset: Int,
    ): Job {
        if (key !in _states.value && _states.value.size >= MAX_DETAIL_STATES) {
            _states.value.keys.firstOrNull()?.let(::release)
        }
        val generation = nextGeneration.incrementAndGet()
        val previousJob = synchronized(pinLock) {
            generations[key] = generation
            jobs.remove(key)
        }
        previousJob?.cancel()
        setState(key, generation, DshToolDetailsLoadState.Loading(current?.text))
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var cached: DshToolDetailsCachedBody? = null
            var wroteTarget = false
            try {
                cached = withContext(ioDispatcher) { cache.readPage(key, targetOffset) }
                if (cached != null) {
                    showReady(key, generation, cached.toReady(fromCache = true))
                    return@launch
                }
                setState(key, generation, DshToolDetailsLoadState.Loading(current?.text))
                val page = fetchPage(key, targetOffset)
                withContext(ioDispatcher) {
                    // A page becomes pinned only when its Ready state is accepted. If this
                    // generation is superseded between the disk write and showReady(), the
                    // unpinned page can be evicted without leaving a stale lifecycle pin.
                    cache.writePage(key, page)
                    wroteTarget = true
                }
                showReady(key, generation, page.toReady(fromCache = false, previousOffset = current?.offset))
            } catch (cancelled: CancellationException) {
                if (generations[key] == generation) {
                    val restore = current ?: cached?.toReady(fromCache = true)
                    if (restore != null) {
                        restoreVisiblePage(key, generation, restore.offset, wroteTarget, targetOffset)
                        setState(key, generation, restore)
                    } else {
                        if (wroteTarget) {
                            dispatchUnpin(beginUnpin(key, targetOffset))
                        }
                        setState(key, generation, DshToolDetailsLoadState.Idle)
                    }
                } else if (wroteTarget && pinnedOffsets[key] != targetOffset) {
                    // A newer generation owns the visible page; clean up only a stale page pin.
                    dispatchUnpin(beginUnpin(key, targetOffset))
                }
                throw cancelled
            } catch (error: Exception) {
                val offline = isOffline(error)
                setState(
                    key,
                    generation,
                    if (offline) {
                        DshToolDetailsLoadState.Offline(cached?.text ?: current?.text, targetOffset, current)
                    } else {
                        DshToolDetailsLoadState.Failed(error.message ?: "detail unavailable", cached?.text ?: current?.text, targetOffset, current)
                    },
                )
            } finally {
                val currentJob = currentCoroutineContext()[Job]
                if (generations[key] == generation) {
                    generations.remove(key, generation)
                    if (currentJob != null) jobs.remove(key, currentJob)
                }
            }
        }
        synchronized(pinLock) {
            if (generations[key] == generation) {
                jobs[key] = job
            } else {
                job.cancel()
            }
        }
        job.start()
        return job
    }

    private fun setState(key: DshToolDetailsKey, generation: Long, state: DshToolDetailsLoadState) {
        _states.update { current ->
            if (generations[key] == generation) current + (key to state) else current
        }
    }

    private suspend fun showReady(
        key: DshToolDetailsKey,
        generation: Long,
        ready: DshToolDetailsLoadState.Ready,
    ) {
        currentCoroutineContext().ensureActive()
        if (generations[key] != generation) return
        var accepted = false
        withContext(ioDispatcher) {
            synchronized(pinLock) {
                if (generations[key] == generation) {
                    val revision = nextPinRevision.incrementAndGet()
                    pinRevisions[key] = revision
                    val previous = pinnedOffsets[key]
                    // Pin the replacement before releasing the old page. This keeps at least one
                    // visible page protected if a cache read/write yields between the two calls.
                    cache.pin(key, ready.offset)
                    if (previous != null && previous != ready.offset) cache.unpin(key, previous)
                    pinnedOffsets[key] = ready.offset
                    accepted = true
                }
            }
        }
        if (!accepted) return
        setState(key, generation, ready)
    }

    private suspend fun restoreVisiblePage(
        key: DshToolDetailsKey,
        generation: Long,
        offset: Int,
        wroteTarget: Boolean,
        targetOffset: Int,
    ) {
        withContext(NonCancellable + ioDispatcher) {
            synchronized(pinLock) {
                if (generations[key] == generation) {
                    val revision = nextPinRevision.incrementAndGet()
                    pinRevisions[key] = revision
                    val previous = pinnedOffsets[key]
                    cache.pin(key, offset)
                    if (wroteTarget && targetOffset != offset) cache.unpin(key, targetOffset)
                    if (previous != null && previous != offset) cache.unpin(key, previous)
                    pinnedOffsets[key] = offset
                }
            }
        }
    }

    private data class PendingUnpin(
        val key: DshToolDetailsKey,
        val offset: Int,
        val revision: Long,
    )

    /** Invalidates older async releases before handing the disk operation to the IO dispatcher. */
    private fun beginUnpin(key: DshToolDetailsKey, offset: Int): PendingUnpin? = synchronized(pinLock) {
        val current = pinnedOffsets[key]
        if (current != null && current != offset) return@synchronized null
        val revision = nextPinRevision.incrementAndGet()
        pinRevisions[key] = revision
        if (pinnedOffsets[key] == offset) pinnedOffsets.remove(key)
        PendingUnpin(key, offset, revision)
    }

    private fun beginUnpinCurrent(key: DshToolDetailsKey): PendingUnpin? = synchronized(pinLock) {
        val offset = pinnedOffsets.remove(key) ?: return@synchronized null
        val revision = nextPinRevision.incrementAndGet()
        pinRevisions[key] = revision
        PendingUnpin(key, offset, revision)
    }

    private fun dispatchUnpin(pending: PendingUnpin?) {
        if (pending == null) return
        scope.launch(unpinDispatcher) {
            synchronized(pinLock) {
                // A newer Ready state or release owns this key. Its pin decision must win over a
                // delayed cancellation/leave callback from an older generation.
                if (pinRevisions[pending.key] == pending.revision && pinnedOffsets[pending.key] == null) {
                    cache.unpin(pending.key, pending.offset)
                    if (pinRevisions[pending.key] == pending.revision) pinRevisions.remove(pending.key)
                }
            }
        }
    }

    private suspend fun fetchPage(key: DshToolDetailsKey, offset: Int): DshSessionSyncV3DetailChunk {
        currentCoroutineContext().ensureActive()
        val result = loadPage(key.session, key.ref, offset, MAX_DETAIL_CHUNK_BYTES)
        val chunk = when (result) {
            is DshApiResult.Success -> result.value

            is DshApiResult.Failure -> {
                throw DshToolDetailsException(result.error)
            }
        }
        require(chunk.sessionId == key.session.sessionId) { "detail response session mismatch" }
        require(chunk.ref == key.ref) { "detail response reference mismatch" }
        require(chunk.offset == offset) { "detail response offset mismatch" }
        if (chunk.hasMore) {
            val next = chunk.nextOffset ?: (offset + chunk.text.toByteArray(Charsets.UTF_8).size)
            require(next > offset) { "detail response did not advance" }
        }
        return chunk
    }

    fun cancel(key: DshToolDetailsKey) {
        val job = synchronized(pinLock) { jobs.remove(key) }
        job?.cancel()
    }

    /** Collapsing/off-screen cards release only memory; downloaded pages remain available offline. */
    fun release(key: DshToolDetailsKey) {
        val (job, pending) = synchronized(pinLock) {
            generations.remove(key)
            jobs.remove(key) to beginUnpinCurrent(key)
        }
        job?.cancel()
        dispatchUnpin(pending)
        _states.update { it - key }
    }

    fun clear(key: DshToolDetailsKey) {
        val (job, pending) = synchronized(pinLock) {
            generations.remove(key)
            jobs.remove(key) to beginUnpinCurrent(key)
        }
        job?.cancel()
        dispatchUnpin(pending)
        scope.launch(ioDispatcher) { cache.invalidate(key) }
        _states.update { it - key }
    }

    override fun close() {
        val (jobsToCancel, pending) = synchronized(pinLock) {
            generations.clear()
            val jobsToCancel = jobs.values.toList()
            jobs.clear()
            pinnedOffsets.entries.map { (key, offset) ->
                val revision = nextPinRevision.incrementAndGet()
                pinRevisions[key] = revision
                PendingUnpin(key, offset, revision)
            }.also { pinnedOffsets.clear() }.let { pending -> jobsToCancel to pending }
        }
        jobsToCancel.forEach(Job::cancel)
        pending.forEach(::dispatchUnpin)
        _states.value = emptyMap()
    }

    private fun isOffline(error: Throwable): Boolean = when (error) {
        is DshToolDetailsException -> when (val cause = error.error) {
            is com.dsh.t.remote.model.DshApiError.Transport -> cause.statusCode == null
            else -> false
        }

        else -> error is java.io.IOException
    }

    private class DshToolDetailsException(val error: com.dsh.t.remote.model.DshApiError) : RuntimeException()

    private companion object {
        const val MAX_DETAIL_CHUNK_BYTES = 64 * 1024
        const val MAX_DETAIL_STATES = 8
    }
}

private fun DshToolDetailsCachedBody.toReady(fromCache: Boolean): DshToolDetailsLoadState.Ready = DshToolDetailsLoadState.Ready(
    text = text,
    fromCache = fromCache,
    offset = offset,
    previousOffset = previousOffset,
    hasMore = hasMore,
    nextOffset = nextOffset,
    totalBytes = totalBytes,
)

private fun DshSessionSyncV3DetailChunk.toReady(
    fromCache: Boolean,
    previousOffset: Int? = null,
): DshToolDetailsLoadState.Ready = DshToolDetailsLoadState.Ready(
    text = text,
    fromCache = fromCache,
    offset = offset,
    previousOffset = previousOffset,
    hasMore = hasMore,
    nextOffset = nextOffset,
    totalBytes = totalBytes,
)
