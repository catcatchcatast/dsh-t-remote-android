/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.service

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.UUID

class TerminalInstanceIdTest {
    @Test
    fun create_producesUniqueUuidBackedProcessIds() {
        val ids = List(100) { TerminalInstanceId.create() }

        assertEquals(ids.size, ids.map { it.value }.toSet().size)
        ids.forEach { UUID.fromString(it.value) }
    }
}
