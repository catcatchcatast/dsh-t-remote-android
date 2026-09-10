/*
 * DSH T-remote: diagnostic persistence tests.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class HostDiagnosticRepositoryTest {
    @Test
    fun save_persistsOnlyAllowlistedCodeAndBoundedDuration() = runTest {
        val dao = RecordingDiagnosticDao()
        val repository = HostDiagnosticRepository(dao)

        repository.save(
            hostId = 4L,
            kind = HostDiagnosticKind.SSH,
            status = HostDiagnosticStatus.FAILED,
            code = "password=secret 192.0.2.10",
            checkedAt = 123L,
            durationMs = Long.MAX_VALUE,
        )

        assertEquals("diagnostic_failed", dao.last?.code)
        assertEquals(300_000L, dao.last?.durationMs)
    }

    @Test
    fun save_preservesKnownNetworkSummaryWithoutPersistingEndpoint() = runTest {
        val dao = RecordingDiagnosticDao()
        val repository = HostDiagnosticRepository(dao)

        repository.save(
            hostId = 7L,
            kind = HostDiagnosticKind.NETWORK,
            status = HostDiagnosticStatus.SUCCESS,
            code = "network_validated_1",
            checkedAt = 456L,
            durationMs = 9L,
        )

        assertEquals("network_validated_1", dao.last?.code)
        assertEquals(7L, dao.last?.hostId)
    }

    private class RecordingDiagnosticDao : HostDiagnosticDao {
        private val rows = MutableStateFlow<List<HostDiagnosticEntity>>(emptyList())
        var last: HostDiagnosticEntity? = null

        override fun observeAll(): Flow<List<HostDiagnosticEntity>> = rows

        override suspend fun upsert(entity: HostDiagnosticEntity) {
            last = entity
            rows.value = listOf(entity)
        }

        override suspend fun deleteForHost(hostId: Long) {
            rows.value = rows.value.filterNot { it.hostId == hostId }
        }
    }
}
