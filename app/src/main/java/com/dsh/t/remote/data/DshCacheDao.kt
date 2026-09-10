package com.dsh.t.remote.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow


@Dao
interface DshUiSnapshotDao {
    @Query("SELECT * FROM dsh_ui_state WHERE id = 1")
    suspend fun get(): DshUiSnapshotEntity?

    @Query("SELECT * FROM dsh_ui_state WHERE id = 1")
    fun observe(): Flow<DshUiSnapshotEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(snapshot: DshUiSnapshotEntity)
}

@Dao
interface DshWorkspaceSummaryDao {
    @Query("SELECT * FROM dsh_workspace_summaries WHERE host_id = :hostId ORDER BY updated_at DESC, title COLLATE NOCASE ASC")
    suspend fun getForHost(hostId: String): List<DshWorkspaceSummaryEntity>

    @Query("SELECT * FROM dsh_workspace_summaries WHERE host_id = :hostId ORDER BY updated_at DESC, title COLLATE NOCASE ASC")
    fun observeForHost(hostId: String): Flow<List<DshWorkspaceSummaryEntity>>

    @Query("SELECT * FROM dsh_workspace_summaries WHERE host_id = :hostId AND workspace_id = :workspaceId LIMIT 1")
    suspend fun get(hostId: String, workspaceId: String): DshWorkspaceSummaryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(summary: DshWorkspaceSummaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(summaries: List<DshWorkspaceSummaryEntity>)

    @Query("DELETE FROM dsh_workspace_summaries WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM dsh_workspace_summaries WHERE host_id = :hostId AND workspace_id = :workspaceId")
    suspend fun delete(hostId: String, workspaceId: String)
}

@Dao
interface DshSessionSummaryDao {
    @Query("SELECT * FROM dsh_session_summaries WHERE host_id = :hostId AND archived = 0 ORDER BY updated_at DESC, title COLLATE NOCASE ASC")
    suspend fun getActiveForHost(hostId: String): List<DshSessionSummaryEntity>

    @Query("SELECT * FROM dsh_session_summaries WHERE host_id = :hostId ORDER BY updated_at DESC, title COLLATE NOCASE ASC")
    suspend fun getForHostIncludingArchived(hostId: String): List<DshSessionSummaryEntity>

    @Query("SELECT * FROM dsh_session_summaries WHERE host_id = :hostId AND session_id = :sessionId LIMIT 1")
    suspend fun get(hostId: String, sessionId: String): DshSessionSummaryEntity?

    @Query("SELECT * FROM dsh_session_summaries WHERE host_id = :hostId AND (title LIKE '%' || :query || '%' OR session_id LIKE '%' || :query || '%' OR cwd LIKE '%' || :query || '%') ORDER BY updated_at DESC")
    suspend fun search(hostId: String, query: String): List<DshSessionSummaryEntity>

    @Query("SELECT * FROM dsh_session_summaries WHERE host_id = :hostId ORDER BY updated_at DESC")
    fun observeForHost(hostId: String): Flow<List<DshSessionSummaryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(summary: DshSessionSummaryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(summaries: List<DshSessionSummaryEntity>)

    @Query("DELETE FROM dsh_session_summaries WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM dsh_session_summaries WHERE host_id = :hostId AND session_id = :sessionId")
    suspend fun delete(hostId: String, sessionId: String)
}

@Dao
interface DshHistoryPageDao {
    @Query("SELECT * FROM dsh_history_pages WHERE host_id = :hostId AND session_id = :sessionId ORDER BY fetched_at DESC")
    suspend fun getForSession(hostId: String, sessionId: String): List<DshHistoryPageEntity>

    /** Metadata-only inventory for the resumable local preview preparation pass. */
    @Query(
        """
        SELECT host_id AS hostId, session_id AS sessionId
        FROM dsh_history_pages
        GROUP BY host_id, session_id
        ORDER BY host_id, session_id
        """,
    )
    suspend fun getOwners(): List<DshHistoryOwner>

    @Query(
        """
        SELECT host_id AS hostId, session_id AS sessionId, page_key AS pageKey,
               before_seq AS beforeSeq, has_more AS hasMore, fetched_at AS fetchedAt
        FROM dsh_history_pages
        WHERE host_id = :hostId AND session_id = :sessionId
        ORDER BY fetched_at DESC
        """,
    )
    suspend fun getHeadersForSession(hostId: String, sessionId: String): List<DshHistoryPageHeader>

    @Query("SELECT * FROM dsh_history_pages WHERE host_id = :hostId AND session_id = :sessionId AND page_key = :pageKey LIMIT 1")
    suspend fun get(hostId: String, sessionId: String, pageKey: String): DshHistoryPageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(page: DshHistoryPageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(pages: List<DshHistoryPageEntity>)

    @Query("DELETE FROM dsh_history_pages WHERE host_id = :hostId AND session_id = :sessionId AND page_key = :pageKey")
    suspend fun delete(hostId: String, sessionId: String, pageKey: String)

    @Query("DELETE FROM dsh_history_pages WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM dsh_history_pages WHERE host_id = :hostId AND session_id = :sessionId")
    suspend fun deleteForSession(hostId: String, sessionId: String)
}

@Dao
interface DshSessionDraftDao {
    @Query("SELECT * FROM dsh_session_drafts WHERE host_id = :hostId AND session_id = :sessionId LIMIT 1")
    suspend fun get(hostId: String, sessionId: String): DshSessionDraftEntity?

    @Query("SELECT * FROM dsh_session_drafts WHERE host_id = :hostId")
    suspend fun getForHost(hostId: String): List<DshSessionDraftEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(draft: DshSessionDraftEntity)

    @Query("DELETE FROM dsh_session_drafts WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM dsh_session_drafts WHERE host_id = :hostId AND session_id = :sessionId")
    suspend fun delete(hostId: String, sessionId: String)
}

@Dao
interface DshFileUploadDao {
    @Query("SELECT * FROM dsh_file_uploads WHERE host_id = :hostId AND session_id = :sessionId AND transfer_id = :transferId LIMIT 1")
    suspend fun get(hostId: String, sessionId: String, transferId: String): DshFileUploadEntity?

    @Query("SELECT * FROM dsh_file_uploads WHERE host_id = :hostId AND session_id = :sessionId ORDER BY created_at ASC")
    suspend fun getForSession(hostId: String, sessionId: String): List<DshFileUploadEntity>

    @Query("SELECT * FROM dsh_file_uploads WHERE host_id = :hostId AND session_id = :sessionId ORDER BY created_at ASC")
    fun observeForSession(hostId: String, sessionId: String): Flow<List<DshFileUploadEntity>>

    @Query("SELECT * FROM dsh_file_uploads WHERE host_id = :hostId AND state IN ('QUEUED', 'UPLOADING', 'VERIFYING', 'PAUSED', 'DELETING') ORDER BY updated_at ASC")
    suspend fun getRecoverableForHost(hostId: String): List<DshFileUploadEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(upload: DshFileUploadEntity)

    @Query("DELETE FROM dsh_file_uploads WHERE host_id = :hostId AND session_id = :sessionId AND transfer_id = :transferId")
    suspend fun delete(hostId: String, sessionId: String, transferId: String)

    @Query("DELETE FROM dsh_file_uploads WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)
}

@Dao
interface DshGenericFileTransferDao {
    @Query("SELECT * FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId AND transfer_id = :transferId LIMIT 1")
    suspend fun get(hostId: String, sessionId: String, transferId: String): DshGenericFileTransferEntity?

    @Query("SELECT * FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId ORDER BY created_at ASC")
    fun observeForSession(hostId: String, sessionId: String): Flow<List<DshGenericFileTransferEntity>>

    @Query("SELECT * FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId ORDER BY created_at ASC")
    suspend fun getForSession(hostId: String, sessionId: String): List<DshGenericFileTransferEntity>

    @Query("SELECT * FROM dsh_generic_file_transfers WHERE host_id = :hostId AND state IN ('QUEUED', 'RUNNING', 'PAUSED', 'WAITING_CONFLICT') ORDER BY updated_at ASC")
    suspend fun getRecoverableForHost(hostId: String): List<DshGenericFileTransferEntity>

    @Query("SELECT * FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId AND state IN ('COMPLETED', 'SKIPPED', 'CANCELLED')")
    suspend fun getCompleted(hostId: String, sessionId: String): List<DshGenericFileTransferEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(transfer: DshGenericFileTransferEntity)

    @Query("DELETE FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId AND transfer_id = :transferId")
    suspend fun delete(hostId: String, sessionId: String, transferId: String)

    @Query("DELETE FROM dsh_generic_file_transfers WHERE host_id = :hostId AND session_id = :sessionId AND state IN ('COMPLETED', 'SKIPPED', 'CANCELLED')")
    suspend fun clearCompleted(hostId: String, sessionId: String)

    @Query("DELETE FROM dsh_generic_file_transfers WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)
}

@Dao
interface DshFileBrowserLocationDao {
    @Query("SELECT * FROM dsh_file_browser_locations WHERE host_id = :hostId AND workspace_id = :workspaceId LIMIT 1")
    suspend fun get(hostId: String, workspaceId: String): DshFileBrowserLocationEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(location: DshFileBrowserLocationEntity)

    @Query("DELETE FROM dsh_file_browser_locations WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)
}

@Dao
interface DshSessionSyncStateDao {
    @Query("SELECT * FROM dsh_session_sync_state WHERE host_id = :hostId AND session_id = :sessionId LIMIT 1")
    suspend fun get(hostId: String, sessionId: String): DshSessionSyncStateEntity?

    @Query("SELECT * FROM dsh_session_sync_state WHERE host_id = :hostId ORDER BY updated_at DESC")
    suspend fun getForHost(hostId: String): List<DshSessionSyncStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: DshSessionSyncStateEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(states: List<DshSessionSyncStateEntity>)

    @Query("DELETE FROM dsh_session_sync_state WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: String)

    @Query("DELETE FROM dsh_session_sync_state WHERE host_id = :hostId AND session_id = :sessionId")
    suspend fun delete(hostId: String, sessionId: String)
}
