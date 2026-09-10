/*
 * DSH T-remote: bounded reconnect policy for native Host runtimes.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.connection

/**
 * Keeps transient failures responsive without letting an offline Host continuously consume the
 * phone's SSH/Tailnet resources. A real network-restored event bypasses this delay in the runtime.
 */
object HostReconnectBackoff {
    private val foregroundDelaysMillis = longArrayOf(
        1_000L,
        2_000L,
        5_000L,
        10_000L,
        30_000L,
        60_000L,
        120_000L,
        300_000L,
    )

    private val backgroundDelaysMillis = longArrayOf(
        30_000L,
        60_000L,
        120_000L,
        300_000L,
    )

    fun delayMillis(attempt: Long, foreground: Boolean = true): Long {
        val delaysMillis = if (foreground) foregroundDelaysMillis else backgroundDelaysMillis
        val index = (attempt.coerceAtLeast(1L) - 1L)
            .coerceAtMost(delaysMillis.lastIndex.toLong())
            .toInt()
        return delaysMillis[index]
    }
}
