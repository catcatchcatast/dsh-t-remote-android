package com.dsh.t.remote.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dsh.t.remote.filetransfer.AttachmentHandling
import com.dsh.t.remote.model.DshHistoryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DshSessionCacheRepositoryTest {
    private lateinit var database: org.connectbot.data.ConnectBotDatabase
    private lateinit var blobRoot: File
    private lateinit var repository: DshSessionCacheRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        blobRoot = File(context.cacheDir, "dsh-session-cache-test").also {
            it.deleteRecursively()
            it.mkdirs()
        }
        database = Room.inMemoryDatabaseBuilder(context, org.connectbot.data.ConnectBotDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")
        repository = DshSessionCacheRepository(
            database = database,
            blobStore = DshEncryptedBlobStore(blobRoot, AesGcmSensitiveBlobCodec(key)),
        )
    }

    @After
    fun tearDown() {
        database.close()
        blobRoot.deleteRecursively()
    }

    @Test
    fun savesAndRestoresProjectTreeState() = runTest {
        val state = DshUiSnapshot(
            selectedHostId = "remote-linux",
            expandedHostId = "remote-linux",
            expandedWorkspaceId = "workspace-1",
            sortMode = DshSortMode.MANUAL,
            scrollAnchor = "rh1.ubuntu.session-2",
        )

        repository.saveUiSnapshot(state)

        assertThat(repository.getUiSnapshot()).isEqualTo(state)
    }

    @Test
    fun scopesSummariesHistoryAndDraftsByHostAndSession() = runTest {
        val workspaceSummary = DshWorkspaceSummary(
            hostId = "host-a",
            workspaceId = "workspace-1",
            title = "Project A",
            path = "/home/user/project-a",
            sessionIds = listOf("same-session"),
            updatedAt = 10L,
            rawJson = "{\"path\":\"/home/user/project-a\"}",
        )
        repository.saveWorkspaceSummary(workspaceSummary)
        repository.saveSessionSummary(
            DshSessionSummary(
                hostId = "host-a",
                sessionId = "same-session",
                workspaceId = "workspace-1",
                title = "A session",
                updatedAt = 11L,
                running = true,
                blank = false,
                rawJson = "{\"title\":\"A session\"}",
            ),
        )
        repository.saveSessionSummary(
            DshSessionSummary(
                hostId = "host-b",
                sessionId = "same-session",
                workspaceId = null,
                title = "B session",
                updatedAt = 12L,
                running = false,
                blank = true,
                rawJson = null,
            ),
        )
        val page = DshHistoryPage(
            hostId = "host-a",
            sessionId = "same-session",
            pageKey = "before:100",
            beforeSeq = 100L,
            hasMore = true,
            entriesJson = "[{\"type\":\"assistant/message\",\"text\":\"hello\"}]",
            projectionsJson = "{\"title\":\"A session\"}",
        )
        repository.saveHistoryPage(page)
        val draft = DshSessionDraft(
            hostId = "host-a",
            sessionId = "same-session",
            text = "secret prompt",
            imageRefs = listOf(DshPendingImageRef("content://image/1", "image/png", "one.png")),
        )
        repository.saveDraft(draft)

        assertThat(repository.listWorkspaceSummaries("host-a")).containsExactly(workspaceSummary)
        assertThat(repository.getSessionSummary("host-a", "same-session")?.title).isEqualTo("A session")
        assertThat(repository.getSessionSummary("host-b", "same-session")?.title).isEqualTo("B session")
        assertThat(repository.getHistoryPage("host-a", "same-session", "before:100")).isEqualTo(page)
        assertThat(repository.getDraft("host-a", "same-session")).isEqualTo(draft.copy(updatedAt = repository.getDraft("host-a", "same-session")!!.updatedAt))
    }

    @Test
    fun fileUploadsPersistEncryptedUrisAndRemainScopedByHostSessionAndTransfer() = runTest {
        val first = DshFileUpload(
            hostId = "host-a",
            sessionId = "same-session",
            transferId = "client-transfer-a",
            serverUploadId = "remote-upload",
            uri = "content://documents/a",
            displayName = "预算.bin",
            mediaType = "application/octet-stream",
            totalBytes = 10,
            confirmedOffset = 4,
            state = DshFileUploadState.PAUSED,
            handling = AttachmentHandling.GENERIC,
            serverPath = ".dsh-uploads/same-session/abc-预算.bin",
        )
        val second = first.copy(
            hostId = "host-b",
            transferId = "client-transfer-b",
            uri = "content://documents/b",
            state = DshFileUploadState.COMPLETED,
            confirmedOffset = 10,
            handling = AttachmentHandling.READABLE,
        )

        repository.saveFileUpload(first)
        repository.saveFileUpload(second)

        assertThat(repository.getFileUpload("host-a", "same-session", "client-transfer-a"))
            .isEqualTo(first)
        assertThat(repository.listFileUploads("host-b", "same-session")).containsExactly(second)
        assertThat(repository.listRecoverableFileUploads("host-a")).containsExactly(first)
        assertThat(repository.listRecoverableFileUploads("host-b")).isEmpty()
        val onDisk = blobRoot.walkTopDown().filter { it.isFile }.flatMap { it.readBytes().asIterable().asSequence() }
            .toList().toByteArray().toString(Charsets.UTF_8)
        assertThat(onDisk).doesNotContain("content://documents/a")

        repository.deleteFileUpload("host-a", "same-session", "client-transfer-a")

        assertThat(repository.getFileUpload("host-a", "same-session", "client-transfer-a")).isNull()
        assertThat(repository.getFileUpload("host-b", "same-session", "client-transfer-b")).isEqualTo(second)
    }

    @Test
    fun reencodedDraftImageReloadsFromReplacementBlobWithMatchingMetadata() = runTest {
        val oldBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val newBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val oldReference = repository.saveDraftImage("host-a", oldBytes)
        repository.saveDraft(
            DshSessionDraft(
                hostId = "host-a",
                sessionId = "session-a",
                text = "",
                imageRefs = listOf(
                    DshPendingImageRef(
                        reference = oldReference,
                        mediaType = "image/png",
                        width = 4_000,
                        height = 3_000,
                        policyFingerprint = "old-policy",
                    ),
                ),
            ),
        )

        val replacementReference = repository.saveDraftImage("host-a", newBytes)
        repository.saveDraft(
            DshSessionDraft(
                hostId = "host-a",
                sessionId = "session-a",
                text = "",
                imageRefs = listOf(
                    DshPendingImageRef(
                        reference = replacementReference,
                        mediaType = "image/jpeg",
                        width = 2_000,
                        height = 1_500,
                        policyFingerprint = "new-policy",
                        adapted = true,
                    ),
                ),
            ),
        )
        repository.deleteDraftImage("host-a", oldReference)

        val reloaded = repository.getDraft("host-a", "session-a")!!
        assertThat(reloaded.imageRefs.single()).isEqualTo(
            DshPendingImageRef(
                reference = replacementReference,
                mediaType = "image/jpeg",
                width = 2_000,
                height = 1_500,
                policyFingerprint = "new-policy",
                adapted = true,
            ),
        )
        assertThat(repository.readDraftImage("host-a", replacementReference)).isEqualTo(newBytes)
        assertThat(repository.readDraftImage("host-a", oldReference)).isNull()
    }

    @Test
    fun sensitiveBlobsAreEncryptedAndHostCleanupIsComplete() = runTest {
        repository.saveSessionSummary(
            DshSessionSummary(
                hostId = "host-a",
                sessionId = "session-a",
                workspaceId = null,
                title = "Sensitive",
                rawJson = "{\"secret\":\"do-not-leak\"}",
            ),
        )
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "initial",
                beforeSeq = null,
                hasMore = false,
                entriesJson = "secret history",
                projectionsJson = null,
            ),
        )
        repository.saveDraft(
            DshSessionDraft(
                hostId = "host-a",
                sessionId = "session-a",
                text = "secret prompt",
                imageRefs = emptyList(),
            ),
        )
        repository.saveSessionSummary(
            DshSessionSummary(
                hostId = "host-b",
                sessionId = "session-b",
                workspaceId = null,
                title = "Keep me",
            ),
        )

        val storedBytes = blobRoot.walkTopDown()
            .filter { it.isFile }
            .flatMap { file -> sequenceOf(file.readBytes()) }
            .toList()
            .flatMap { it.asIterable() }
            .toByteArray()
        assertThat(String(storedBytes, Charsets.UTF_8)).doesNotContain("secret")

        repository.clearHost("host-a")

        assertThat(repository.getSessionSummary("host-a", "session-a")).isNull()
        assertThat(repository.getHistoryPage("host-a", "session-a", "initial")).isNull()
        assertThat(repository.getDraft("host-a", "session-a")).isNull()
        assertThat(repository.getSessionSummary("host-b", "session-b")?.title).isEqualTo("Keep me")
        assertThat(blobRoot.walkTopDown().any { it.isFile }).isFalse()
    }

    @Test
    fun updatingLatestHistoryKeepsOlderEncryptedPagesOnDevice() = runTest {
        val older = DshHistoryPage(
            hostId = "host-a",
            sessionId = "session-a",
            pageKey = "before:50",
            beforeSeq = 50L,
            hasMore = false,
            entriesJson = "[{\"seq\":1}]",
        )
        repository.saveHistoryPage(older)
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                entriesJson = "[{\"seq\":51}]",
            ),
        )
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                entriesJson = "[{\"seq\":51},{\"seq\":52}]",
            ),
        )

        assertThat(repository.getHistoryPage("host-a", "session-a", "before:50")).isEqualTo(older)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")?.entriesJson)
            .isEqualTo("[{\"seq\":51},{\"seq\":52}]")
        assertThat(repository.listHistoryPages("host-a", "session-a").map { it.pageKey })
            .containsExactlyInAnyOrder("latest", "before:50")
    }

    @Test
    fun listingHistoryPageHeadersDoesNotReadEncryptedHistoryPayloads() = runTest {
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "segment:0:127",
                beforeSeq = 0,
                hasMore = true,
                entriesJson = "large encrypted history",
            ),
        )
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                entriesJson = "tail",
            ),
        )
        blobRoot.walkTopDown().filter { it.isFile }.forEach(File::delete)

        assertThat(repository.listHistoryPageHeaders("host-a", "session-a").map { it.pageKey })
            .containsExactlyInAnyOrder("segment:0:127", "latest")
        assertThat(repository.listHistoryPages("host-a", "session-a")).isEmpty()
    }

    @Test
    fun historyPageSnapshotReadsOnlyTheRequestedEncryptedPageWithRoomHeaders() = runTest {
        val requested = DshHistoryPage(
            hostId = "host-a",
            sessionId = "session-a",
            pageKey = "before:100",
            beforeSeq = 100,
            hasMore = true,
            entriesJson = "requested",
        )
        repository.saveHistoryPage(requested)
        repository.saveHistoryPage(
            requested.copy(
                pageKey = "before:50",
                beforeSeq = 50,
                hasMore = false,
                entriesJson = "older",
            ),
        )

        val snapshot = repository.getHistoryPageSnapshot("host-a", "session-a", "before:100")

        assertThat(snapshot?.page).isEqualTo(requested)
        assertThat(snapshot?.headers?.map { it.pageKey })
            .containsExactlyInAnyOrder("before:100", "before:50")
    }

    @Test
    fun recoverySpoolIsHiddenFromUiAndCommitPreservesLegacyBody() = runTest {
        val legacy = DshHistoryPage(
            hostId = "host-a",
            sessionId = "session-a",
            pageKey = "before:20",
            beforeSeq = 20,
            hasMore = false,
            entriesJson = "legacy-body",
        )
        repository.saveHistoryPage(legacy)
        val firstKey = recoveryHistoryPageKey(requestedBefore = null, nextBefore = 90)
        val secondKey = recoveryHistoryPageKey(requestedBefore = 90, nextBefore = 80)
        repository.saveRecoveryHistoryPage(
            DshHistoryPage("host-a", "session-a", firstKey, null, true, "spool-new"),
        )
        repository.saveRecoveryHistoryPage(
            DshHistoryPage("host-a", "session-a", secondKey, 90, true, "spool-old"),
        )

        assertThat(repository.listHistoryPageHeaders("host-a", "session-a").map { it.pageKey })
            .containsExactly("before:20")
        assertThat(repository.listHistoryPages("host-a", "session-a").map { it.pageKey })
            .containsExactly("before:20")
        assertThat(repository.listRecoveryHistoryPageHeaders("host-a", "session-a").map { it.pageKey })
            .containsExactlyInAnyOrder(firstKey, secondKey)

        val slice = requireNotNull(repository.loadRecoveryHistorySlice("host-a", "session-a", firstKey))
        val committed = repository.commitRecoveredHistory(
            canonicalPages = listOf(
                DshHistoryPage("host-a", "session-a", "segment:0:127", 0, true, "canonical"),
                DshHistoryPage("host-a", "session-a", "latest", null, false, "tail"),
            ),
            recoveryPageKeys = listOf(firstKey, secondKey),
            progress = DshSessionSyncState(
                hostId = "host-a",
                sessionId = "session-a",
                lastAppliedSeq = 127,
                lastKnownServerSeq = 127,
            ),
            expectedRevision = slice.revision,
        )

        assertThat(committed).isEqualTo(DshRecoveredHistoryCommit.Committed)
        assertThat(repository.listRecoveryHistoryPageHeaders("host-a", "session-a")).isEmpty()
        assertThat(repository.getHistoryPage("host-a", "session-a", "before:20")?.entriesJson)
            .isEqualTo("legacy-body")
        assertThat(repository.getHistoryPage("host-a", "session-a", "segment:0:127")?.entriesJson)
            .isEqualTo("canonical")
        assertThat(repository.getSyncState("host-a", "session-a")?.lastAppliedSeq).isEqualTo(127)
    }

    @Test
    fun staleRecoveryCommitRetainsTheLiveTailAndProgress() = runTest {
        val recoveryKey = recoveryHistoryPageKey(requestedBefore = null, nextBefore = 1L)
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "latest", null, true, entriesJson(historyEntries(0L..0L))),
        )
        repository.saveRecoveryHistoryPage(
            DshHistoryPage("host-a", "session-a", recoveryKey, null, false, entriesJson(historyEntries(1L..1L))),
        )
        repository.saveSyncState(
            DshSessionSyncState("host-a", "session-a", lastAppliedSeq = 0L, lastKnownServerSeq = 1L),
        )
        val slice = requireNotNull(repository.loadRecoveryHistorySlice("host-a", "session-a", recoveryKey))

        val liveTail = entriesJson(historyEntries(0L..2L))
        repository.saveHistoryPage(DshHistoryPage("host-a", "session-a", "latest", null, false, liveTail))
        repository.saveSyncState(
            DshSessionSyncState("host-a", "session-a", lastAppliedSeq = 2L, lastKnownServerSeq = 2L),
        )

        val committed = repository.commitRecoveredHistory(
            canonicalPages = listOf(
                DshHistoryPage("host-a", "session-a", "segment:0:127", 0L, true, entriesJson(historyEntries(0L..1L))),
                DshHistoryPage("host-a", "session-a", "latest", null, false, entriesJson(historyEntries(2L..2L))),
            ),
            recoveryPageKeys = listOf(recoveryKey),
            progress = DshSessionSyncState("host-a", "session-a", lastAppliedSeq = 1L, lastKnownServerSeq = 1L),
            expectedRevision = slice.revision,
        )

        assertThat(committed).isEqualTo(DshRecoveredHistoryCommit.Stale)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")?.entriesJson).isEqualTo(liveTail)
        assertThat(repository.getSyncState("host-a", "session-a")?.lastAppliedSeq).isEqualTo(2L)
        assertThat(repository.listRecoveryHistoryPageHeaders("host-a", "session-a").map { it.pageKey }).containsExactly(recoveryKey)
    }

    @Test
    fun cancelledRecoveryPreviewAfterCommitKeepsPublishedHistoryReadable() = runTest {
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 17).toByte() }, "AES"))
        var cancelPreviewWrites = false
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                if (cancelPreviewWrites && plaintext.toString(Charsets.UTF_8).contains("\"format\":1")) {
                    throw CancellationException("fixture preview cancellation")
                }
                return realCodec.encrypt(plaintext, associatedData)
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = realCodec.decrypt(ciphertext, associatedData)
        }
        repository = DshSessionCacheRepository(database, DshEncryptedBlobStore(blobRoot, codec))
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "latest", null, true, entriesJson(historyEntries(0L..0L))),
        )
        val recoveryKey = recoveryHistoryPageKey(requestedBefore = null, nextBefore = 1L)
        repository.saveRecoveryHistoryPage(
            DshHistoryPage("host-a", "session-a", recoveryKey, null, false, entriesJson(historyEntries(1L..1L))),
        )
        val slice = requireNotNull(repository.loadRecoveryHistorySlice("host-a", "session-a", recoveryKey))
        val canonicalJson = entriesJson(historyEntries(0L..1L))
        cancelPreviewWrites = true

        val result = runCatching {
            repository.commitRecoveredHistory(
                canonicalPages = listOf(DshHistoryPage("host-a", "session-a", "latest", null, false, canonicalJson)),
                recoveryPageKeys = listOf(recoveryKey),
                expectedRevision = slice.revision,
            )
        }

        assertThat(result.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")?.entriesJson).isEqualTo(canonicalJson)
    }

    @Test
    fun productionCursorWriteCompletesTheSharedLayoutBeforeReturning() = runTest {
        assertThat(
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:300",
                    beforeSeq = 300L,
                    hasMore = false,
                    entriesJson = entriesJson(historyEntries(0L..299L)),
                ),
            ),
        ).isTrue()

        val headers = repository.listHistoryPageHeaders("host-a", "session-a")
        assertThat(headers.map { it.pageKey }).containsExactlyInAnyOrder("segment:0:127", "latest")
        assertThat(requireNotNull(repository.readHistoryPreview("host-a", "session-a")).layoutVersion)
            .isEqualTo(HISTORY_CACHE_LAYOUT_VERSION)
    }

    @Test
    fun emptyTerminalCursorWriteLeavesTheExistingHistoryIndexUntouched() = runTest {
        assertThat(
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:300",
                    beforeSeq = 300L,
                    hasMore = false,
                    entriesJson = entriesJson(historyEntries(0L..299L)),
                ),
            ),
        ).isTrue()
        val headersBefore = repository.listHistoryPageHeaders("host-a", "session-a")
        val latestBefore = repository.getHistoryPage("host-a", "session-a", "latest")
        val previewBefore = repository.readHistoryPreview("host-a", "session-a")

        assertThat(
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:0",
                    beforeSeq = 0L,
                    hasMore = false,
                    entriesJson = "[]",
                ),
            ),
        ).isTrue()

        assertThat(repository.listHistoryPageHeaders("host-a", "session-a")).isEqualTo(headersBefore)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")).isEqualTo(latestBefore)
        assertThat(repository.readHistoryPreview("host-a", "session-a")).isEqualTo(previewBefore)
    }

    @Test
    fun invalidCursorPageLeavesThePriorCanonicalIndexUntouched() = runTest {
        repository.savePagedHistory(
            DshHistoryCacheWrite(
                hostId = "host-a",
                sessionId = "session-a",
                entries = historyEntries(0L..1L),
                hasMore = true,
            ),
        )
        val headersBefore = repository.listHistoryPageHeaders("host-a", "session-a")
        val latestBefore = repository.getHistoryPage("host-a", "session-a", "latest")

        val result = runCatching {
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:2",
                    beforeSeq = 2L,
                    hasMore = false,
                    entriesJson = """[{"event":"{}"},"not-an-entry"]""",
                ),
            )
        }

        assertThat(result.exceptionOrNull()).isNotNull()
        assertThat(repository.listHistoryPageHeaders("host-a", "session-a")).isEqualTo(headersBefore)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")).isEqualTo(latestBefore)
    }

    @Test
    fun failedCanonicalPreviewVerificationRestoresTheExistingPreview() = runTest {
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 31).toByte() }, "AES"))
        var failNextPreviewDecrypt = false
        var latestPreviewCiphertext: ByteArray? = null
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                val ciphertext = realCodec.encrypt(plaintext, associatedData)
                if (plaintext.toString(Charsets.UTF_8).contains("\"format\":1")) {
                    latestPreviewCiphertext = ciphertext.copyOf()
                }
                return ciphertext
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                if (
                    failNextPreviewDecrypt &&
                    latestPreviewCiphertext?.contentEquals(ciphertext) == true
                ) {
                    failNextPreviewDecrypt = false
                    throw IllegalArgumentException("fixture preview verification failure")
                }
                return realCodec.decrypt(ciphertext, associatedData)
            }
        }
        repository = DshSessionCacheRepository(database, DshEncryptedBlobStore(blobRoot, codec))
        val originalEntries = entriesJson(historyEntries(0L..1L))
        assertThat(
            repository.saveCanonicalHistoryPage(
                DshHistoryPage("host-a", "session-a", "latest", null, false, originalEntries),
            ),
        ).isTrue()
        val previewBefore = requireNotNull(repository.readHistoryPreview("host-a", "session-a"))
        val latestBefore = requireNotNull(repository.getHistoryPage("host-a", "session-a", "latest")).entriesJson
        latestPreviewCiphertext = null
        failNextPreviewDecrypt = true

        val result = runCatching {
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "latest",
                    beforeSeq = null,
                    hasMore = false,
                    entriesJson = entriesJson(historyEntries(0L..3L)),
                ),
            )
        }

        assertThat(result.exceptionOrNull()).isNotNull()
        assertThat(requireNotNull(repository.readHistoryPreview("host-a", "session-a")).entriesJson)
            .isEqualTo(previewBefore.entriesJson)
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")?.entriesJson).isEqualTo(latestBefore)
    }

    @Test
    fun repeatedCursorPageRejectsConflictingSequenceBeforeReplacingItsRow() = runTest {
        val originalEntries = entriesJson(historyEntries(0L..1L))
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "before:2", 2L, true, originalEntries),
        )
        val conflictingEntries = historyEntries(0L..1L).toMutableList().apply {
            this[1] = this[1].copy(
                eventJson = JSONObject(this[1].eventJson)
                    .put("data", JSONObject().put("content", "conflicting-message-1"))
                    .toString(),
            )
        }

        val result = runCatching {
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:2",
                    beforeSeq = 2L,
                    hasMore = false,
                    entriesJson = entriesJson(conflictingEntries),
                ),
            )
        }

        assertThat(result.exceptionOrNull()).isNotNull()
        assertThat(repository.getHistoryPage("host-a", "session-a", "before:2")?.entriesJson)
            .isEqualTo(originalEntries)
    }

    @Test
    fun cursorWriteDefersWithoutTouchingRecoverySpool() = runTest {
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "latest", null, true, entriesJson(historyEntries(0L..0L))),
        )
        val recoveryKey = recoveryHistoryPageKey(requestedBefore = null, nextBefore = 1L)
        repository.saveRecoveryHistoryPage(
            DshHistoryPage("host-a", "session-a", recoveryKey, null, false, entriesJson(historyEntries(1L..1L))),
        )
        val headersBefore = repository.listHistoryPageHeaders("host-a", "session-a")

        assertThat(
            repository.saveCanonicalHistoryPage(
                DshHistoryPage(
                    hostId = "host-a",
                    sessionId = "session-a",
                    pageKey = "before:0",
                    beforeSeq = 0L,
                    hasMore = false,
                    entriesJson = entriesJson(historyEntries(-1L..-1L)),
                ),
            ),
        ).isFalse()

        assertThat(repository.listHistoryPageHeaders("host-a", "session-a")).isEqualTo(headersBefore)
        assertThat(repository.listRecoveryHistoryPageHeaders("host-a", "session-a").map { it.pageKey })
            .containsExactly(recoveryKey)
    }

    @Test
    fun replacingHistoryPagesRemovesLegacyAndOverlappingSegments() = runTest {
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "before:20", 20L, true, "legacy"),
        )
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "segment:0:127", 0L, true, "overlap-a"),
        )
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "segment:64:191", 64L, true, "overlap-b"),
        )

        val canonical = listOf(
            DshHistoryPage("host-a", "session-a", "segment:0:127", 0L, true, "canonical"),
            DshHistoryPage("host-a", "session-a", "latest", null, false, "tail"),
        )
        repository.replaceHistoryPages(canonical)

        assertThat(repository.listHistoryPages("host-a", "session-a").map { it.pageKey })
            .containsExactlyInAnyOrder("segment:0:127", "latest")
        assertThat(repository.getHistoryPage("host-a", "session-a", "segment:0:127")?.entriesJson)
            .isEqualTo("canonical")
    }

    @Test
    fun historyCompactionDoesNotOverwriteANewerTailWrittenInTheSameMillisecond() = runTest {
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "latest", null, false, "old", fetchedAt = 100L),
        )
        val snapshot = repository.listHistoryPages("host-a", "session-a")
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "session-a", "latest", null, false, "new", fetchedAt = 100L),
        )

        val replaced = repository.replaceHistoryPages(
            pages = listOf(DshHistoryPage("host-a", "session-a", "latest", null, false, "compacted")),
            expectedCurrent = snapshot,
        )

        assertThat(replaced).isFalse()
        assertThat(repository.getHistoryPage("host-a", "session-a", "latest")?.entriesJson)
            .isEqualTo("new")
    }

    @Test
    fun mergingLatestHistoryNeverReplacesCompleteHistoryWithLiveSuffix() = runTest {
        fun entries(vararg seqs: Long): String = JSONArray().apply {
            seqs.forEach { seq ->
                put(
                    JSONObject()
                        .put("event", JSONObject().put("seq", seq).put("type", "turn/end").toString())
                        .put("view", JSONObject.NULL),
                )
            }
        }.toString()

        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                hasMore = false,
                entriesJson = entries(0, 1, 2),
                projectionsJson = "{\"version\":1}",
            ),
        )

        repository.mergeHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "session-a",
                pageKey = "latest",
                hasMore = false,
                entriesJson = entries(2, 3),
                projectionsJson = null,
            ),
        )

        val merged = repository.getHistoryPage("host-a", "session-a", "latest")!!
        val mergedEntries = JSONArray(merged.entriesJson)
        assertThat(
            (0 until mergedEntries.length()).map { index ->
                JSONObject(mergedEntries.getJSONObject(index).getString("event")).getLong("seq")
            },
        ).containsExactly(0L, 1L, 2L, 3L)
        assertThat(merged.projectionsJson).isEqualTo("{\"version\":1}")
    }

    @Test
    fun sharedPagedWriterCapsLatestAndPublishesIndependentPreview() = runTest {
        val entries = historyEntries(0L..399L)

        repository.savePagedHistory(
            DshHistoryCacheWrite(
                hostId = "host-a",
                sessionId = "session-a",
                entries = entries,
                hasMore = false,
                projectionsJson = "{\"version\":1}",
            ),
        )

        val pages = repository.listHistoryPages("host-a", "session-a").associateBy(DshHistoryPage::pageKey)
        assertThat(pages.keys).containsExactlyInAnyOrder("segment:0:127", "segment:128:255", "latest")
        assertThat(decodeHistoryEntriesJson(requireNotNull(pages["latest"]).entriesJson)).hasSize(144)
        val preview = requireNotNull(repository.readHistoryPreview("host-a", "session-a"))
        assertThat(preview.layoutVersion).isEqualTo(HISTORY_CACHE_LAYOUT_VERSION)
        assertThat(decodeHistoryEntriesJson(preview.entriesJson)).hasSize(HISTORY_PREVIEW_EVENT_LIMIT)
        assertThat(preview.entriesJson).contains("message-399")
        assertThat(repository.isHistoryPreviewCurrent(preview)).isTrue()

        repository.savePagedHistory(
            DshHistoryCacheWrite(
                hostId = "host-a",
                sessionId = "session-a",
                entries = historyEntries(400L..401L),
                hasMore = false,
                mergeWithLatest = true,
            ),
        )

        assertThat(repository.isHistoryPreviewCurrent(preview)).isFalse()
        assertThat(requireNotNull(repository.readHistoryPreview("host-a", "session-a")).entriesJson)
            .contains("message-401")
    }

    @Test
    fun liveMergeDefersInsteadOfReplacingALegacyLatestBeyondTheTailLimit() = runTest {
        val legacyEntries = entriesJson(historyEntries(0L..HISTORY_CACHE_LATEST_EVENT_LIMIT.toLong()))
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "legacy-live", "latest", null, true, legacyEntries),
        )
        val headersBefore = repository.listHistoryPageHeaders("host-a", "legacy-live")

        assertThat(
            repository.savePagedHistory(
                DshHistoryCacheWrite(
                    hostId = "host-a",
                    sessionId = "legacy-live",
                    entries = historyEntries((HISTORY_CACHE_LATEST_EVENT_LIMIT + 1).toLong()..(HISTORY_CACHE_LATEST_EVENT_LIMIT + 1).toLong()),
                    hasMore = true,
                    mergeWithLatest = true,
                ),
            ),
        ).isFalse()

        assertThat(repository.listHistoryPageHeaders("host-a", "legacy-live")).isEqualTo(headersBefore)
        assertThat(repository.getHistoryPage("host-a", "legacy-live", "latest")?.entriesJson).isEqualTo(legacyEntries)
    }

    @Test
    fun liveMergeDefersBeforeDecryptingAnOversizedLegacyLatest() = runTest {
        var decrypts = 0
        repository = DshSessionCacheRepository(
            database,
            DshEncryptedBlobStore(
                blobRoot,
                object : DshSensitiveBlobCodec {
                    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = ByteArray(16 * 1024 * 1024 + 1)

                    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                        decrypts++
                        error("oversized latest must not be decrypted")
                    }
                },
            ),
        )
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "oversized-live", "latest", null, true, "[]"),
        )
        val headersBefore = repository.listHistoryPageHeaders("host-a", "oversized-live")

        assertThat(
            repository.savePagedHistory(
                DshHistoryCacheWrite(
                    hostId = "host-a",
                    sessionId = "oversized-live",
                    entries = historyEntries(1L..1L),
                    hasMore = true,
                    mergeWithLatest = true,
                ),
            ),
        ).isFalse()

        assertThat(decrypts).isZero()
        assertThat(repository.listHistoryPageHeaders("host-a", "oversized-live")).isEqualTo(headersBefore)
    }

    @Test
    fun preparationConvertsLegacyOwnersOnceAndConcurrentRepeatSkipsReadyCaches() = runTest {
        val legacyEntries = historyEntries(0L..299L)
        repository.saveHistoryPage(
            DshHistoryPage(
                hostId = "host-a",
                sessionId = "legacy",
                pageKey = "latest",
                hasMore = false,
                entriesJson = entriesJson(legacyEntries),
            ),
        )
        repository.savePagedHistory(
            DshHistoryCacheWrite(
                hostId = "host-b",
                sessionId = "ready",
                entries = historyEntries(0L..1L),
                hasMore = false,
            ),
        )

        val first = repository.prepareHistoryPreviews()
        assertThat(first.total).isEqualTo(2)
        assertThat(first.completed).isEqualTo(1)
        assertThat(first.failed).isZero()
        assertThat(first.skipped).isEqualTo(1)
        assertThat(repository.listHistoryPageHeaders("host-a", "legacy").map { it.pageKey })
            .containsExactlyInAnyOrder("segment:0:127", "latest")
        assertThat(requireNotNull(repository.readHistoryPreview("host-a", "legacy")).layoutVersion)
            .isEqualTo(HISTORY_CACHE_LAYOUT_VERSION)

        val repeated = coroutineScope {
            listOf(
                async { repository.prepareHistoryPreviews() },
                async { repository.prepareHistoryPreviews() },
            ).map { it.await() }
        }
        assertThat(repeated.map { it.total }).containsOnly(2)
        assertThat(repeated.map { it.failed }).containsOnly(0)
        assertThat(repeated.map { it.completed }).containsOnly(0)
        assertThat(repeated.map { it.skipped }).containsOnly(2)
    }

    @Test
    fun failedLegacyPreparationRetainsThePreviousEncryptedIndex() = runTest {
        val realCodec = AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 9).toByte() }, "AES"))
        var failWrites = false
        val codec = object : DshSensitiveBlobCodec {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                check(!failWrites) { "fixture write failure" }
                return realCodec.encrypt(plaintext, associatedData)
            }

            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = realCodec.decrypt(ciphertext, associatedData)
        }
        repository = DshSessionCacheRepository(database, DshEncryptedBlobStore(blobRoot, codec))
        val legacyJson = entriesJson(historyEntries(0L..299L))
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "failure", "latest", null, false, legacyJson),
        )
        failWrites = true

        val result = repository.prepareHistoryPreviews()

        assertThat(result.total).isEqualTo(1)
        assertThat(result.completed).isZero()
        assertThat(result.failed).isEqualTo(1)
        assertThat(repository.getHistoryPage("host-a", "failure", "latest")?.entriesJson).isEqualTo(legacyJson)
        assertThat(repository.listHistoryPageHeaders("host-a", "failure").map { it.pageKey }).containsExactly("latest")
    }

    @Test
    fun preparationRejectsMalformedLegacyPageWithoutReplacingItsIndex() = runTest {
        val malformed = """[{"event":"{}"},"not-an-entry"]"""
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "malformed", "latest", null, false, malformed),
        )

        val failures = mutableListOf<Pair<DshHistoryOwner, Throwable>>()
        val result = repository.prepareHistoryPreviews { owner, error ->
            failures += owner to error
            throw IllegalStateException("diagnostic sink unavailable")
        }

        assertThat(failures).hasSize(1)
        assertThat(failures.single().first).isEqualTo(DshHistoryOwner("host-a", "malformed"))
        assertThat(failures.single().second).isInstanceOf(IllegalArgumentException::class.java)
        assertThat(result.total).isEqualTo(1)
        assertThat(result.completed).isZero()
        assertThat(result.failed).isEqualTo(1)
        assertThat(repository.getHistoryPage("host-a", "malformed", "latest")?.entriesJson).isEqualTo(malformed)
    }

    @Test
    fun preparationRejectsConflictingOverlappingSequencesWithoutReplacingItsIndex() = runTest {
        val older = historyEntries(0L..127L)
        val conflicting = historyEntries(127L..299L).toMutableList().apply {
            this[0] = this[0].copy(
                eventJson = JSONObject(this[0].eventJson)
                    .put("data", JSONObject().put("content", "conflicting-message-127"))
                    .toString(),
            )
        }
        val olderJson = entriesJson(older)
        val latestJson = entriesJson(conflicting)
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "conflict", "before:128", 128L, true, olderJson),
        )
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "conflict", "latest", null, false, latestJson),
        )

        val result = repository.prepareHistoryPreviews()

        assertThat(result.total).isEqualTo(1)
        assertThat(result.completed).isZero()
        assertThat(result.failed).isEqualTo(1)
        assertThat(repository.getHistoryPage("host-a", "conflict", "before:128")?.entriesJson).isEqualTo(olderJson)
        assertThat(repository.getHistoryPage("host-a", "conflict", "latest")?.entriesJson).isEqualTo(latestJson)
    }

    @Test
    fun preparationRethrowsCancellationInsteadOfCountingItAsAFailure() = runTest {
        repository.saveHistoryPage(
            DshHistoryPage("host-a", "cancelled", "latest", null, false, entriesJson(historyEntries(0L..1L))),
        )
        repository = DshSessionCacheRepository(
            database,
            DshEncryptedBlobStore(
                blobRoot,
                object : DshSensitiveBlobCodec {
                    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray = error("fixture should not write")

                    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray = throw CancellationException("fixture cancellation")
                },
            ),
        )

        var cancelled = false
        try {
            repository.prepareHistoryPreviews()
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertThat(cancelled).isTrue()
    }

    @Test
    fun authoritativeRepairReplacesWholeOwnerAndPreservesGenerationAndNotificationState() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-owner")
        repository.savePagedHistory(
            DshHistoryCacheWrite(owner.hostId, owner.sessionId, historyEntries(0L..3L), hasMore = false),
        )
        repository.saveSyncState(
            DshSessionSyncState(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                lastAppliedSeq = 3L,
                lastKnownServerSeq = 3L,
                oldestCachedSeq = 0L,
                generation = 9L,
                snapshotId = "snapshot-9",
                baselineSeq = 2L,
                baselineEstablished = true,
                lastNotifiedSeq = 3L,
                lastNotifiedKind = "completed",
            ),
        )
        val oldRow = requireNotNull(database.dshHistoryPageDao().get(owner.hostId, owner.sessionId, "latest"))
        testBlobStore().delete(owner.hostId, oldRow.entriesRef)

        val result = DshHistoryCacheRepairEngine(repository).repair(owner, fetchPage = { before, _ ->
            assertThat(before).isNull()
            DshHistoryRepairPage(null, hasMore = false, entries = historyEntries(0L..5L))
        })

        assertThat(result).isEqualTo(DshHistoryRepairResult.Repaired(pageCount = 1, eventCount = 6))
        assertThat(repository.listHistoryPageHeaders(owner.hostId, owner.sessionId).map { it.pageKey })
            .containsExactly("latest")
        val state = requireNotNull(repository.getSyncState(owner.hostId, owner.sessionId))
        assertThat(state.lastAppliedSeq).isEqualTo(5L)
        assertThat(state.lastKnownServerSeq).isEqualTo(5L)
        assertThat(state.oldestCachedSeq).isEqualTo(0L)
        assertThat(state.historyComplete).isTrue()
        assertThat(state.generation).isEqualTo(9L)
        assertThat(state.snapshotId).isEqualTo("snapshot-9")
        assertThat(state.baselineSeq).isEqualTo(2L)
        assertThat(state.baselineEstablished).isTrue()
        assertThat(state.lastNotifiedSeq).isEqualTo(3L)
        assertThat(state.lastNotifiedKind).isEqualTo("completed")
    }

    @Test
    fun failedRepairLeavesOldIndexAndEncryptedStagingForResume() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-failure")
        repository.saveHistoryPage(
            DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..3L))),
        )
        val oldRow = requireNotNull(database.dshHistoryPageDao().get(owner.hostId, owner.sessionId, "latest"))
        testBlobStore().delete(owner.hostId, oldRow.entriesRef)

        val result = DshHistoryCacheRepairEngine(repository).repair(owner, fetchPage = { before, _ ->
            if (before == null) {
                DshHistoryRepairPage(null, hasMore = true, entries = historyEntries(4L..7L))
            } else {
                error("source unavailable")
            }
        })

        assertThat(result).isInstanceOf(DshHistoryRepairResult.NetworkFailure::class.java)
        assertThat(repository.listHistoryPageHeaders(owner.hostId, owner.sessionId).map { it.pageKey })
            .containsExactly("latest")
        val probe = repository.inspectHistoryRepairOwner(owner)
        val staging = repository.beginHistoryRepair(owner, requireNotNull(probe.revision))
        assertThat(staging.pages).hasSize(1)
        assertThat(staging.pages.single().firstSequence).isEqualTo(4L)
        val conflictingEntries = historyEntries(0L..4L).toMutableList().apply {
            this[lastIndex] = this[lastIndex].copy(
                eventJson = JSONObject(this[lastIndex].eventJson)
                    .put("data", JSONObject().put("content", "conflicting-boundary"))
                    .toString(),
            )
        }
        var boundaryRejected = false
        try {
            repository.appendHistoryRepairPage(
                staging,
                DshHistoryRepairPage(4L, hasMore = false, entries = conflictingEntries),
            )
        } catch (_: IllegalArgumentException) {
            boundaryRejected = true
        }
        assertThat(boundaryRejected).isTrue()
    }

    @Test
    fun concurrentOwnerChangeMakesRepairStaleAndLeavesItsStaging() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-stale")
        repository.saveHistoryPage(
            DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..1L))),
        )
        val oldRow = requireNotNull(database.dshHistoryPageDao().get(owner.hostId, owner.sessionId, "latest"))
        testBlobStore().delete(owner.hostId, oldRow.entriesRef)

        val result = DshHistoryCacheRepairEngine(repository).repair(owner, fetchPage = { before, _ ->
            assertThat(before).isNull()
            repository.saveHistoryPage(
                DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..2L))),
            )
            DshHistoryRepairPage(null, hasMore = false, entries = historyEntries(0L..3L))
        })

        assertThat(result).isInstanceOf(DshHistoryRepairResult.Stale::class.java)
        assertThat(repository.getHistoryPage(owner.hostId, owner.sessionId, "latest")?.entriesJson)
            .isEqualTo(entriesJson(historyEntries(0L..2L)))
        val staleStaging = (result as DshHistoryRepairResult.Stale).staging
        assertThat(repository.beginHistoryRepair(owner, staleStaging.expectedRevision).pages)
            .hasSize(1)
    }

    @Test
    fun repairDoesNotRewindAppliedOrKnownSequenceWhenStagingEndsEarlier() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-no-rewind")
        repository.saveHistoryPage(
            DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..1L))),
        )
        repository.saveSyncState(
            DshSessionSyncState(
                hostId = owner.hostId,
                sessionId = owner.sessionId,
                lastAppliedSeq = 10L,
                lastKnownServerSeq = 12L,
            ),
        )
        val oldRow = requireNotNull(database.dshHistoryPageDao().get(owner.hostId, owner.sessionId, "latest"))
        testBlobStore().delete(owner.hostId, oldRow.entriesRef)

        val result = DshHistoryCacheRepairEngine(repository).repair(owner, fetchPage = { before, _ ->
            assertThat(before).isNull()
            DshHistoryRepairPage(null, hasMore = false, entries = historyEntries(0L..5L))
        })

        assertThat(result).isInstanceOf(DshHistoryRepairResult.Stale::class.java)
        assertThat(repository.listHistoryPageHeaders(owner.hostId, owner.sessionId).map { it.pageKey })
            .containsExactly("latest")
        assertThat(repository.getSyncState(owner.hostId, owner.sessionId)?.lastKnownServerSeq).isEqualTo(12L)
    }

    @Test
    fun damagedLegacyRecoverySpoolCanBeReplacedButHealthySpoolStaysDeferred() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-damaged-spool")
        repository.saveHistoryPage(
            DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..3L))),
        )
        val recoveryKey = recoveryHistoryPageKey(requestedBefore = null, nextBefore = 4L)
        repository.saveRecoveryHistoryPage(
            DshHistoryPage(
                owner.hostId,
                owner.sessionId,
                recoveryKey,
                beforeSeq = null,
                hasMore = true,
                entriesJson = entriesJson(historyEntries(4L..7L)),
            ),
        )
        assertThat(repository.inspectHistoryRepairOwner(owner).status)
            .isEqualTo(DshHistoryRepairProbeStatus.REPAIR_IN_PROGRESS)
        val recoveryRow = requireNotNull(database.dshHistoryPageDao().get(owner.hostId, owner.sessionId, recoveryKey))
        testBlobStore().delete(owner.hostId, recoveryRow.entriesRef)

        val damagedProbe = repository.inspectHistoryRepairOwner(owner)
        assertThat(damagedProbe.status).isEqualTo(DshHistoryRepairProbeStatus.NEEDS_REPAIR)
        assertThat(damagedProbe.reasonCode).isEqualTo("damaged_recovery_reference")
        val result = DshHistoryCacheRepairEngine(repository).repair(owner, fetchPage = { before, _ ->
            assertThat(before).isNull()
            DshHistoryRepairPage(null, hasMore = false, entries = historyEntries(0L..5L))
        })

        assertThat(result).isEqualTo(DshHistoryRepairResult.Repaired(pageCount = 1, eventCount = 6))
        assertThat(repository.listRecoveryHistoryPageHeaders(owner.hostId, owner.sessionId)).isEmpty()
    }

    @Test
    fun maximumRepairPageManifestRemainsResumable() = runTest {
        val owner = DshHistoryOwner("host-a", "repair-manifest-limit")
        repository.saveHistoryPage(
            DshHistoryPage(owner.hostId, owner.sessionId, "latest", null, false, entriesJson(historyEntries(0L..0L))),
        )
        val probe = repository.inspectHistoryRepairOwner(owner)
        val revision = requireNotNull(probe.revision)
        repository.beginHistoryRepair(owner, revision)
        val syntheticPages = JSONArray().apply {
            repeat(HISTORY_REPAIR_MAX_PAGES - 1) { index ->
                val sequence = (HISTORY_REPAIR_MAX_PAGES - index - 1).toLong()
                put(
                    JSONObject()
                        .put("requestedBeforeSeq", if (index == 0) JSONObject.NULL else sequence + 1L)
                        .put("hasMore", true)
                        .put("entriesRef", "synthetic-ref-$index")
                        .put("projectionsRef", "synthetic-projection-ref-$index")
                        .put("firstSequence", sequence)
                        .put("lastSequence", sequence)
                        .put("entryCount", 1),
                )
            }
        }
        val manifest = JSONObject()
            .put("format", 1)
            .put("hostId", owner.hostId)
            .put("sessionId", owner.sessionId)
            .put("expectedRevision", revision)
            .put("attemptId", "synthetic-attempt")
            .put("pages", syntheticPages)
            .toString()
            .toByteArray(Charsets.UTF_8)
        try {
            testBlobStore().writeNamed(
                owner.hostId,
                "history-repair-stage",
                repairManifestName(owner),
                manifest,
            )
        } finally {
            manifest.fill(0)
        }

        var staging = repository.beginHistoryRepair(owner, revision)
        staging = repository.appendHistoryRepairPage(
            staging,
            DshHistoryRepairPage(
                requestedBeforeSeq = 1L,
                hasMore = false,
                entries = historyEntries(0L..0L),
            ),
        )

        assertThat(staging.pages).hasSize(HISTORY_REPAIR_MAX_PAGES)
        assertThat(repository.beginHistoryRepair(owner, revision)).isEqualTo(staging)
    }

    private fun repairManifestName(owner: DshHistoryOwner): String = MessageDigest.getInstance("SHA-256")
        .digest("${owner.hostId}\u0000${owner.sessionId}".toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

    private fun testBlobStore(): DshEncryptedBlobStore = DshEncryptedBlobStore(
        blobRoot,
        AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { index -> (index + 1).toByte() }, "AES")),
    )

    private fun historyEntries(sequences: LongRange): List<DshHistoryEntry> = sequences.map { sequence ->
        DshHistoryEntry(
            eventJson = JSONObject()
                .put("seq", sequence)
                .put("type", "assistant/message")
                .put("data", JSONObject().put("content", "message-$sequence"))
                .toString(),
            viewJson = null,
        )
    }

    private fun entriesJson(entries: List<DshHistoryEntry>): String = JSONArray().apply {
        entries.forEach { entry -> put(JSONObject().put("event", entry.eventJson).put("view", entry.viewJson)) }
    }.toString()

    @Test
    fun sensitiveBlobCodecUsesUniqueProviderGeneratedIvsAndAuthenticatesHost() {
        val key = SecretKeySpec(ByteArray(32) { index -> (index + 7).toByte() }, "AES")
        val codec = AesGcmSensitiveBlobCodec(key)
        val plaintext = "same secret".toByteArray()
        val hostA = "host-a".toByteArray()

        val first = codec.encrypt(plaintext, hostA)
        val second = codec.encrypt(plaintext, hostA)

        assertThat(first).isNotEqualTo(second)
        assertThat(codec.decrypt(first, hostA)).isEqualTo(plaintext)
        org.junit.Assert.assertThrows(javax.crypto.AEADBadTagException::class.java) {
            codec.decrypt(first, "host-b".toByteArray())
        }
    }

    @Test
    fun unreadableEncryptedCacheIsPreservedAndCanBeReadWithOriginalKey() {
        val writer = DshEncryptedBlobStore(
            blobRoot,
            AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { 1 }, "AES")),
        )
        val reference = writer.write("host-a", "history", "cached history".toByteArray())
        val readerWithReplacementKey = DshEncryptedBlobStore(
            blobRoot,
            AesGcmSensitiveBlobCodec(SecretKeySpec(ByteArray(32) { 2 }, "AES")),
        )

        assertThat(readerWithReplacementKey.read("host-a", reference)).isNull()
        assertThat(blobRoot.walkTopDown().any { it.isFile }).isTrue()
        assertThat(writer.read("host-a", reference)).isEqualTo("cached history".toByteArray())
    }
}
