/*
 * DSH T-remote: Android remote client for DeepSeek Harness
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package com.dsh.t.remote.ui.tailnet

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.dsh.t.remote.tailnet.TsnetBackendState
import com.dsh.t.remote.tailnet.TsnetOperationResult
import com.dsh.t.remote.tailnet.TsnetPeer
import com.dsh.t.remote.tailnet.TsnetRuntime
import com.dsh.t.remote.tailnet.TsnetStartResult
import com.dsh.t.remote.tailnet.TsnetStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.connectbot.data.HostRepository
import org.connectbot.data.entity.Host
import org.connectbot.di.CoroutineDispatchers
import javax.inject.Inject

data class TailnetSetupUiState(
    val consentGranted: Boolean = false,
    val status: TsnetStatus? = null,
    val peers: List<TsnetPeer> = emptyList(),
    val isWorking: Boolean = true,
    val error: String? = null,
)

@HiltViewModel
class TailnetSetupViewModel @Inject constructor(
    private val runtime: TsnetRuntime,
    private val hostRepository: HostRepository,
    private val dispatchers: CoroutineDispatchers,
) : ViewModel() {
    private val _uiState = MutableStateFlow(TailnetSetupUiState())
    val uiState: StateFlow<TailnetSetupUiState> = _uiState.asStateFlow()

    private val _createdHostIds = MutableSharedFlow<Long>(extraBufferCapacity = 1)
    val createdHostIds: SharedFlow<Long> = _createdHostIds.asSharedFlow()

    private var loginPollingJob: Job? = null

    init {
        viewModelScope.launch(dispatchers.io) {
            val snapshot = runtime.snapshot()
            _uiState.value = TailnetSetupUiState(
                consentGranted = snapshot.consentGranted,
                status = snapshot.status,
                peers = snapshot.peers,
                isWorking = false,
            )
            if (snapshot.consentGranted && snapshot.status.state != TsnetBackendState.STOPPED) {
                start()
            }
        }
    }

    fun grantConsentAndStart() {
        viewModelScope.launch(dispatchers.io) {
            _uiState.update { it.copy(isWorking = true, error = null) }
            when (val result = runtime.grantConsent()) {
                TsnetOperationResult.Success -> {
                    _uiState.update { it.copy(consentGranted = true) }
                    startInternal()
                }

                is TsnetOperationResult.Failed -> showGenericError(result.code)
            }
        }
    }

    fun start() {
        viewModelScope.launch(dispatchers.io) {
            _uiState.update { it.copy(isWorking = true, error = null) }
            startInternal()
        }
    }

    fun refresh() {
        viewModelScope.launch(dispatchers.io) {
            refreshInternal(showProgress = true)
        }
    }

    fun logout() {
        viewModelScope.launch(dispatchers.io) {
            loginPollingJob?.cancel()
            _uiState.update { it.copy(isWorking = true, error = null) }
            when (val result = runtime.logout()) {
                TsnetOperationResult.Success -> {
                    val snapshot = runtime.snapshot()
                    _uiState.value = TailnetSetupUiState(
                        consentGranted = snapshot.consentGranted,
                        status = snapshot.status,
                        peers = emptyList(),
                        isWorking = false,
                    )
                }

                is TsnetOperationResult.Failed -> showGenericError(result.code)
            }
        }
    }

    fun addPeer(peer: TsnetPeer) {
        viewModelScope.launch(dispatchers.io) {
            _uiState.update { it.copy(isWorking = true, error = null) }
            try {
                val existing = hostRepository.getHosts().firstOrNull {
                    it.routeKind == Host.ROUTE_TAILNET && it.tailnetPeerStableId == peer.stableId
                }
                val saved = existing ?: hostRepository.saveHost(newTailnetHost(peer, hostRepository.getHosts()))
                _createdHostIds.emit(saved.id)
                _uiState.update { it.copy(isWorking = false) }
            } catch (_: RuntimeException) {
                _uiState.update { it.copy(isWorking = false, error = "host_save") }
            }
        }
    }

    private suspend fun startInternal() {
        when (val result = runtime.start()) {
            TsnetStartResult.ConsentRequired -> {
                _uiState.update { it.copy(consentGranted = false, isWorking = false) }
            }

            is TsnetStartResult.Failed -> showGenericError(result.code)

            is TsnetStartResult.Started -> {
                updateStatus(result.status)
                if (!result.status.loggedIn) startLoginPolling()
            }
        }
    }

    private suspend fun refreshInternal(showProgress: Boolean) {
        if (showProgress) _uiState.update { it.copy(isWorking = true, error = null) }
        val status = runtime.status().getOrElse {
            _uiState.update { it.copy(isWorking = false, error = "status") }
            return
        }
        updateStatus(status)
    }

    private suspend fun updateStatus(status: TsnetStatus) {
        val peers = if (status.loggedIn) {
            runtime.listPeers().getOrElse {
                _uiState.update { it.copy(status = status, isWorking = false, error = "peers") }
                return
            }
        } else {
            emptyList()
        }
        _uiState.update {
            it.copy(
                status = status,
                peers = peers,
                isWorking = false,
                error = null,
            )
        }
    }

    private fun startLoginPolling() {
        loginPollingJob?.cancel()
        loginPollingJob = viewModelScope.launch(dispatchers.io) {
            while (true) {
                delay(LOGIN_POLL_INTERVAL_MS)
                val status = runtime.status().getOrNull() ?: continue
                updateStatus(status)
                if (status.loggedIn) return@launch
            }
        }
    }

    private fun showGenericError(code: String) {
        _uiState.update { it.copy(isWorking = false, error = code.take(MAX_ERROR_CODE_LENGTH)) }
    }

    private fun newTailnetHost(peer: TsnetPeer, hosts: List<Host>): Host {
        val baseName = peer.hostname
            ?: peer.dnsName?.trimEnd('.')
            ?: peer.stableId
        val usedNames = hosts.mapTo(mutableSetOf()) { it.nickname }
        var nickname = baseName
        var suffix = 2
        while (nickname in usedNames) {
            nickname = "$baseName ($suffix)"
            suffix += 1
        }
        return Host(
            nickname = nickname,
            protocol = "ssh",
            hostname = peer.tailscaleIps.firstOrNull() ?: baseName,
            port = 22,
            routeKind = Host.ROUTE_TAILNET,
            tailnetPeerStableId = peer.stableId,
            dshPort = Host.DEFAULT_DSH_PORT,
        )
    }

    private companion object {
        const val LOGIN_POLL_INTERVAL_MS = 2_000L
        const val MAX_ERROR_CODE_LENGTH = 64
    }
}
