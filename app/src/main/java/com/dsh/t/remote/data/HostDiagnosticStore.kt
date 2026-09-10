/*
 * DSH T-remote: sanitized persisted Host diagnostic summaries.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.Host
import javax.inject.Inject
import javax.inject.Singleton

enum class HostDiagnosticKind { NETWORK, TAILNET, SSH, DSH }

enum class HostDiagnosticStatus { SUCCESS, FAILED, ACTION_REQUIRED }

@Entity(
    tableName = "host_diagnostics",
    primaryKeys = ["host_id", "kind"],
    foreignKeys = [
        ForeignKey(
            entity = Host::class,
            parentColumns = ["id"],
            childColumns = ["host_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("host_id")],
)
data class HostDiagnosticEntity(
    @ColumnInfo(name = "host_id") val hostId: Long,
    val kind: String,
    val status: String,
    val code: String,
    @ColumnInfo(name = "checked_at") val checkedAt: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
)

@Dao
interface HostDiagnosticDao {
    @Query("SELECT * FROM host_diagnostics")
    fun observeAll(): Flow<List<HostDiagnosticEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: HostDiagnosticEntity)

    @Query("DELETE FROM host_diagnostics WHERE host_id = :hostId")
    suspend fun deleteForHost(hostId: Long)
}

@Singleton
class HostDiagnosticRepository @Inject constructor(
    private val dao: HostDiagnosticDao,
) {
    fun observeAll(): Flow<List<HostDiagnosticEntity>> = dao.observeAll()

    suspend fun save(
        hostId: Long,
        kind: HostDiagnosticKind,
        status: HostDiagnosticStatus,
        code: String,
        checkedAt: Long,
        durationMs: Long,
    ) {
        dao.upsert(
            HostDiagnosticEntity(
                hostId = hostId,
                kind = kind.name,
                status = status.name,
                code = sanitizeDiagnosticCode(code),
                checkedAt = checkedAt,
                durationMs = durationMs.coerceIn(0L, 300_000L),
            ),
        )
    }
}

internal fun sanitizeDiagnosticCode(code: String): String = when {
    code in SAFE_DIAGNOSTIC_CODES -> code
    NETWORK_VALIDATED_CODE.matches(code) -> code
    else -> "diagnostic_failed"
}

private val NETWORK_VALIDATED_CODE = Regex("network_validated_[0-9]{1,3}")

private val SAFE_DIAGNOSTIC_CODES = setOf(
    "network_unavailable",
    "network_not_validated",
    "tailnet_not_configured",
    "tailnet_consent_required",
    "tailnet_login_required",
    "tailnet_machine_auth_required",
    "tailnet_offline",
    "tailnet_peer_missing",
    "tailnet_peer_read_failed",
    "tailnet_peer_unavailable",
    "tailnet_peer_online",
    "tailnet_peer_offline",
    "host_missing",
    "unsupported_protocol",
    "interactive_auth_required",
    "ssh_disconnected",
    "ssh_timeout",
    "ssh_authenticated",
    "dsh_forward_failed",
    "dsh_compatible",
    "dsh_incompatible",
    "dsh_unavailable",
    "diagnostic_failed",
)
