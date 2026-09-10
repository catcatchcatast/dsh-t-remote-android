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

package org.connectbot.data.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.test.runTest
import org.assertj.core.api.Assertions.assertThat
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.Host
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies that native DSH route settings round-trip through the hosts table. */
@RunWith(AndroidJUnit4::class)
class HostRemoteSettingsDaoTest {
    private lateinit var database: ConnectBotDatabase
    private lateinit var hostDao: HostDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, ConnectBotDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        hostDao = database.hostDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun tailnetAndDshSettingsRoundTrip() = runTest {
        val host = Host(
            nickname = "tailnet-server",
            username = "user",
            hostname = "100.64.0.10",
            routeKind = Host.ROUTE_TAILNET,
            tailnetPeerStableId = "peer-stable-id",
            dshPort = 3081,
            terminalRestore = Host.TERMINAL_RESTORE_TMUX,
        )

        val id = hostDao.insert(host)
        val restored = hostDao.getById(id)

        assertThat(restored).isNotNull
        assertThat(restored?.routeKind).isEqualTo(Host.ROUTE_TAILNET)
        assertThat(restored?.tailnetPeerStableId).isEqualTo("peer-stable-id")
        assertThat(restored?.dshPort).isEqualTo(3081)
        assertThat(restored?.terminalRestore).isEqualTo(Host.TERMINAL_RESTORE_TMUX)
    }
}
