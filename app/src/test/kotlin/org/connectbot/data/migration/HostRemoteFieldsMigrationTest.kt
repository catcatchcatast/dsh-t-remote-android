/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.data.migration

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.assertj.core.api.Assertions.assertThat
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.Host
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Verifies that pre-DSH host rows receive native-only defaults through the current schema. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class HostRemoteFieldsMigrationTest {
    @Test
    fun migrate8ToCurrentPreservesHostsAndAddsDshDefaults() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        context.deleteDatabase(DATABASE_NAME)

        // Create a complete current database first. This keeps the fixture focused on the
        // 8 -> 9 change instead of duplicating every unrelated Room table in test SQL.
        val current = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        current.openHelper.writableDatabase
        current.close()

        val databaseFile = context.getDatabasePath(DATABASE_NAME)
        val database = SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            database.execSQL(
                """
                INSERT INTO hosts (
                    id, nickname, protocol, username, hostname, port, host_key_algo, last_connect,
                    color, use_keys, use_auth_agent, post_login, pubkey_id, want_session, compression,
                    stay_connected, quick_disconnect, scrollback_lines, use_ctrl_alt_as_meta_key,
                    jump_host_id, profile_id, ip_version
                ) VALUES (
                    42, 'legacy-host', 'ssh', 'user', 'legacy.example', 22, NULL, 1234,
                    NULL, 1, 'no', NULL, -1, 1, 0,
                    0, 0, 140, 0,
                    NULL, 1, 'IPV4_AND_IPV6'
                )
                """.trimIndent(),
            )

            // Robolectric's native SQLite does not support DROP COLUMN, so recreate only the
            // hosts table from the exported v8 schema while leaving unrelated tables untouched.
            database.execSQL(
                """
                CREATE TABLE hosts_v8 (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, nickname TEXT NOT NULL,
                    protocol TEXT NOT NULL, username TEXT NOT NULL, hostname TEXT NOT NULL,
                    port INTEGER NOT NULL, host_key_algo TEXT, last_connect INTEGER NOT NULL,
                    color TEXT, use_keys INTEGER NOT NULL, use_auth_agent TEXT, post_login TEXT,
                    pubkey_id INTEGER NOT NULL, want_session INTEGER NOT NULL,
                    compression INTEGER NOT NULL, stay_connected INTEGER NOT NULL,
                    quick_disconnect INTEGER NOT NULL, scrollback_lines INTEGER NOT NULL,
                    use_ctrl_alt_as_meta_key INTEGER NOT NULL, jump_host_id INTEGER,
                    profile_id INTEGER, ip_version TEXT NOT NULL DEFAULT 'IPV4_AND_IPV6'
                )
                """.trimIndent(),
            )
            database.execSQL(
                """
                INSERT INTO hosts_v8
                SELECT id, nickname, protocol, username, hostname, port, host_key_algo,
                       last_connect, color, use_keys, use_auth_agent, post_login, pubkey_id,
                       want_session, compression, stay_connected, quick_disconnect,
                       scrollback_lines, use_ctrl_alt_as_meta_key, jump_host_id, profile_id,
                       ip_version
                FROM hosts
                """.trimIndent(),
            )
            database.execSQL("DROP TABLE hosts")
            database.execSQL("ALTER TABLE hosts_v8 RENAME TO hosts")
            database.execSQL("CREATE UNIQUE INDEX index_hosts_nickname ON hosts (nickname)")
            database.execSQL(
                "CREATE INDEX index_hosts_protocol_username_hostname_port " +
                    "ON hosts (protocol, username, hostname, port)",
            )
            database.execSQL(
                "UPDATE room_master_table SET identity_hash = '3dd66ef6dec7a4c65032de20d68c1d13' WHERE id = 42",
            )
            database.execSQL("PRAGMA user_version = 8")
        } finally {
            database.close()
        }

        val migrated = Room.databaseBuilder(context, ConnectBotDatabase::class.java, DATABASE_NAME)
            .addMigrations(ConnectBotDatabase.MIGRATION_13_14, ConnectBotDatabase.MIGRATION_14_15)
            .allowMainThreadQueries()
            .build()
        migrated.query(
            SimpleSQLiteQuery(
                """
            SELECT nickname, route_kind, tailnet_peer_stable_id, dsh_port,
                   terminal_restore
            FROM hosts WHERE id = 42
                """.trimIndent(),
            ),
        ).use { cursor ->
            assertThat(cursor.moveToFirst()).isTrue()
            assertThat(cursor.getString(cursor.getColumnIndexOrThrow("nickname"))).isEqualTo("legacy-host")
            assertThat(cursor.getString(cursor.getColumnIndexOrThrow("route_kind")))
                .isEqualTo(Host.ROUTE_DIRECT)
            assertThat(cursor.isNull(cursor.getColumnIndexOrThrow("tailnet_peer_stable_id"))).isTrue()
            assertThat(cursor.getInt(cursor.getColumnIndexOrThrow("dsh_port"))).isEqualTo(3080)
            assertThat(cursor.getString(cursor.getColumnIndexOrThrow("terminal_restore")))
                .isEqualTo(Host.TERMINAL_RESTORE_SHELL)
        }
        migrated.query(SimpleSQLiteQuery("PRAGMA table_info(hosts)")).use { cursor ->
            val names = buildList {
                while (cursor.moveToNext()) add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            assertThat(names).doesNotContain("dsh_surface_mode", "stable_web_port")
        }
        migrated.close()
    }

    @Test
    fun schemaVersionMatchesExportSchemaVersion() {
        assertThat(ConnectBotDatabase.SCHEMA_VERSION).isEqualTo(16)
    }

    private companion object {
        const val DATABASE_NAME = "host_remote_fields_migration.db"
    }
}
