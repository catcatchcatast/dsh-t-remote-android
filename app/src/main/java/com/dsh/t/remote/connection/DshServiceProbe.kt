/*
 * DSH T-remote: host.describe probing and launch classification.
 * Copyright 2026 Kenny Root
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

package com.dsh.t.remote.connection


import com.dsh.t.remote.model.DshHostDescription

/** A transport-neutral result of GET/POST host.describe over the fixed local forward. */
data class HostDescribeResponse(
    val statusCode: Int? = null,
    val description: DshHostDescription? = null,
    val bodyPreview: String? = null,
    val transportMessage: String? = null,
) {
    init {
        require(statusCode == null || statusCode in 100..599) { "statusCode must be a valid HTTP status" }
        require(description == null || statusCode in 200..299) {
            "a host description requires a successful HTTP status"
        }
    }

    val isTransportFailure: Boolean
        get() = statusCode == null
}

/** Injection seam for an HTTP client bound to one [DshLoopbackTarget]. */
fun interface HostDescribeProbe {
    suspend fun probe(target: DshLoopbackTarget, localPort: Int): HostDescribeResponse
}

/** Compatibility requirements for the native DSH surface. */
data class DshCompatibilityPolicy(
    val protocolVersion: Int = 2,
    // Native mode consumes the stable core API and does not require any browser-surface bridge.
    val requiredCapabilities: Set<String> = emptySet(),
    val supportedPlatforms: Set<String> = setOf("linux", "darwin", "win32"),
) {
    init {
        require(protocolVersion >= 1) { "protocolVersion must be positive" }
        require(requiredCapabilities.none { it.isBlank() }) { "capability names must not be blank" }
        require(supportedPlatforms.none { it.isBlank() }) { "platform names must not be blank" }
    }
}

/** Explicit probe classification; callers must not treat an arbitrary HTTP service as DSH. */
sealed interface DshProbeResult {
    data class Compatible(
        val target: DshLoopbackTarget,
        val description: DshHostDescription,
    ) : DshProbeResult

    data class Incompatible(
        val target: DshLoopbackTarget,
        val reason: String,
        val actualProtocolVersion: Int?,
        val missingCapabilities: Set<String>,
        val unsupportedPlatform: String? = null,
    ) : DshProbeResult

    data class NonDshService(
        val target: DshLoopbackTarget,
        val statusCode: Int,
        val bodyPreview: String?,
    ) : DshProbeResult

    /** DSH requires the bootstrap cookie, but its trusted helper is not ready yet. */
    data class AuthenticationRequired(
        val target: DshLoopbackTarget,
        val statusCode: Int = 401,
    ) : DshProbeResult

    data class Unavailable(
        val target: DshLoopbackTarget,
        val message: String,
    ) : DshProbeResult
}

/** Pure classifier kept independent from Android/HTTP implementations. */
object DshProbeClassifier {
    fun classify(
        target: DshLoopbackTarget,
        response: HostDescribeResponse,
        policy: DshCompatibilityPolicy = DshCompatibilityPolicy(),
    ): DshProbeResult {
        val description = response.description
        if (description != null) {
            val missing = policy.requiredCapabilities - description.capabilities.toSet()
            val unsupportedPlatform = description.platform?.takeUnless { it in policy.supportedPlatforms }
            val incompatibleProtocol = description.protocolVersion?.let { it != policy.protocolVersion } == true
            if (
                incompatibleProtocol ||
                missing.isNotEmpty() ||
                unsupportedPlatform != null
            ) {
                val reason = buildString {
                    if (incompatibleProtocol) {
                        append("protocol version ")
                            .append(description.protocolVersion)
                            .append(" is not supported; expected ")
                            .append(policy.protocolVersion)
                    }
                    if (missing.isNotEmpty()) {
                        if (isNotEmpty()) append("; ")
                        append("missing capabilities: ").append(missing.sorted().joinToString(", "))
                    }
                    if (unsupportedPlatform != null) {
                        if (isNotEmpty()) append("; ")
                        append("platform ").append(unsupportedPlatform).append(" is not supported")
                    }
                }
                return DshProbeResult.Incompatible(
                    target = target,
                    reason = reason,
                    actualProtocolVersion = description.protocolVersion,
                    missingCapabilities = missing,
                    unsupportedPlatform = unsupportedPlatform,
                )
            }
            return DshProbeResult.Compatible(target, description)
        }

        if (response.statusCode == null) {
            return DshProbeResult.Unavailable(
                target = target,
                message = response.transportMessage ?: "DSH service is unreachable",
            )
        }

        if (response.statusCode == 401) {
            // A DSH auth gate is not evidence that the forwarded port belongs to another
            // service. The coordinator may boundedly re-probe while the trusted helper appears.
            return DshProbeResult.AuthenticationRequired(
                target = target,
                statusCode = response.statusCode,
            )
        }

        return DshProbeResult.NonDshService(
            target = target,
            statusCode = response.statusCode,
            bodyPreview = response.bodyPreview?.take(MAX_BODY_PREVIEW_CHARS),
        )
    }

    private const val MAX_BODY_PREVIEW_CHARS = 256
}

/** Result of invoking the fixed SSH remote command. */
data class RemoteCommandResult(
    val exitCode: Int,
    val stdoutPreview: String = "",
    val stderrPreview: String = "",
) {
    init {
        require(exitCode >= 0) { "exitCode must not be negative" }
    }
}

fun interface RemoteCommandExecutor {
    suspend fun execute(command: FixedRemoteCommand): RemoteCommandResult
}

sealed interface DshLaunchResult {
    data class Started(val command: FixedRemoteCommand) : DshLaunchResult
    data class CliMissing(val command: FixedRemoteCommand, val detail: String) : DshLaunchResult
    data class AddressInUse(val command: FixedRemoteCommand, val detail: String) : DshLaunchResult
    data class Failed(val command: FixedRemoteCommand, val exitCode: Int, val detail: String) : DshLaunchResult
    data object Skipped : DshLaunchResult
}

/**
 * Executes only [DshLaunchCommandBuilder]'s fixed command and turns common shell failures into
 * actionable categories. It never accepts a raw command string.
 */
class FixedDshRemoteLauncher(
    private val executor: RemoteCommandExecutor,
) {
    suspend fun launch(strategy: RemoteLaunchStrategy, port: Int): DshLaunchResult {
        val command = DshLaunchCommandBuilder.build(strategy, port) ?: return DshLaunchResult.Skipped
        val result = executor.execute(command)
        if (result.exitCode == 0) return DshLaunchResult.Started(command)
        val diagnostic = listOf(result.stderrPreview, result.stdoutPreview)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .take(MAX_DIAGNOSTIC_CHARS)
        if (MISSING_CLI_MARKERS.any { marker -> diagnostic.contains(marker, ignoreCase = true) }) {
            return DshLaunchResult.CliMissing(
                command = command,
                detail = diagnostic.ifBlank { "the remote dsh executable was not found" },
            )
        }
        if (ADDRESS_IN_USE_MARKERS.any { marker -> diagnostic.contains(marker, ignoreCase = true) }) {
            return DshLaunchResult.AddressInUse(
                command = command,
                detail = diagnostic.ifBlank { "the remote DSH port is already in use" },
            )
        }
        return DshLaunchResult.Failed(
            command = command,
            exitCode = result.exitCode,
            detail = diagnostic.ifBlank { "remote DSH launcher exited with ${result.exitCode}" },
        )
    }

    companion object {
        private const val MAX_DIAGNOSTIC_CHARS = 512
        private val MISSING_CLI_MARKERS = listOf(
            "command not found",
            "not recognized as an internal or external command",
            "cannot find the path specified",
            "no such file or directory",
        )
        private val ADDRESS_IN_USE_MARKERS = listOf("EADDRINUSE", "address already in use")
    }
}
