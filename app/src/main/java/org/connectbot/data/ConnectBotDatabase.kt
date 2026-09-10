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

package org.connectbot.data

import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.DeleteColumn
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.dsh.t.remote.data.DshFileBrowserLocationDao
import com.dsh.t.remote.data.DshFileBrowserLocationEntity
import com.dsh.t.remote.data.DshFileUploadDao
import com.dsh.t.remote.data.DshFileUploadEntity
import com.dsh.t.remote.data.DshGenericFileTransferDao
import com.dsh.t.remote.data.DshGenericFileTransferEntity
import com.dsh.t.remote.data.DshHistoryPageDao
import com.dsh.t.remote.data.DshHistoryPageEntity
import com.dsh.t.remote.data.DshSessionDraftDao
import com.dsh.t.remote.data.DshSessionDraftEntity
import com.dsh.t.remote.data.DshSessionSummaryDao
import com.dsh.t.remote.data.DshSessionSummaryEntity
import com.dsh.t.remote.data.DshSessionSyncStateDao
import com.dsh.t.remote.data.DshSessionSyncStateEntity
import com.dsh.t.remote.data.DshUiSnapshotDao
import com.dsh.t.remote.data.DshUiSnapshotEntity
import com.dsh.t.remote.data.DshWorkspaceSummaryDao
import com.dsh.t.remote.data.DshWorkspaceSummaryEntity
import com.dsh.t.remote.data.HostDiagnosticDao
import com.dsh.t.remote.data.HostDiagnosticEntity
import org.connectbot.data.dao.ColorSchemeDao
import org.connectbot.data.dao.HostDao
import org.connectbot.data.dao.KnownHostDao
import org.connectbot.data.dao.PortForwardDao
import org.connectbot.data.dao.ProfileDao
import org.connectbot.data.dao.PubkeyDao
import org.connectbot.data.entity.ColorPalette
import org.connectbot.data.entity.ColorScheme
import org.connectbot.data.entity.Host
import org.connectbot.data.entity.KnownHost
import org.connectbot.data.entity.PortForward
import org.connectbot.data.entity.Profile
import org.connectbot.data.entity.Pubkey

/**
 * ConnectBot Room database.
 *
 * This database contains all the tables needed to run ConnectBot:
 * - hosts: SSH/Telnet connection configurations
 * - pubkeys: SSH key pairs with security-conscious backup controls
 * - port_forwards: SSH port forwarding rules
 * - known_hosts: SSH host key verification data
 * - color_schemes: Terminal color scheme metadata
 * - color_palette: Terminal color overrides
 * - profiles: Terminal profile configurations
 *
 * Migration Strategy:
 * - Version 1: Initial Room schema (migrated from HostDatabase v27 + PubkeyDatabase v2)
 * - Version 2: Added jump_host_id column for ProxyJump support (AutoMigration)
 * - Version 3: Added unique index on known_hosts (hostname, port) (AutoMigration)
 * - Version 4: Changed known_hosts index to (host_id, host_key) (AutoMigration)
 * - Version 5: Added profiles table and profile_id column to hosts (manual migration)
 * - Version 6: Added force_size_rows and force_size_columns to profiles (AutoMigration)
 * - Version 7: Added ip_version column to hosts for IP version preference (AutoMigration)
 * - Version 8: Current schema after the IP-version migration
 * - Version 9: Added DSH remote route, service, restore, surface, and stable web-port fields
 *   to hosts (AutoMigration)
 * - Version 10: Removed the retired embedded-web surface and stable web-port fields
 * - Version 11: Added native DSH project/session summaries, encrypted history-page references,
 *   UI tree state and per-session draft references
 * - Version 12: Added sanitized per-Host diagnostic summaries
 * - Version 13: Added per-session synchronization cursors and per-Host background sync control
 * - Future versions: Use Room AutoMigration when possible for simple schema changes
 *
 * Security Considerations:
 * - Pubkeys table supports per-key backup control via allowBackup field
 * - Custom BackupAgent filters pubkeys during backup/restore operations
 */
@Database(
    entities = [
        Host::class,
        Pubkey::class,
        PortForward::class,
        KnownHost::class,
        ColorScheme::class,
        ColorPalette::class,
        Profile::class,
        DshUiSnapshotEntity::class,
        DshWorkspaceSummaryEntity::class,
        DshSessionSummaryEntity::class,
        DshHistoryPageEntity::class,
        DshSessionDraftEntity::class,
        DshFileUploadEntity::class,
        DshGenericFileTransferEntity::class,
        DshFileBrowserLocationEntity::class,
        HostDiagnosticEntity::class,
        DshSessionSyncStateEntity::class,
    ],
    version = 16,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2),
        AutoMigration(from = 2, to = 4),
        AutoMigration(from = 3, to = 4),
        AutoMigration(from = 5, to = 6),
        AutoMigration(from = 6, to = 7),
        AutoMigration(from = 7, to = 8),
        AutoMigration(from = 8, to = 9),
        AutoMigration(from = 9, to = 10, spec = ConnectBotDatabase.RemoveWebSurfaceFields::class),
        AutoMigration(from = 10, to = 11),
        AutoMigration(from = 11, to = 12),
        AutoMigration(from = 12, to = 13),
        AutoMigration(from = 15, to = 16),
    ],
)
@TypeConverters(Converters::class)
abstract class ConnectBotDatabase : RoomDatabase() {
    abstract fun hostDao(): HostDao
    abstract fun pubkeyDao(): PubkeyDao
    abstract fun portForwardDao(): PortForwardDao
    abstract fun knownHostDao(): KnownHostDao
    abstract fun colorSchemeDao(): ColorSchemeDao
    abstract fun profileDao(): ProfileDao
    abstract fun dshUiSnapshotDao(): DshUiSnapshotDao
    abstract fun dshWorkspaceSummaryDao(): DshWorkspaceSummaryDao
    abstract fun dshSessionSummaryDao(): DshSessionSummaryDao
    abstract fun dshHistoryPageDao(): DshHistoryPageDao
    abstract fun dshSessionDraftDao(): DshSessionDraftDao
    abstract fun dshFileUploadDao(): DshFileUploadDao
    abstract fun dshGenericFileTransferDao(): DshGenericFileTransferDao
    abstract fun dshFileBrowserLocationDao(): DshFileBrowserLocationDao
    abstract fun hostDiagnosticDao(): HostDiagnosticDao
    abstract fun dshSessionSyncStateDao(): DshSessionSyncStateDao

    companion object {
        /**
         * Current database schema version.
         * This is also used for JSON export/import versioning.
         */
        const val SCHEMA_VERSION = 16

        /** Version 15 adds durable resumable file uploads, scoped by Host and session. */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `dsh_file_uploads` (
                        `host_id` TEXT NOT NULL,
                        `session_id` TEXT NOT NULL,
                        `transfer_id` TEXT NOT NULL,
                        `server_upload_id` TEXT,
                        `payload_ref` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `total_bytes` INTEGER NOT NULL,
                        `confirmed_offset` INTEGER NOT NULL,
                        `created_at` INTEGER NOT NULL,
                        `updated_at` INTEGER NOT NULL,
                        PRIMARY KEY(`host_id`, `session_id`, `transfer_id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_dsh_file_uploads_host_id_session_id_updated_at` " +
                        "ON `dsh_file_uploads` (`host_id`, `session_id`, `updated_at`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_dsh_file_uploads_host_id_state_updated_at` " +
                        "ON `dsh_file_uploads` (`host_id`, `state`, `updated_at`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_dsh_file_uploads_host_id_session_id_server_upload_id` " +
                        "ON `dsh_file_uploads` (`host_id`, `session_id`, `server_upload_id`)",
                )
            }
        }

        /**
         * Version 14 invalidates history-completeness claims written before the native client
         * distinguished an authoritative paged baseline from a sparse live-event cache. The
         * encrypted history itself is deliberately retained for immediate offline display; the
         * selected online conversation will verify and repair it from session.history.
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "UPDATE dsh_session_sync_state " +
                        "SET history_complete = 0, oldest_cached_seq = NULL",
                )
            }
        }

        /**
         * Migration from version 4 to 5: Add profiles table and profile_id to hosts.
         * Also creates profiles from existing host settings and migrates hosts to use them.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Create profiles table
                // Note: No foreign key to color_schemes because built-in color schemes use negative IDs
                // and are virtual (not stored in the database). Only custom schemes have positive IDs.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `profiles` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `name` TEXT NOT NULL,
                        `icon_color` TEXT,
                        `color_scheme_id` INTEGER NOT NULL DEFAULT -1,
                        `font_family` TEXT,
                        `font_size` INTEGER NOT NULL DEFAULT 10,
                        `del_key` TEXT NOT NULL DEFAULT 'del',
                        `encoding` TEXT NOT NULL DEFAULT 'UTF-8',
                        `emulation` TEXT NOT NULL DEFAULT 'xterm-256color'
                    )
                    """.trimIndent(),
                )

                // Create index on profile name
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_profiles_name` ON `profiles` (`name`)")

                // Insert default profile with color_scheme_id = -1 (Default built-in scheme)
                db.execSQL(
                    """
                    INSERT INTO `profiles` (`id`, `name`, `color_scheme_id`, `font_family`, `font_size`, `del_key`, `encoding`, `emulation`)
                    VALUES (1, 'Default', -1, NULL, 10, 'del', 'UTF-8', 'xterm-256color')
                    """.trimIndent(),
                )

                // Create profiles from unique host settings combinations
                // Use a data class key: (color_scheme_id, font_size, del_key, encoding)
                // This groups hosts with identical terminal settings into shared profiles
                db.execSQL(
                    """
                    CREATE TEMP TABLE temp_profile_settings AS
                    SELECT DISTINCT color_scheme_id, font_size, del_key, encoding
                    FROM hosts
                    WHERE NOT (color_scheme_id = 1 AND font_size = 10 AND del_key = 'DEL' AND encoding = 'UTF-8')
                    """.trimIndent(),
                )

                db.execSQL(
                    """
                    INSERT INTO `profiles` (`name`, `color_scheme_id`, `font_size`, `del_key`, `encoding`)
                    SELECT
                        'Migrated Profile ' || ROWID,
                        color_scheme_id,
                        font_size,
                        del_key,
                        encoding
                    FROM temp_profile_settings
                    """.trimIndent(),
                )

                db.execSQL("DROP TABLE temp_profile_settings")

                // Recreate hosts table without the old columns (encoding, font_size, color_scheme_id, del_key, font_family)
                // and add profile_id column. SQLite doesn't support DROP COLUMN before 3.35.0,
                // so we need to recreate the table.

                // Create new hosts table with correct schema
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `hosts_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `nickname` TEXT NOT NULL,
                        `protocol` TEXT NOT NULL,
                        `username` TEXT NOT NULL,
                        `hostname` TEXT NOT NULL,
                        `port` INTEGER NOT NULL,
                        `host_key_algo` TEXT,
                        `last_connect` INTEGER NOT NULL,
                        `color` TEXT,
                        `use_keys` INTEGER NOT NULL,
                        `use_auth_agent` TEXT,
                        `post_login` TEXT,
                        `pubkey_id` INTEGER NOT NULL,
                        `want_session` INTEGER NOT NULL,
                        `compression` INTEGER NOT NULL,
                        `stay_connected` INTEGER NOT NULL,
                        `quick_disconnect` INTEGER NOT NULL,
                        `scrollback_lines` INTEGER NOT NULL,
                        `use_ctrl_alt_as_meta_key` INTEGER NOT NULL,
                        `jump_host_id` INTEGER,
                        `profile_id` INTEGER
                    )
                    """.trimIndent(),
                )

                // Copy data from old table to new table, mapping old columns to profile_id
                db.execSQL(
                    """
                    INSERT INTO `hosts_new` (
                        `id`, `nickname`, `protocol`, `username`, `hostname`, `port`,
                        `host_key_algo`, `last_connect`, `color`, `use_keys`, `use_auth_agent`,
                        `post_login`, `pubkey_id`, `want_session`, `compression`, `stay_connected`,
                        `quick_disconnect`, `scrollback_lines`, `use_ctrl_alt_as_meta_key`,
                        `jump_host_id`, `profile_id`
                    )
                    SELECT
                        h.id, h.nickname, h.protocol, h.username, h.hostname, h.port,
                        h.host_key_algo, h.last_connect, h.color, h.use_keys, h.use_auth_agent,
                        h.post_login, h.pubkey_id, h.want_session, h.compression, h.stay_connected,
                        h.quick_disconnect, h.scrollback_lines, h.use_ctrl_alt_as_meta_key,
                        h.jump_host_id,
                        COALESCE((
                            SELECT p.id FROM profiles p
                            WHERE p.color_scheme_id = h.color_scheme_id
                              AND p.font_size = h.font_size
                              AND p.del_key = h.del_key
                              AND p.encoding = h.encoding
                            LIMIT 1
                        ), 1) as profile_id
                    FROM hosts h
                    """.trimIndent(),
                )

                // Drop old table
                db.execSQL("DROP TABLE `hosts`")

                // Rename new table to hosts
                db.execSQL("ALTER TABLE `hosts_new` RENAME TO `hosts`")

                // Recreate indices
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_hosts_nickname` ON `hosts` (`nickname`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_hosts_protocol_username_hostname_port` ON `hosts` (`protocol`, `username`, `hostname`, `port`)")
            }
        }
    }

    @DeleteColumn(tableName = "hosts", columnName = "dsh_surface_mode")
    @DeleteColumn(tableName = "hosts", columnName = "stable_web_port")
    class RemoveWebSurfaceFields : androidx.room.migration.AutoMigrationSpec
}
