package com.dsh.t.remote.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/** Persisted state for the project tree. There is exactly one row (id = 1). */
@Entity(tableName = "dsh_ui_state")
data class DshUiSnapshotEntity(
    @androidx.room.PrimaryKey val id: Int = 1,
    @ColumnInfo(name = "selected_host_id") val selectedHostId: String? = null,
    @ColumnInfo(name = "expanded_host_id") val expandedHostId: String? = null,
    @ColumnInfo(name = "expanded_workspace_id") val expandedWorkspaceId: String? = null,
    @ColumnInfo(name = "sort_mode") val sortMode: String = DshSortMode.RECENT.name,
    @ColumnInfo(name = "scroll_anchor") val scrollAnchor: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

/** Offline project metadata scoped by the DSH host identity. */
@Entity(
    tableName = "dsh_workspace_summaries",
    primaryKeys = ["host_id", "workspace_id"],
    indices = [
        Index(value = ["host_id", "updated_at"]),
        Index(value = ["host_id", "path"]),
    ],
)
data class DshWorkspaceSummaryEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String,
    val title: String,
    val path: String,
    @ColumnInfo(name = "session_ids_json") val sessionIdsJson: String,
    @ColumnInfo(name = "created_at") val createdAt: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
    @ColumnInfo(name = "raw_json_ref") val rawJsonRef: String? = null,
    @ColumnInfo(name = "last_seen_at") val lastSeenAt: Long = 0L,
)

/** Offline session metadata scoped by host and raw DSH session ID. */
@Entity(
    tableName = "dsh_session_summaries",
    primaryKeys = ["host_id", "session_id"],
    indices = [
        Index(value = ["host_id", "workspace_id", "updated_at"]),
        Index(value = ["host_id", "updated_at"]),
    ],
)
data class DshSessionSummaryEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String? = null,
    val title: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
    val running: Boolean = false,
    val blank: Boolean = false,
    val archived: Boolean = false,
    @ColumnInfo(name = "parent_session_id") val parentSessionId: String? = null,
    val cwd: String? = null,
    @ColumnInfo(name = "agent_preset") val agentPreset: String? = null,
    @ColumnInfo(name = "raw_json_ref") val rawJsonRef: String? = null,
    @ColumnInfo(name = "last_seen_at") val lastSeenAt: Long = 0L,
)

/** One encrypted, paginated history response for a host/session pair. */
@Entity(
    tableName = "dsh_history_pages",
    primaryKeys = ["host_id", "session_id", "page_key"],
    indices = [Index(value = ["host_id", "session_id", "fetched_at"])],
)
data class DshHistoryPageEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "page_key") val pageKey: String,
    @ColumnInfo(name = "before_seq") val beforeSeq: Long? = null,
    @ColumnInfo(name = "has_more") val hasMore: Boolean = false,
    @ColumnInfo(name = "entries_ref") val entriesRef: String,
    @ColumnInfo(name = "projections_ref") val projectionsRef: String? = null,
    @ColumnInfo(name = "fetched_at") val fetchedAt: Long = 0L,
)

/** Encrypted draft payload for one host/session pair. */
@Entity(
    tableName = "dsh_session_drafts",
    primaryKeys = ["host_id", "session_id"],
    indices = [Index(value = ["host_id", "updated_at"])],
)
data class DshSessionDraftEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "payload_ref") val payloadRef: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

/** Upload metadata is small; the recoverable content URI and server path live encrypted in payloadRef. */
@Entity(
    tableName = "dsh_file_uploads",
    primaryKeys = ["host_id", "session_id", "transfer_id"],
    indices = [
        Index(value = ["host_id", "session_id", "updated_at"]),
        Index(value = ["host_id", "state", "updated_at"]),
        Index(value = ["host_id", "session_id", "server_upload_id"]),
    ],
)
data class DshFileUploadEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "transfer_id") val transferId: String,
    @ColumnInfo(name = "server_upload_id") val serverUploadId: String? = null,
    @ColumnInfo(name = "payload_ref") val payloadRef: String,
    val state: String,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long,
    @ColumnInfo(name = "confirmed_offset") val confirmedOffset: Long = 0L,
    @ColumnInfo(name = "created_at") val createdAt: Long = 0L,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

/** Generic phone/remote transfer progress; sensitive names and paths live in [payloadRef]. */
@Entity(
    tableName = "dsh_generic_file_transfers",
    primaryKeys = ["host_id", "session_id", "transfer_id"],
    indices = [
        Index(value = ["host_id", "state", "updated_at"]),
        Index(value = ["host_id", "session_id", "batch_id"]),
    ],
)
data class DshGenericFileTransferEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "transfer_id") val transferId: String,
    @ColumnInfo(name = "batch_id") val batchId: String,
    val direction: String,
    @ColumnInfo(name = "server_transfer_id") val serverTransferId: String? = null,
    @ColumnInfo(name = "payload_ref") val payloadRef: String,
    val state: String,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long,
    @ColumnInfo(name = "confirmed_offset") val confirmedOffset: Long = 0L,
    @ColumnInfo(name = "created_at") val createdAt: Long = 0L,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

/** Last authorized phone tree and remote location for one Host/workspace pair. */
@Entity(
    tableName = "dsh_file_browser_locations",
    primaryKeys = ["host_id", "workspace_id"],
    indices = [Index(value = ["host_id", "updated_at"])],
)
data class DshFileBrowserLocationEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "workspace_id") val workspaceId: String,
    @ColumnInfo(name = "payload_ref") val payloadRef: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)

/** Durable ordering and notification cursor for one Host-scoped session. */
@Entity(
    tableName = "dsh_session_sync_state",
    primaryKeys = ["host_id", "session_id"],
    indices = [Index(value = ["host_id", "history_complete", "updated_at"])],
)
data class DshSessionSyncStateEntity(
    @ColumnInfo(name = "host_id") val hostId: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "last_applied_seq") val lastAppliedSeq: Long = -1L,
    @ColumnInfo(name = "last_known_server_seq") val lastKnownServerSeq: Long = -1L,
    @ColumnInfo(name = "oldest_cached_seq") val oldestCachedSeq: Long? = null,
    @ColumnInfo(name = "history_complete") val historyComplete: Boolean = false,
    val generation: Long = 0L,
    @ColumnInfo(name = "snapshot_id") val snapshotId: String? = null,
    @ColumnInfo(name = "baseline_seq") val baselineSeq: Long = -1L,
    @ColumnInfo(name = "baseline_established") val baselineEstablished: Boolean = false,
    @ColumnInfo(name = "last_notified_seq") val lastNotifiedSeq: Long = -1L,
    @ColumnInfo(name = "last_notified_kind") val lastNotifiedKind: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0L,
)
