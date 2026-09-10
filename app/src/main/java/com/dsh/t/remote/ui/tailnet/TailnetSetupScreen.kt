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

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dsh.t.remote.tailnet.TsnetBackendState
import com.dsh.t.remote.tailnet.TsnetPeer
import org.connectbot.R

@Composable
fun TailnetSetupScreen(
    onNavigateBack: () -> Unit,
    onCreateHost: (Long) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TailnetSetupViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current
    val currentOnCreateHost by rememberUpdatedState(onCreateHost)

    LaunchedEffect(viewModel) {
        viewModel.createdHostIds.collect { currentOnCreateHost(it) }
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.dsh_tailnet_setup_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.button_navigate_up),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = viewModel::refresh, enabled = !state.isWorking) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.dsh_tailnet_refresh))
                    }
                },
            )
        },
    ) { padding ->
        TailnetSetupContent(
            state = state,
            onGrantConsent = viewModel::grantConsentAndStart,
            onStart = viewModel::start,
            onOpenLogin = { state.status?.authUrl?.let(uriHandler::openUri) },
            onAddPeer = viewModel::addPeer,
            onLogout = viewModel::logout,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun TailnetSetupContent(
    state: TailnetSetupUiState,
    onGrantConsent: () -> Unit,
    onStart: () -> Unit,
    onOpenLogin: () -> Unit,
    onAddPeer: (TsnetPeer) -> Unit,
    onLogout: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.dsh_tailnet_disclosure_title), style = MaterialTheme.typography.titleLarge)
        Text(stringResource(R.string.dsh_tailnet_disclosure_detail))

        if (!state.consentGranted) {
            Button(onClick = onGrantConsent, enabled = !state.isWorking) {
                Text(stringResource(R.string.dsh_tailnet_consent_start))
            }
            return@Column
        }

        val status = state.status
        Text(
            stringResource(R.string.dsh_tailnet_status, status?.backendState ?: status?.state?.name.orEmpty()),
            style = MaterialTheme.typography.titleMedium,
        )
        if (state.isWorking) CircularProgressIndicator()
        state.error?.let {
            Text(
                stringResource(R.string.dsh_tailnet_error, it),
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (status == null || status.state == TsnetBackendState.STOPPED) {
            Button(onClick = onStart, enabled = !state.isWorking) {
                Text(stringResource(R.string.dsh_tailnet_start))
            }
        } else if (!status.loggedIn && status.authUrl != null) {
            Button(onClick = onOpenLogin, enabled = !state.isWorking) {
                Text(stringResource(R.string.dsh_tailnet_authorize))
            }
            Text(stringResource(R.string.dsh_tailnet_authorize_summary))
        }

        if (status?.loggedIn == true) {
            Text(stringResource(R.string.dsh_tailnet_peers), style = MaterialTheme.typography.titleMedium)
            if (state.peers.isEmpty()) {
                Text(stringResource(R.string.dsh_tailnet_no_peers))
            } else {
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(state.peers, key = TsnetPeer::stableId) { peer ->
                        PeerRow(peer, onAddPeer)
                        HorizontalDivider()
                    }
                }
            }
            OutlinedButton(onClick = onLogout, enabled = !state.isWorking) {
                Text(stringResource(R.string.dsh_tailnet_logout))
            }
        }
    }
}

@Composable
private fun PeerRow(peer: TsnetPeer, onAddPeer: (TsnetPeer) -> Unit) {
    ListItem(
        headlineContent = { Text(peer.hostname ?: peer.dnsName ?: peer.stableId) },
        supportingContent = {
            Column {
                Text(peer.tailscaleIps.joinToString())
                Text(
                    if (peer.online) {
                        stringResource(R.string.dsh_tailnet_peer_online)
                    } else {
                        stringResource(R.string.dsh_tailnet_peer_offline)
                    },
                )
            }
        },
        trailingContent = {
            TextButton(onClick = { onAddPeer(peer) }, enabled = peer.online) {
                Text(stringResource(R.string.dsh_tailnet_add_peer))
            }
        },
        modifier = Modifier.fillMaxWidth().clickable(enabled = peer.online) { onAddPeer(peer) },
    )
}
