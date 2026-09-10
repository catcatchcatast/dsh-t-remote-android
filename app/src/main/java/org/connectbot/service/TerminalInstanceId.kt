/*
 * DSH T-remote: stable in-process terminal identity.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.service

import java.util.UUID

/** A PTY identity that is valid only while the owning app process is alive. */
@JvmInline
value class TerminalInstanceId(val value: String) {
    init {
        require(value.isNotBlank()) { "terminal instance ID must not be blank" }
    }

    companion object {
        fun create(): TerminalInstanceId = TerminalInstanceId(UUID.randomUUID().toString())
    }
}
