/*
 * DSH T-remote: SSH bridge roles.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.service

/** Distinguishes user-visible PTYs from background and diagnostic SSH transports. */
enum class TerminalBridgeRole {
    INTERACTIVE_PTY,
    DSH_CONTROL,
    DIAGNOSTIC,
}
