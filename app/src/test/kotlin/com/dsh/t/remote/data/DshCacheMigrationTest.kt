package com.dsh.t.remote.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.Host
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Verifies the generated DSH cache/diagnostic migrations preserve ConnectBot data. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class DshCacheMigrationTest {
    @Test
    fun v10ToV11PreservesExistingHostsAndCreatesNativeCacheTables() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)

        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        val hostId = current.hostDao().insert(
            Host(
                nickname = "legacy-host",
                hostname = "legacy.example",
                username = "user",
            ),
        )
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            listOf(
                "dsh_session_drafts",
                "dsh_history_pages",
                "dsh_session_summaries",
                "dsh_workspace_summaries",
                "dsh_ui_state",
                "host_diagnostics",
                "dsh_session_sync_state",
            ).forEach { table -> database.execSQL("DROP TABLE $table") }
            downgradeHostsToV12(database)
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '07fab83dfaaba0a8f47dc32e012f4992' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 10")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(migrated.hostDao().getById(hostId)?.nickname).isEqualTo("legacy-host")
            assertThat(migrated.dshUiSnapshotDao().get()).isNull()
            assertThat(migrated.dshWorkspaceSummaryDao().getForHost("legacy-host")).isEmpty()
            assertThat(ConnectBotDatabase.SCHEMA_VERSION).isEqualTo(16)
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    @Test
    fun v11ToV12PreservesHostsAndCreatesSanitizedDiagnosticTable() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)
        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        val hostId = current.hostDao().insert(Host(nickname = "diagnostic-host", hostname = "host", username = "user"))
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("DROP TABLE host_diagnostics")
            database.execSQL("DROP TABLE dsh_session_sync_state")
            downgradeHostsToV12(database)
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '678fecbe4752a2a2ba93ebb0ee8f8524' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 11")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(migrated.hostDao().getById(hostId)?.nickname).isEqualTo("diagnostic-host")
            migrated.hostDiagnosticDao().upsert(
                HostDiagnosticEntity(hostId, "NETWORK", "SUCCESS", "network_validated_1", 123L, 4L),
            )
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    @Test
    fun v12ToV13EnablesBackgroundSyncAndCreatesDurableSessionCursors() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)
        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        val hostId = current.hostDao().insert(Host(nickname = "sync-host", hostname = "host", username = "user"))
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("DROP TABLE dsh_session_sync_state")
            downgradeHostsToV12(database)
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '9352f2e7a85073f7a2b2688c162a7d81' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 12")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(migrated.hostDao().getById(hostId)?.dshBackgroundSync).isTrue()
            migrated.dshSessionSyncStateDao().upsert(
                DshSessionSyncStateEntity(
                    hostId = hostId.toString(),
                    sessionId = "same-session",
                    baselineSeq = 9,
                    baselineEstablished = true,
                ),
            )
            assertThat(migrated.dshSessionSyncStateDao().get(hostId.toString(), "same-session")?.baselineSeq)
                .isEqualTo(9)
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    @Test
    fun v13ToV14RetainsHistoryButInvalidatesLegacyCompletenessClaim() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)

        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        current.dshSessionSyncStateDao().upsert(
            DshSessionSyncStateEntity(
                hostId = "host-a",
                sessionId = "session-a",
                lastAppliedSeq = 5618,
                lastKnownServerSeq = 5618,
                oldestCachedSeq = 0,
                historyComplete = true,
                baselineEstablished = true,
            ),
        )
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '4feeb92e4d232a2e7cc964aed7354b20' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 13")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            val state = migrated.dshSessionSyncStateDao().get("host-a", "session-a")
            assertThat(state?.historyComplete).isFalse()
            assertThat(state?.oldestCachedSeq).isNull()
            assertThat(state?.lastAppliedSeq).isEqualTo(5618)
            assertThat(state?.lastKnownServerSeq).isEqualTo(5618)
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    @Test
    fun v14ToV15CreatesDurableFileUploadTableWithoutTouchingExistingSessionState() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)
        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        current.dshSessionSyncStateDao().upsert(
            DshSessionSyncStateEntity(hostId = "host-a", sessionId = "session-a", lastAppliedSeq = 9),
        )
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("DROP TABLE dsh_file_uploads")
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '4feeb92e4d232a2e7cc964aed7354b20' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 14")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            migrated.dshFileUploadDao().upsert(
                DshFileUploadEntity(
                    hostId = "host-a",
                    sessionId = "session-a",
                    transferId = "transfer-a",
                    payloadRef = "encrypted-ref",
                    state = DshFileUploadState.PAUSED.name,
                    totalBytes = 10,
                    confirmedOffset = 4,
                ),
            )
            assertThat(migrated.dshFileUploadDao().get("host-a", "session-a", "transfer-a")?.confirmedOffset)
                .isEqualTo(4)
            assertThat(migrated.dshSessionSyncStateDao().get("host-a", "session-a")?.lastAppliedSeq)
                .isEqualTo(9)
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    @Test
    fun v15ToV16CreatesBrowserTransferTablesAndPreservesExistingUploadState() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(DATABASE_NAME)
        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        current.dshSessionSyncStateDao().upsert(
            DshSessionSyncStateEntity(hostId = "host-v15", sessionId = "session-v15", lastAppliedSeq = 17),
        )
        current.dshFileUploadDao().upsert(
            DshFileUploadEntity(
                hostId = "host-v15",
                sessionId = "session-v15",
                transferId = "upload-v15",
                payloadRef = "encrypted-ref",
                state = DshFileUploadState.PAUSED.name,
                totalBytes = 100,
                confirmedOffset = 20,
            ),
        )
        current.close()

        val file = context.getDatabasePath(DATABASE_NAME)
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("DROP TABLE dsh_generic_file_transfers")
            database.execSQL("DROP TABLE dsh_file_browser_locations")
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '49a3c97a137456da8bcf34b83be33a27' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 15")
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        try {
            assertThat(ConnectBotDatabase.SCHEMA_VERSION).isEqualTo(16)
            assertThat(migrated.dshFileUploadDao().get("host-v15", "session-v15", "upload-v15")?.confirmedOffset)
                .isEqualTo(20)
            assertThat(migrated.dshSessionSyncStateDao().get("host-v15", "session-v15")?.lastAppliedSeq)
                .isEqualTo(17)
            val database = migrated.openHelper.writableDatabase
            assertThat(database.query("SELECT name FROM sqlite_master WHERE name = 'dsh_generic_file_transfers'").use { it.count })
                .isEqualTo(1)
            assertThat(database.query("SELECT name FROM sqlite_master WHERE name = 'dsh_file_browser_locations'").use { it.count })
                .isEqualTo(1)
        } finally {
            migrated.close()
            context.deleteDatabase(DATABASE_NAME)
        }
    }

    private fun downgradeHostsToV12(database: SQLiteDatabase) {
        val columns = """
            id,nickname,protocol,username,hostname,port,host_key_algo,last_connect,color,use_keys,
            use_auth_agent,post_login,pubkey_id,want_session,compression,stay_connected,quick_disconnect,
            scrollback_lines,use_ctrl_alt_as_meta_key,jump_host_id,profile_id,ip_version,route_kind,
            tailnet_peer_stable_id,dsh_port,terminal_restore
        """.trimIndent().replace("\n", "")
        database.execSQL(
            """
            CREATE TABLE hosts_v12 (
                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                nickname TEXT NOT NULL,
                protocol TEXT NOT NULL,
                username TEXT NOT NULL,
                hostname TEXT NOT NULL,
                port INTEGER NOT NULL,
                host_key_algo TEXT,
                last_connect INTEGER NOT NULL,
                color TEXT,
                use_keys INTEGER NOT NULL,
                use_auth_agent TEXT,
                post_login TEXT,
                pubkey_id INTEGER NOT NULL,
                want_session INTEGER NOT NULL,
                compression INTEGER NOT NULL,
                stay_connected INTEGER NOT NULL,
                quick_disconnect INTEGER NOT NULL,
                scrollback_lines INTEGER NOT NULL,
                use_ctrl_alt_as_meta_key INTEGER NOT NULL,
                jump_host_id INTEGER,
                profile_id INTEGER,
                ip_version TEXT NOT NULL DEFAULT 'IPV4_AND_IPV6',
                route_kind TEXT NOT NULL DEFAULT 'DIRECT',
                tailnet_peer_stable_id TEXT,
                dsh_port INTEGER NOT NULL DEFAULT 3080,
                terminal_restore TEXT NOT NULL DEFAULT 'SHELL'
            )
            """.trimIndent(),
        )
        database.execSQL("INSERT INTO hosts_v12 ($columns) SELECT $columns FROM hosts")
        database.execSQL("DROP TABLE hosts")
        database.execSQL("ALTER TABLE hosts_v12 RENAME TO hosts")
        database.execSQL("CREATE UNIQUE INDEX index_hosts_nickname ON hosts (nickname)")
        database.execSQL(
            "CREATE INDEX index_hosts_protocol_username_hostname_port ON hosts (protocol, username, hostname, port)",
        )
    }

    private companion object {
        const val DATABASE_NAME = "dsh_cache_migration_test.db"
    }
}
