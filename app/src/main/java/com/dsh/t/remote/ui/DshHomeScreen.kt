@file:Suppress(
    "ktlint:compose:multiple-emitters-check",
    "ktlint:compose:vm-forwarding-check",
)

/*
 * DSH T-remote: compact native Android UI for projects, sessions and conversations.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package com.dsh.t.remote.ui


import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CallSplit
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Sort
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Workspaces
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dsh.t.remote.connection.DshSessionSyncInstallSpec
import com.dsh.t.remote.connection.HostConnectionPhase
import com.dsh.t.remote.data.HostDiagnosticEntity
import com.dsh.t.remote.data.HostDiagnosticKind
import com.dsh.t.remote.data.HostDiagnosticStatus
import com.dsh.t.remote.dsh.DshQueuedItem
import com.dsh.t.remote.dsh.DshToolDetailsKey
import com.dsh.t.remote.dsh.DshToolDetailsLoadState
import com.dsh.t.remote.model.DshAgentPreset
import com.dsh.t.remote.model.DshModelOption
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import com.dsh.t.remote.runtime.PendingInteraction
import com.dsh.t.remote.runtime.PendingInteractionKind
import com.dsh.t.remote.runtime.SessionSyncPluginPhase
import com.dsh.t.remote.runtime.SessionSyncPluginStatus
import com.dsh.t.remote.runtime.TerminalInstanceSummary
import com.dsh.t.remote.runtime.selectLatestDshControlBridge
import com.dsh.t.remote.ui.conversation.ComposerPresentation
import com.dsh.t.remote.ui.conversation.ConversationItem
import com.dsh.t.remote.ui.conversation.ConversationMarkdown
import com.dsh.t.remote.ui.conversation.ConversationOverlay
import com.dsh.t.remote.ui.conversation.ConversationTodoItem
import com.dsh.t.remote.ui.conversation.ConversationTodoStatus
import com.dsh.t.remote.ui.conversation.ToolFailureKind
import com.dsh.t.remote.ui.conversation.TurnRunningStatus
import com.dsh.t.remote.ui.conversation.compactMarkdownSummary
import com.dsh.t.remote.ui.conversation.composerPresentation
import com.dsh.t.remote.ui.conversation.hasUnknownDelivery
import com.dsh.t.remote.ui.conversation.isAwaitingServerReceipt
import com.dsh.t.remote.ui.conversation.reconcileComposerFieldValue
import com.dsh.t.remote.ui.conversation.shouldShowModelProgress
import com.dsh.t.remote.ui.filetransfer.FileTransferScreen
import com.dsh.t.remote.ui.sessiontree.SessionTreeProject
import com.dsh.t.remote.ui.sessiontree.SessionTreeSession
import com.dsh.t.remote.ui.sessiontree.SessionTreeSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.R
import org.connectbot.data.entity.Host
import org.connectbot.service.PromptRequest
import org.connectbot.service.TerminalInstanceId
import org.connectbot.ui.LocalTerminalManager
import org.connectbot.ui.components.InlinePrompt
import org.connectbot.ui.screens.settings.SettingsScreen
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

private enum class HomeTab { SESSIONS, TERMINALS, HOSTS, SETTINGS }

internal enum class SessionRowStatus {
    WAITING_APPROVAL,
    WAITING_ANSWER,
    RUNNING,
}

internal fun sessionRowStatus(
    running: Boolean,
    pendingKind: PendingInteractionKind?,
): SessionRowStatus? = when (pendingKind) {
    PendingInteractionKind.APPROVAL -> SessionRowStatus.WAITING_APPROVAL
    PendingInteractionKind.QUESTION -> SessionRowStatus.WAITING_ANSWER
    null -> if (running) SessionRowStatus.RUNNING else null
}

internal val ComposerActionYellow = Color(0xFFFFD400)
internal val ComposerPrimaryActionSize = 32.dp
internal val ComposerPrimaryActionTouchSize = 48.dp

@Composable
fun DshHomeScreen(
    onOpenHost: (Host) -> Unit,
    onOpenTerminal: (Host, TerminalInstanceId?) -> Unit,
    onAddHost: () -> Unit,
    onEditHost: (Host) -> Unit,
    onOpenHostManager: () -> Unit,
    onOpenTailnet: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DshHomeViewModel = hiltViewModel(),
) {
    val navigation by viewModel.navigationUiState.collectAsStateWithLifecycle()
    val terminalManager = LocalTerminalManager.current
    var selectedTab by rememberSaveable { mutableStateOf(HomeTab.SESSIONS) }
    val projectListState = rememberLazyListState()
    val screenStateHolder = rememberSaveableStateHolder()
    var conversationBackAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(terminalManager) { terminalManager?.let(viewModel::setTerminalManager) }

    val conversationVisible = navigation.selectedSession != null
    val updateConversationBackAction = remember {
        { action: () -> Unit -> conversationBackAction = action }
    }
    BackHandler(enabled = conversationVisible) {
        conversationBackAction?.invoke() ?: viewModel.closeSession()
    }
    LaunchedEffect(navigation.error) {
        val message = navigation.error ?: return@LaunchedEffect
        viewModel.clearError()
        snackbarHostState.showSnackbar(message)
    }

    if (conversationVisible) {
        val ref = navigation.selectedSession ?: return
        key(ref.hostId.value, ref.sessionId) {
            screenStateHolder.SaveableStateProvider("conversation:${ref.hostId.value}:${ref.sessionId}") {
                Box(modifier.fillMaxSize()) {
                    ConversationRoute(
                        ref = ref,
                        viewModel = viewModel,
                        onOpenHost = onOpenHost,
                        modifier = Modifier.fillMaxSize(),
                        onBackActionChange = updateConversationBackAction,
                    )
                    SnackbarHost(snackbarHostState, Modifier.align(Alignment.BottomCenter).imePadding())
                }
            }
        }
    } else {
        Scaffold(
            modifier = modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = { HomeNavigationBar(selectedTab) { selectedTab = it } },
        ) { padding ->
            screenStateHolder.SaveableStateProvider("tab:${selectedTab.name}") {
                when (selectedTab) {
                    HomeTab.SESSIONS -> SessionsRoute(viewModel, projectListState, Modifier.padding(padding))

                    HomeTab.TERMINALS -> TerminalGroupsRoute(
                        viewModel = viewModel,
                        terminalManager = terminalManager,
                        onOpenTerminal = onOpenTerminal,
                        modifier = Modifier.padding(padding),
                    )

                    HomeTab.HOSTS -> HostManagementRoute(
                        selectedHostDetailId = navigation.selectedHostDetailId,
                        viewModel = viewModel,
                        terminalManager = terminalManager,
                        onEditHost = onEditHost,
                        onOpenTerminal = onOpenTerminal,
                        onAddHost = onAddHost,
                        onOpenHostManager = onOpenHostManager,
                        modifier = Modifier.padding(padding),
                    )

                    HomeTab.SETTINGS -> SettingsScreen(
                        onNavigateBack = {},
                        embedded = true,
                        onOpenTailnet = onOpenTailnet,
                        modifier = Modifier.padding(padding),
                    )
                }
            }
        }
    }

    if (navigation.directoryBrowser.visible) {
        DirectoryBrowserDialog(navigation.directoryBrowser, viewModel)
    }
}

@Composable
private fun SessionsRoute(
    viewModel: DshHomeViewModel,
    projectListState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.sessionTreeUiState.collectAsStateWithLifecycle()
    SessionsPane(state, viewModel, projectListState, modifier)
}

@Composable
private fun ConversationRoute(
    ref: DshSessionRef,
    viewModel: DshHomeViewModel,
    onOpenHost: (Host) -> Unit,
    onBackActionChange: ((() -> Unit) -> Unit),
    modifier: Modifier = Modifier,
) {
    val state by viewModel.conversationUiState.collectAsStateWithLifecycle()
    if (state.selectedSession != ref) return
    ConversationScreen(
        state = state,
        viewModel = viewModel,
        onOpenHost = onOpenHost,
        onBackActionChange = onBackActionChange,
        modifier = modifier,
    )
}

@Composable
private fun TerminalGroupsRoute(
    viewModel: DshHomeViewModel,
    terminalManager: org.connectbot.service.TerminalManager?,
    onOpenTerminal: (Host, TerminalInstanceId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.terminalSummaryUiState.collectAsStateWithLifecycle()
    TerminalGroupsPane(state, viewModel, terminalManager, onOpenTerminal, modifier)
}

@Composable
private fun HostManagementRoute(
    selectedHostDetailId: Long?,
    viewModel: DshHomeViewModel,
    terminalManager: org.connectbot.service.TerminalManager?,
    onEditHost: (Host) -> Unit,
    onOpenTerminal: (Host, TerminalInstanceId?) -> Unit,
    onAddHost: () -> Unit,
    onOpenHostManager: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val detailHost = selectedHostDetailId?.let { id -> state.hosts.firstOrNull { it.id == id } }
    if (detailHost != null) {
        HostDetailPane(
            host = detailHost,
            state = state,
            viewModel = viewModel,
            terminalManager = terminalManager,
            onEditHost = onEditHost,
            onOpenTerminal = onOpenTerminal,
            modifier = modifier,
        )
    } else {
        HostListPane(
            state = state,
            onOpenHost = { viewModel.openHostDetail(it.id) },
            modifier = modifier,
            onAddHost = onAddHost,
            onOpenHostManager = onOpenHostManager,
        )
    }
}

@Composable
private fun HomeNavigationBar(selected: HomeTab, onSelect: (HomeTab) -> Unit) {
    NavigationBar {
        HomeTab.entries.forEach { tab ->
            val icon = when (tab) {
                HomeTab.SESSIONS -> Icons.Outlined.Workspaces
                HomeTab.TERMINALS -> Icons.Outlined.Terminal
                HomeTab.HOSTS -> Icons.Outlined.Computer
                HomeTab.SETTINGS -> Icons.Outlined.Settings
            }
            val label = when (tab) {
                HomeTab.SESSIONS -> R.string.dsh_tab_sessions
                HomeTab.TERMINALS -> R.string.dsh_tab_terminals
                HomeTab.HOSTS -> R.string.dsh_tab_hosts
                HomeTab.SETTINGS -> R.string.dsh_tab_settings
            }
            NavigationBarItem(
                selected = selected == tab,
                onClick = { onSelect(tab) },
                icon = { Icon(icon, null) },
                label = { Text(stringResource(label)) },
            )
        }
    }
}

@Composable
private fun SessionsPane(
    state: SessionTreeUiState,
    viewModel: DshHomeViewModel,
    projectListState: LazyListState,
    modifier: Modifier = Modifier,
) {
    var hostMenu by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.dsh_tab_sessions), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = viewModel::openAddProject) {
                Icon(Icons.Outlined.Add, stringResource(R.string.dsh_add_project))
            }
        }
        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            val selectedHost = state.hosts.firstOrNull { it.id.toString() == state.selectedHostId?.value }
            Surface(
                modifier = Modifier.fillMaxWidth().clickable { hostMenu = true },
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    HostStatusDot(state.runtimes[state.selectedHostId]?.phase)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(selectedHost?.displayName() ?: stringResource(R.string.dsh_choose_host), fontWeight = FontWeight.SemiBold)
                        Text(
                            hostPhaseLabel(state.runtimes[state.selectedHostId]?.phase),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(Icons.Outlined.KeyboardArrowDown, null)
                }
            }
            DropdownMenu(expanded = hostMenu, onDismissRequest = { hostMenu = false }) {
                state.hosts.forEach { host ->
                    val id = HostId(host.id.toString())
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                HostStatusDot(state.runtimes[id]?.phase)
                                Spacer(Modifier.width(8.dp))
                                Text(host.displayName())
                            }
                        },
                        onClick = {
                            hostMenu = false
                            viewModel.selectHost(id)
                        },
                    )
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = state.searchQuery,
                onValueChange = viewModel::setSearchQuery,
                modifier = Modifier.weight(1f),
                singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, null) },
                placeholder = { Text(stringResource(R.string.dsh_search_current_host)) },
            )
            Box {
                IconButton(onClick = { sortMenu = true }) { Icon(Icons.AutoMirrored.Outlined.Sort, stringResource(R.string.dsh_sort)) }
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dsh_sort_recent)) },
                        onClick = {
                            sortMenu = false
                            viewModel.setSortMode(SessionTreeSort.RECENT)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dsh_sort_manual)) },
                        onClick = {
                            sortMenu = false
                            viewModel.setSortMode(SessionTreeSort.MANUAL)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(if (state.includeArchived) R.string.dsh_hide_archived else R.string.dsh_show_archived)) },
                        onClick = {
                            sortMenu = false
                            viewModel.toggleArchived()
                        },
                    )
                }
            }
        }

        val phase = state.runtimes[state.selectedHostId]?.phase
        if (phase != HostConnectionPhase.ONLINE && state.selectedHostId != null) {
            OfflineBanner(
                cached = state.hostData[state.selectedHostId]?.fromEncryptedCache == true,
                onRetry = viewModel::retrySelectedHost,
            )
        }
        state.selectedHostId?.let { hostId ->
            if (phase == HostConnectionPhase.ONLINE) SessionSyncStatusLine(state.sessionSyncPlugins[hostId])
        }
        if (state.searchQuery.isNotBlank()) {
            SearchResults(state, viewModel, Modifier.weight(1f))
        } else {
            ProjectTree(state, viewModel, projectListState, Modifier.weight(1f))
        }
    }
}

@Composable
private fun OfflineBanner(cached: Boolean, onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(if (cached) R.string.dsh_offline_cached else R.string.dsh_host_offline),
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onRetry) { Text(stringResource(R.string.dsh_retry)) }
        }
    }
}

@Composable
private fun SearchResults(state: SessionTreeUiState, viewModel: DshHomeViewModel, modifier: Modifier = Modifier) {
    if (state.isSearchLoading) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(modifier, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
        if (state.searchFromLocalCache) {
            item {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                ) {
                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(stringResource(R.string.dsh_search_local_cache), fontWeight = FontWeight.SemiBold)
                        state.searchError?.let {
                            Text(
                                it,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
        items(state.searchResults, key = { "${it.ref.hostId.value}:${it.ref.sessionId}" }) { result ->
            ListRow(
                title = result.title,
                subtitle = buildString {
                    result.projectTitle?.let {
                        append(it)
                        append(" · ")
                    }
                    if (result.archived) {
                        append(stringResource(R.string.dsh_archived))
                    } else {
                        append(result.snippet)
                    }
                },
                onClick = { viewModel.selectSession(result.ref) },
            )
        }
        if (state.searchResults.isEmpty()) {
            item { EmptyText(stringResource(R.string.dsh_no_search_results)) }
        }
    }
}

@Composable
private fun ProjectTree(
    state: SessionTreeUiState,
    viewModel: DshHomeViewModel,
    listState: LazyListState,
    modifier: Modifier = Modifier,
) {
    val tree = state.projectTree
    if (tree == null || tree.projects.isEmpty()) {
        EmptyText(
            if (state.hosts.isEmpty()) {
                stringResource(R.string.dsh_sessions_empty_no_hosts)
            } else {
                stringResource(R.string.dsh_no_projects)
            },
            modifier,
        )
        return
    }
    LazyColumn(
        modifier,
        state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
    ) {
        tree.projects.forEach { project ->
            item(project.key) { ProjectRow(project, state, viewModel) }
            if (project.isExpanded) {
                items(project.visibleSessions, key = { "${it.ref.hostId.value}:${it.ref.sessionId}" }) { session ->
                    SessionRow(session, project, state, viewModel)
                }
                if (project.hiddenSessionCount > 0) {
                    item("more:${project.key}") {
                        TextButton(
                            onClick = { viewModel.revealAllSessions(project.key) },
                            modifier = Modifier.padding(start = 38.dp),
                        ) {
                            Text(stringResource(R.string.dsh_show_remaining_sessions, project.hiddenSessionCount))
                        }
                    }
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun ProjectRow(project: SessionTreeProject, state: SessionTreeUiState, viewModel: DshHomeViewModel) {
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).combinedClickable(
            onClick = { viewModel.toggleProject(project.key) },
            onLongClick = { if (state.sortMode == SessionTreeSort.MANUAL && project.ref != null) menu = true },
        ),
        color = if (project.isExpanded) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(Modifier.padding(start = 8.dp, end = 2.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (project.isExpanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                null,
                Modifier.size(20.dp),
            )
            Icon(Icons.Outlined.Folder, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(project.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (project.sessions.count { it.running } > 0) {
                    Text(
                        stringResource(R.string.dsh_running_sessions, project.sessions.count { it.running }),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }, Modifier.size(40.dp)) { Icon(Icons.Outlined.MoreVert, null) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (project.ref != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_rename_project)) },
                            onClick = {
                                menu = false
                                rename = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_remove_project_registration)) },
                            onClick = {
                                menu = false
                                remove = true
                            },
                        )
                        if (state.sortMode == SessionTreeSort.MANUAL) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dsh_move_up)) },
                                onClick = {
                                    menu = false
                                    viewModel.moveProject(project.ref, -1)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dsh_move_down)) },
                                onClick = {
                                    menu = false
                                    viewModel.moveProject(project.ref, 1)
                                },
                            )
                        }
                    }
                }
            }
            val creatingSession = project.ref in state.creatingSessionWorkspaces
            IconButton(
                onClick = { viewModel.createSession(project) },
                enabled = project.ref != null &&
                    !creatingSession &&
                    state.runtimes[project.ref.hostId]?.phase == HostConnectionPhase.ONLINE,
                modifier = Modifier.size(40.dp),
            ) {
                if (creatingSession) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Add, stringResource(R.string.dsh_new_session))
                }
            }
        }
    }
    if (rename && project.ref != null) {
        TextEntryDialog(
            stringResource(R.string.dsh_rename_project),
            project.title,
            onDismiss = { rename = false },
            onConfirm = {
                rename = false
                viewModel.renameWorkspace(project.ref, it)
            },
        )
    }
    if (remove && project.ref != null) {
        AlertDialog(
            onDismissRequest = { remove = false },
            title = { Text(stringResource(R.string.dsh_remove_project_registration)) },
            text = { Text(stringResource(R.string.dsh_remove_project_explanation)) },
            dismissButton = { TextButton(onClick = { remove = false }) { Text(stringResource(R.string.dsh_cancel)) } },
            confirmButton = {
                TextButton(onClick = {
                    remove = false
                    viewModel.removeWorkspace(project.ref)
                }) {
                    Text(stringResource(R.string.dsh_remove))
                }
            },
        )
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun SessionRow(
    session: SessionTreeSession,
    project: SessionTreeProject,
    state: SessionTreeUiState,
    viewModel: DshHomeViewModel,
) {
    var menu by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    val offline = state.runtimes[session.ref.hostId]?.phase != HostConnectionPhase.ONLINE
    val status = sessionRowStatus(session.running, state.pendingInteractionKinds[session.ref])
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier.fillMaxWidth().padding(start = 38.dp).combinedClickable(
            interactionSource = interactionSource,
            indication = null,
            onClick = { viewModel.selectSession(session.ref) },
            onLongClick = { if (state.sortMode == SessionTreeSort.MANUAL && project.ref != null) menu = true },
        )
            .padding(vertical = 9.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (status != null) SessionStatusIndicator(status) else Spacer(Modifier.size(10.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            session.title,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = if (offline) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
        if (status == SessionRowStatus.WAITING_APPROVAL || status == SessionRowStatus.WAITING_ANSWER) {
            Text(
                text = stringResource(
                    if (status == SessionRowStatus.WAITING_APPROVAL) {
                        R.string.dsh_session_waiting_approval
                    } else {
                        R.string.dsh_session_waiting_answer
                    },
                ),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFFFB74D),
                maxLines = 1,
            )
            Spacer(Modifier.width(4.dp))
        }
        Box {
            IconButton(onClick = { menu = true }, Modifier.size(34.dp)) { Icon(Icons.Outlined.MoreVert, null, Modifier.size(18.dp)) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.dsh_rename_session)) },
                    onClick = {
                        menu = false
                        rename = true
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.dsh_fork_session)) },
                    onClick = {
                        menu = false
                        viewModel.forkSession(session.ref)
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (session.archived) R.string.dsh_restore_session else R.string.dsh_archive_session,
                            ),
                        )
                    },
                    leadingIcon = { Icon(Icons.Outlined.Archive, null) },
                    onClick = {
                        menu = false
                        viewModel.archiveSession(session.ref)
                    },
                )
                if (state.sortMode == SessionTreeSort.MANUAL && project.ref != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dsh_move_up)) },
                        onClick = {
                            menu = false
                            viewModel.moveSession(project, session.ref, -1)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dsh_move_down)) },
                        onClick = {
                            menu = false
                            viewModel.moveSession(project, session.ref, 1)
                        },
                    )
                }
            }
        }
    }
    if (rename) {
        TextEntryDialog(
            stringResource(R.string.dsh_rename_session),
            session.title,
            onDismiss = { rename = false },
            onConfirm = {
                rename = false
                viewModel.renameSession(session.ref, it)
            },
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ConversationScreen(
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    onOpenHost: (Host) -> Unit,
    onBackActionChange: ((() -> Unit) -> Unit),
    modifier: Modifier = Modifier,
) {
    val ref = state.selectedSession ?: return
    val sessionRunning = selectedSessionIsRunning(state, ref)
    val visibleConversation = remember(state.conversation) {
        state.conversation.filter(::isConversationItemVisible)
    }
    val latestListIndex = visibleConversation.lastIndex +
        (if (state.hasMoreHistory) 1 else 0) +
        (if (sessionRunning) 1 else 0)
    // A retained conversation already has its latest page before this screen is composed.
    // Starting at item zero would synchronously compose old Markdown and then discard it
    // when the follow-latest effect jumps to the end. On older devices that produces a
    // visible blank pause and two expensive layouts on every re-entry.
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = latestListIndex.coerceAtLeast(0),
    )
    val scope = rememberCoroutineScope()
    var followLatest by remember(ref.hostId.value, ref.sessionId) { mutableStateOf(true) }
    val host = state.hosts.firstOrNull { it.id.toString() == ref.hostId.value }
    val runtime = state.runtimes[ref.hostId]
    val workspace = (
        runtime?.workspaces.orEmpty() + state.hostData[ref.hostId]?.workspaces.orEmpty()
        ).distinctBy { it.ref }.firstOrNull { ref in it.sessionRefs }
    var fileTransferOpen by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(false) }
    if (fileTransferOpen) {
        val closeFileTransfer = { fileTransferOpen = false }
        SideEffect { onBackActionChange(closeFileTransfer) }
        FileTransferScreen(
            ref = ref,
            hostName = host?.displayName().orEmpty(),
            sshUsername = host?.username,
            workspaceId = workspace?.ref?.workspaceId ?: "workspace",
            workspacePath = workspace?.path,
            viewModel = viewModel,
            onBack = closeFileTransfer,
            modifier = modifier,
        )
        return
    }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    var overlay by rememberSaveable(ref.hostId.value, ref.sessionId) {
        mutableStateOf(ConversationOverlay.NONE)
    }
    var composerFocused by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    var wasImeVisible by remember(ref.hostId.value, ref.sessionId) { mutableStateOf(false) }
    var renameSession by remember { mutableStateOf(false) }
    var goalDialog by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(false) }
    var voiceFailure by remember { mutableStateOf(false) }
    var imageImporting by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(false) }
    val selectedImageReadFailed = stringResource(R.string.dsh_image_read_failed)
    val selectedImageTooLarge = stringResource(R.string.dsh_image_too_large)
    val targetImageLimits = when (state.imageIntakeStatus) {
        DshImageIntakeStatus.SUPPORTED -> state.imageIntake?.target
        DshImageIntakeStatus.LEGACY -> state.imageLimits
        else -> null
    }
    val selectedImageTargetMaxBytes = targetImageLimits?.let { limits ->
        minOf(
            limits.maxImageBytes,
            (limits.maxMessageImageBytes - state.pendingImages.sumOf { it.bytes.size }).coerceAtLeast(1),
        )
    } ?: DEFAULT_SELECTED_IMAGE_MAX_BYTES
    val selectedImageMaxDimension = targetImageLimits?.maxImageDimension ?: DEFAULT_SELECTED_IMAGE_MAX_DIMENSION
    val selectedImageMaxPixels = targetImageLimits?.maxImagePixels ?: DEFAULT_SELECTED_IMAGE_MAX_PIXELS
    val selectedImageAcceptedMediaTypes = when (state.imageIntakeStatus) {
        DshImageIntakeStatus.SUPPORTED -> state.imageIntake?.acceptedMediaTypes.orEmpty()
        DshImageIntakeStatus.LEGACY -> targetImageLimits?.mediaTypes.orEmpty()
        else -> emptySet()
    }
    val selectedImageSourceMaxBytes = minOf(
        MAX_SELECTED_IMAGE_SOURCE_BYTES.toLong(),
        state.imageIntake?.sourceMaxMessageBytes ?: MAX_SELECTED_IMAGE_SOURCE_BYTES.toLong(),
        Int.MAX_VALUE.toLong(),
    ).toInt()
    val selectedImageSourceMaxDimension = state.imageIntake?.sourceMaxDimension
        ?: DEFAULT_SELECTED_IMAGE_SOURCE_MAX_DIMENSION
    var failedImageUri by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf<String?>(null) }
    var failedImageMessage by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf<String?>(null) }

    fun processSelectedImage(uri: Uri) {
        if (imageImporting) return
        val uriString = uri.toString()
        imageImporting = true
        scope.launch {
            try {
                val selected = runCatching {
                    withContext(Dispatchers.IO) {
                        val declaredType = context.contentResolver.getType(uri)
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            withStagedSelectedImage(
                                input = input,
                                directory = File(context.cacheDir, "dsh-image-intake"),
                                maxBytes = selectedImageSourceMaxBytes.toLong(),
                            ) { source ->
                                selectedImageNormalizationMutex.withLock {
                                    normalizeSelectedImage(
                                        file = source,
                                        declaredMediaType = declaredType,
                                        maxBytes = selectedImageTargetMaxBytes,
                                        maxDimension = selectedImageMaxDimension,
                                        maxPixels = selectedImageMaxPixels,
                                        policyFingerprint = state.imageIntake?.policyFingerprint,
                                        acceptedMediaTypes = selectedImageAcceptedMediaTypes,
                                        sourceMaxDimension = selectedImageSourceMaxDimension,
                                    )
                                }
                            }
                        } ?: error("selected image stream unavailable")
                    }
                }
                selected.onSuccess { normalized ->
                    failedImageUri = null
                    failedImageMessage = null
                    viewModel.addPendingImage(ref, runtime?.generation ?: return@onSuccess, normalized, uri.lastPathSegment)
                }.onFailure { error ->
                    failedImageUri = uriString
                    failedImageMessage = when (error) {
                        is SelectedImageAnimatedException ->
                            "动画图片不能作为视觉附件，请改用文件上传"

                        is SelectedImageTooLargeException -> selectedImageTooLarge

                        is SelectedImageUnsupportedException ->
                            "目标主机不支持此图片格式，请改用文件上传"

                        else -> selectedImageReadFailed
                    }
                }
            } finally {
                imageImporting = false
            }
        }
    }

    // EMUI 9 ignores EXTRA_MIME_TYPES when OpenDocument is given the generic */* type. Use the
    // same ACTION_OPEN_DOCUMENT contract with an explicit image/* type so the picker cannot return
    // an arbitrary document from the "选择图片" action. Persistable read access keeps the file
    // fallback usable after the picker closes.
    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val resultIntent = result.data
        val uri = resultIntent?.data
        if (uri != null) {
            val takeFlags = resultIntent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (takeFlags != 0) {
                runCatching {
                    context.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
            when (state.imageIntakeStatus) {
                DshImageIntakeStatus.UNSUPPORTED -> viewModel.addPendingFile(uri.toString())

                DshImageIntakeStatus.SUPPORTED,
                DshImageIntakeStatus.LEGACY,
                -> processSelectedImage(uri)

                DshImageIntakeStatus.LOADING -> {
                    failedImageUri = uri.toString()
                    failedImageMessage = "正在读取目标主机的图片策略，请稍后重试"
                }

                DshImageIntakeStatus.FAILED -> {
                    failedImageUri = uri.toString()
                    failedImageMessage = "无法确认目标主机的图片策略，请重试或改用文件上传"
                }
            }
        }
    }
    fun launchImagePicker() {
        gallery.launch(
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            },
        )
    }
    val document = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { selected -> viewModel.addPendingFile(selected.toString()) }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) {
            val output = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output)
            viewModel.addPendingImage(output.toByteArray(), "image/jpeg", "camera.jpg")
        }
    }
    val voicePrompt = stringResource(R.string.dsh_voice_input)
    val speechIntent = remember(voicePrompt) {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, voicePrompt)
        }
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val text = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (text.isNullOrBlank()) voiceFailure = true else viewModel.appendRecognizedSpeech(text)
        }
    }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) speech.launch(speechIntent) else voiceFailure = true
    }
    val speechAvailable = remember(context) { SpeechRecognizer.isRecognitionAvailable(context) }
    val startVoiceInput = {
        when {
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> {
                speech.launch(speechIntent)
            }

            else -> microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to listState.lastScrolledBackward }
            .collect { (scrolling, movingToHistory) ->
                if (scrolling && movingToHistory) followLatest = false
                if (!listState.canScrollForward) followLatest = true
            }
    }
    LaunchedEffect(visibleConversation, followLatest, latestListIndex) {
        if (followLatest && latestListIndex >= 0) {
            listState.scrollToItem(latestListIndex, Int.MAX_VALUE)
            // Native Markdown and math are parsed asynchronously. The latest row can grow after
            // the first scroll has completed, so follow its measured height until the user
            // deliberately scrolls back into history.
            snapshotFlow { listState.canScrollForward to listState.isScrollInProgress }
                .collect { (canScrollForward, userScrolling) ->
                    if (canScrollForward && !userScrolling) {
                        listState.scrollToItem(latestListIndex, Int.MAX_VALUE)
                    }
                }
        }
    }
    LaunchedEffect(state.scrollToLatestRequest) {
        if (state.scrollToLatestRequest > 0 && latestListIndex >= 0) {
            followLatest = true
            listState.scrollToItem(latestListIndex, Int.MAX_VALUE)
        }
    }
    LaunchedEffect(imeVisible, composerFocused) {
        if (imeVisible && composerFocused) {
            wasImeVisible = true
        } else if (!imeVisible && wasImeVisible) {
            wasImeVisible = false
            focusManager.clearFocus()
        }
    }
    val backAction = remember(overlay, composerFocused, focusManager, viewModel) {
        {
            when {
                overlay != ConversationOverlay.NONE -> overlay = ConversationOverlay.NONE
                composerFocused -> focusManager.clearFocus()
                else -> viewModel.closeSession()
            }
        }
    }
    SideEffect { onBackActionChange(backAction) }
    Scaffold(
        modifier = modifier.background(Color.Black),
        containerColor = Color.Black,
        topBar = {
            Surface(
                color = Color.Black,
                contentColor = Color(0xFFF2F2F2),
                modifier = Modifier.statusBarsPadding(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = viewModel::closeSession) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.dsh_close))
                    }
                    Surface(
                        modifier = Modifier.weight(1f),
                        color = Color(0xFF242426),
                        contentColor = Color(0xFFF2F2F2),
                        shape = RoundedCornerShape(22.dp),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text(
                                state.selectedSessionTitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    listOfNotNull(workspace?.title, host?.displayName()).joinToString(" · "),
                                    modifier = Modifier.weight(1f, fill = false),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Spacer(Modifier.width(6.dp))
                                HostStatusDot(runtime?.phase)
                            }
                        }
                    }
                    IconButton(onClick = { overlay = ConversationOverlay.STATUS }) {
                        Icon(Icons.Outlined.Computer, stringResource(R.string.dsh_host_status_action))
                    }
                    Box {
                        IconButton(onClick = { overlay = ConversationOverlay.SESSION }) {
                            Icon(Icons.Outlined.MoreVert, stringResource(R.string.dsh_session_menu))
                        }
                        DropdownMenu(
                            expanded = overlay == ConversationOverlay.SESSION,
                            onDismissRequest = { overlay = ConversationOverlay.NONE },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dsh_copy_session_id)) },
                                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                                onClick = {
                                    clipboard.setText(AnnotatedString(ref.sessionId))
                                    overlay = ConversationOverlay.NONE
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dsh_rename_session)) },
                                leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                                onClick = {
                                    overlay = ConversationOverlay.NONE
                                    renameSession = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.dsh_archive_session)) },
                                leadingIcon = { Icon(Icons.Outlined.Archive, null) },
                                onClick = {
                                    overlay = ConversationOverlay.NONE
                                    viewModel.archiveSession(ref)
                                },
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).background(Color.Black).imePadding()) {
            if (state.runtimes[ref.hostId]?.phase == HostConnectionPhase.ONLINE) SessionSyncStatusLine(state.sessionSyncPlugins[ref.hostId])
            Box(Modifier.weight(1f).fillMaxWidth()) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (state.hasMoreHistory) {
                        item("load-more") {
                            TextButton(onClick = viewModel::loadOlderHistory, enabled = !state.isHistoryLoading) {
                                Text(stringResource(R.string.dsh_load_older))
                            }
                        }
                    }
                    if (state.isHistoryLoading && state.conversation.isEmpty()) {
                        item("loading") { Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
                    }
                    items(visibleConversation, key = { it.key }) { item ->
                        ConversationItemCard(item, state, viewModel, ref, workspace?.path)
                    }
                    if (sessionRunning) {
                        item("turn-running") {
                            TurnRunningStatus(
                                startedAtMillis = state.sessionProjection.runningTurn?.startedAtMillis,
                                highlightColor = ComposerActionYellow,
                            )
                        }
                    }
                }
                if (listState.canScrollForward && !followLatest) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp)
                            .size(BackToLatestTouchSize),
                        contentAlignment = Alignment.Center,
                    ) {
                        Surface(
                            modifier = Modifier.size(BackToLatestVisualSize),
                            shape = CircleShape,
                            color = BackToLatestContainerColor,
                        ) {}
                        IconButton(
                            onClick = {
                                followLatest = true
                                scope.launch {
                                    listState.animateScrollToItem(latestListIndex.coerceAtLeast(0), Int.MAX_VALUE)
                                }
                            },
                            modifier = Modifier.size(BackToLatestTouchSize),
                        ) {
                            Icon(
                                Icons.Outlined.KeyboardArrowDown,
                                stringResource(R.string.dsh_back_to_latest),
                                Modifier.size(BackToLatestIconSize),
                                tint = BackToLatestContentColor,
                            )
                        }
                    }
                }
            }
            if (state.sessionProjection.goal.shouldShowGoalDock()) {
                GoalDock(
                    goal = state.sessionProjection.goal,
                    busy = state.isGoalMutationSending,
                    onOpen = { goalDialog = true },
                    onPause = viewModel::pauseGoal,
                    onResume = viewModel::resumeGoal,
                )
            }
            if (state.sessionProjection.todos.isNotEmpty()) {
                TodoPanel(state.sessionProjection.todos)
            }
            val queued = state.queuedItems.filter { it.placement == "queued" }
            if (queued.isNotEmpty()) QueueDock(queued, viewModel)
            val pending = state.pending.firstOrNull { it.session == ref }
            if (pending != null) {
                PendingInteractionPanel(
                    pending = pending,
                    responding = pending.ref in state.respondingInteractionRefs,
                    onApprove = viewModel::approve,
                    onAnswer = viewModel::answer,
                )
            } else {
                ConversationComposer(
                    state,
                    viewModel,
                    onGallery = { launchImagePicker() },
                    onDocument = { document.launch(arrayOf("*/*")) },
                    onCamera = { camera.launch(null) },
                    hostName = host?.displayName().orEmpty(),
                    running = sessionRunning,
                    imageImporting = imageImporting,
                    speechAvailable = speechAvailable,
                    onVoice = startVoiceInput,
                    onGoal = { goalDialog = true },
                    overlay = overlay,
                    onOverlayChange = { overlay = it },
                    onFocusChange = { composerFocused = it },
                )
            }
        }
    }
    if (overlay == ConversationOverlay.STATUS) {
        SessionStatusDialog(
            state = state,
            ref = ref,
            host = host,
            projectPath = workspace?.path,
            onDismiss = { overlay = ConversationOverlay.NONE },
            onOpenFileTransfer = {
                overlay = ConversationOverlay.NONE
                fileTransferOpen = true
            },
            onOpenTerminal = host?.let { target ->
                {
                    overlay = ConversationOverlay.NONE
                    onOpenHost(target)
                }
            },
        )
    }
    if (renameSession) {
        TextEntryDialog(
            title = stringResource(R.string.dsh_rename_session),
            initial = state.selectedSessionTitle,
            onDismiss = { renameSession = false },
            onConfirm = {
                renameSession = false
                viewModel.renameSession(ref, it)
            },
        )
    }
    if (goalDialog) {
        GoalDialog(
            goal = state.sessionProjection.goal,
            busy = state.isGoalMutationSending,
            onDismiss = { goalDialog = false },
            onCreate = {
                viewModel.createGoal(it)
                goalDialog = false
            },
            onPause = viewModel::pauseGoal,
            onResume = viewModel::resumeGoal,
            onClear = {
                viewModel.clearGoal()
                goalDialog = false
            },
        )
    }
    if (voiceFailure) {
        AlertDialog(
            onDismissRequest = { voiceFailure = false },
            confirmButton = { TextButton(onClick = { voiceFailure = false }) { Text(stringResource(R.string.dsh_ok)) } },
            text = { Text(stringResource(R.string.dsh_voice_failed)) },
        )
    }
    if (failedImageUri != null && failedImageMessage != null) {
        AlertDialog(
            onDismissRequest = {
                failedImageUri = null
                failedImageMessage = null
            },
            title = { Text(stringResource(R.string.dsh_image_import_failed)) },
            text = { Text(failedImageMessage.orEmpty()) },
            dismissButton = {
                TextButton(
                    onClick = {
                        val uri = failedImageUri?.let(Uri::parse)
                        failedImageUri = null
                        failedImageMessage = null
                        if (uri != null) viewModel.addPendingFile(uri.toString())
                    },
                ) { Text(stringResource(R.string.dsh_upload_as_file)) }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        failedImageUri = null
                        failedImageMessage = null
                        launchImagePicker()
                    },
                ) { Text(stringResource(R.string.dsh_retry)) }
            },
        )
    }

    state.imageViewer?.let { viewer ->
        AlertDialog(
            onDismissRequest = viewModel::closeImageViewer,
            confirmButton = {
                TextButton(onClick = viewModel::closeImageViewer) { Text(stringResource(R.string.dsh_close)) }
            },
            title = { Text(viewer.name ?: viewer.mediaType) },
            text = {
                val bitmap = rememberDecodedBitmap(viewer.bytes, 1_600)
                if (bitmap != null) {
                    Image(
                        bitmap.asImageBitmap(),
                        null,
                        Modifier.fillMaxWidth().height(420.dp),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(stringResource(R.string.dsh_image_load_failed))
                }
            },
        )
    }
}

internal val BackToLatestContainerColor = Color(0xFF2B2B2F)
internal val BackToLatestContentColor = Color(0xFFF2F2F2)
internal val BackToLatestVisualSize = 36.dp
internal val BackToLatestTouchSize = 48.dp
internal val BackToLatestIconSize = 22.dp

@Composable
private fun SessionStatusDialog(
    state: ConversationUiState,
    ref: DshSessionRef,
    host: Host?,
    projectPath: String?,
    onDismiss: () -> Unit,
    onOpenFileTransfer: () -> Unit,
    onOpenTerminal: (() -> Unit)?,
) {
    val clipboard = LocalClipboardManager.current
    val runtime = state.runtimes[ref.hostId]
    val description = runtime?.description
    val pressure = state.sessionProjection.contextPressure
    val stats = state.sessionProjection.sessionStats
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dsh_session_status)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StatusField(host?.displayName().orEmpty(), hostPhaseLabel(runtime?.phase))
                projectPath?.takeIf { it.isNotBlank() }?.let {
                    StatusField(stringResource(R.string.dsh_project_directory), it)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    StatusField(stringResource(R.string.dsh_session_id), ref.sessionId, Modifier.weight(1f))
                    IconButton(onClick = { clipboard.setText(AnnotatedString(ref.sessionId)) }) {
                        Icon(Icons.Outlined.ContentCopy, stringResource(R.string.dsh_copy_session_id))
                    }
                }
                runtime?.dshVersion?.let { StatusField(stringResource(R.string.dsh_version), it) }
                description?.platform?.let { StatusField(stringResource(R.string.dsh_platform), it) }
                (state.selectedModel?.model ?: runtime?.model)?.let {
                    StatusField(stringResource(R.string.dsh_current_model), it)
                }
                pressure?.let {
                    val used = it.projectedTokens ?: it.pressureTokens
                    val value = if (used != null && it.contextWindow != null && it.contextWindow > 0) {
                        "$used / ${it.contextWindow} (${used * 100 / it.contextWindow}%)"
                    } else {
                        listOfNotNull(it.pressureTokens, it.projectedTokens, it.contextWindow).joinToString(" / ")
                    }
                    if (value.isNotBlank()) StatusField(stringResource(R.string.dsh_context_pressure), value)
                }
                stats?.let {
                    StatusField(
                        stringResource(R.string.dsh_session_stats, it.turns, it.steps, formatDuration(it.llmMs), formatDuration(it.toolMs)),
                        "",
                    )
                }
                if (state.sessionProjection.plan.available) {
                    StatusField(
                        stringResource(R.string.dsh_plan_mode),
                        if (state.sessionProjection.plan.effectiveActive) {
                            stringResource(R.string.dsh_plan_active)
                        } else {
                            stringResource(R.string.dsh_plan_inactive)
                        },
                    )
                }
                runtime?.error?.let { StatusField(stringResource(R.string.dsh_recent_error), it) }
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onOpenFileTransfer) { Text(stringResource(R.string.dsh_file_browser_title)) }
                if (onOpenTerminal != null) {
                    TextButton(onClick = onOpenTerminal) { Text(stringResource(R.string.dsh_open_host_terminal)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dsh_close)) } },
    )
}

@Composable
private fun StatusField(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun formatDuration(milliseconds: Long): String = when {
    milliseconds >= 1_000 -> "%.1fs".format(milliseconds / 1_000.0)
    else -> "${milliseconds}ms"
}

@Composable
private fun QueueDock(items: List<DshQueuedItem>, viewModel: DshHomeViewModel) {
    var editing by remember { mutableStateOf<DshQueuedItem?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp),
        color = Color(0xFF1B1B1D),
        contentColor = Color(0xFFEDEDEF),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, Color(0xFF343438)),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(7.dp).background(ComposerActionYellow, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.dsh_queue_count, items.size),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.KeyboardArrowDown,
                    null,
                    Modifier.size(19.dp),
                    tint = Color(0xFFB9B9BE),
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                items.forEach { item ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        color = Color(0xFF262629),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 5.dp, bottom = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                item.text.ifBlank {
                                    stringResource(
                                        if (item.hasNonTextContent) {
                                            R.string.dsh_queue_non_text
                                        } else {
                                            R.string.dsh_queue_empty
                                        },
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            IconButton(
                                onClick = { viewModel.steerQueuedItem(item.itemId) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Tune,
                                    stringResource(R.string.dsh_queue_steer),
                                    Modifier.size(17.dp),
                                    tint = ComposerActionYellow,
                                )
                            }
                            IconButton(
                                onClick = { editing = item },
                                enabled = item.text.isNotBlank() && !item.hasNonTextContent,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Edit,
                                    stringResource(R.string.dsh_queue_edit),
                                    Modifier.size(17.dp),
                                )
                            }
                            IconButton(
                                onClick = { viewModel.removeQueuedItem(item.itemId) },
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Close,
                                    stringResource(R.string.dsh_remove),
                                    Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    editing?.let { item ->
        TextEntryDialog(
            title = stringResource(R.string.dsh_queue_edit),
            initial = item.text,
            onDismiss = { editing = null },
            onConfirm = { value ->
                editing = null
                viewModel.editQueuedItem(item.itemId, value)
            },
        )
    }
}

@Composable
private fun ConversationItemCard(
    item: ConversationItem,
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    parent: DshSessionRef,
    workspacePath: String?,
) {
    val clipboard = LocalClipboardManager.current
    val firstReadableDrawLoadEpoch = viewModel.historyFirstFrameLoadEpoch(parent)
    val onReadableBodyDraw = firstReadableDrawLoadEpoch?.let { loadEpoch ->
        { viewModel.recordFirstReadableHistoryDraw(parent, loadEpoch) }
    }
    when (item) {
        is ConversationItem.UserMessage -> Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.End,
        ) {
            Surface(
                modifier = Modifier.widthIn(max = 340.dp),
                color = Color(0xFF2B2B2F),
                contentColor = Color(0xFFF3F3F3),
                shape = RoundedCornerShape(18.dp, 18.dp, 5.dp, 18.dp),
            ) {
                Column(Modifier.padding(horizontal = 13.dp, vertical = 9.dp)) {
                    com.dsh.t.remote.ui.conversation.CachedConversationBody(
                        item.text,
                        item.bodyParts,
                        parent,
                        item.key,
                        viewModel::readCachedTextBody,
                        onReadableBodyDraw = onReadableBodyDraw,
                    )
                    ImageReferences(item.images, state, viewModel)
                }
            }
            if (item.isAwaitingServerReceipt()) {
                Text(
                    stringResource(R.string.dsh_message_sending),
                    modifier = Modifier.padding(top = 4.dp, end = 8.dp),
                    color = Color(0xFFB8B8BD),
                    style = MaterialTheme.typography.labelMedium,
                )
            } else if (item.hasUnknownDelivery()) {
                Text(
                    stringResource(R.string.dsh_message_delivery_unknown),
                    modifier = Modifier.padding(top = 4.dp, end = 8.dp),
                    color = Color(0xFFFFC857),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        is ConversationItem.AssistantMessage -> Column(
            Modifier.fillMaxWidth()
                .padding(vertical = 3.dp),
        ) {
            if (item.text.isNotBlank() || item.bodyParts.isNotEmpty()) {
                com.dsh.t.remote.ui.conversation.CachedConversationBody(
                    text = item.text,
                    parts = item.bodyParts,
                    session = parent,
                    readChunk = viewModel::readCachedTextBody,
                    isStreaming = item.isStreamingChunk && selectedSessionIsRunning(state, parent),
                    messageId = item.key,
                    onReadableBodyDraw = onReadableBodyDraw,
                )
            }
            ImageReferences(item.images, state, viewModel)
            if (item.isStreamingChunk && selectedSessionIsRunning(state, parent)) {
                Text(
                    stringResource(R.string.dsh_streaming),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (item.text.isNotBlank() || item.bodyParts.isNotEmpty()) {
                MessageActions(
                    seq = item.lastSeq,
                    session = parent,
                    forkEnabled = state.subagentParent == null,
                    onCopy = { clipboard.setText(AnnotatedString(item.text)) },
                    copyEnabled = item.bodyParts.isEmpty(),
                    viewModel = viewModel,
                )
            }
        }

        is ConversationItem.Reasoning -> ReasoningRow(item, state.conversationTranslations[item.key]?.text, parent, viewModel)

        is ConversationItem.ToolCall -> ExpandableToolCard(
            item,
            state.conversationTranslations[item.key]?.text,
            workspacePath,
            parent,
            viewModel,
        )

        is ConversationItem.SystemSummary -> CompactStatusCard(knownEventSummary(item), item.eventType)

        is ConversationItem.Compaction -> CompactionRow(item)

        is ConversationItem.Failure -> FailureStatusRow(item)

        is ConversationItem.UnknownEvent -> CompactStatusCard(
            stringResource(R.string.dsh_unknown_event, item.eventType),
            item.eventType,
        )

        is ConversationItem.SubAgentCard -> Row(
            modifier = Modifier.fillMaxWidth().clickable {
                viewModel.openSubagent(parent, item)
            }.padding(vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Workspaces, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(9.dp))
            Column(Modifier.weight(1f)) {
                Text(item.name, fontWeight = FontWeight.SemiBold)
                Text(item.status, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                item.summary?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun FailureStatusRow(item: ConversationItem.Failure) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.ErrorOutline,
            null,
            Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.width(8.dp))
        Text(
            item.summary,
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun MessageActions(
    seq: Long?,
    session: DshSessionRef,
    forkEnabled: Boolean,
    onCopy: () -> Unit,
    viewModel: DshHomeViewModel,
    copyEnabled: Boolean = true,
) {
    var menu by remember { mutableStateOf(false) }
    val safeSeq = seq?.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.toInt()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        if (copyEnabled) {
            IconButton(
                onClick = onCopy,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    Icons.Outlined.ContentCopy,
                    stringResource(R.string.dsh_copy_message),
                    modifier = Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (forkEnabled && safeSeq != null) {
            Box {
                IconButton(onClick = { menu = true }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Outlined.MoreVert,
                        stringResource(R.string.dsh_session_menu),
                        modifier = Modifier.size(17.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    if (copyEnabled) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_copy_message)) },
                            onClick = {
                                menu = false
                                onCopy()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.dsh_fork_from_message)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.CallSplit, null) },
                        onClick = {
                            menu = false
                            viewModel.forkSession(session, safeSeq)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ReasoningRow(item: ConversationItem.Reasoning, translatedText: String?, session: DshSessionRef, viewModel: DshHomeViewModel) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(!item.collapsed) }
    Row(
        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(Icons.Outlined.Tune, null, Modifier.size(17.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        Text(
            stringResource(R.string.dsh_reasoning),
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelLarge,
            color = Color(0xFFE8E8E8),
        )
        Text(" · ", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            compactMarkdownSummary(translatedText ?: item.text),
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
            maxLines = if (expanded && item.bodyParts.isEmpty()) Int.MAX_VALUE else 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (expanded && item.bodyParts.isNotEmpty()) {
        com.dsh.t.remote.ui.conversation.CachedConversationBody(
            item.text,
            item.bodyParts,
            session,
            item.key,
            viewModel::readCachedTextBody,
        )
    }
}

internal fun isConversationItemVisible(item: ConversationItem): Boolean {
    if (item is ConversationItem.AssistantMessage && item.text.isBlank() && item.bodyParts.isEmpty() && item.images.isEmpty()) return false
    val messageText = when (item) {
        is ConversationItem.AssistantMessage -> item.text
        is ConversationItem.UserMessage -> item.text
        else -> null
    }
    if (messageText?.let(::isInternalSystemReminder) == true) return false
    if (item !is ConversationItem.SystemSummary && item !is ConversationItem.UnknownEvent) return true
    val eventType = item.eventType.lowercase()
    return eventType !in CONVERSATION_NOISE_EVENTS &&
        !eventType.startsWith("request/") &&
        !eventType.startsWith("session/")
}

private fun isInternalSystemReminder(text: String): Boolean = (text.contains("<system-reminder>") && text.contains("</system-reminder>")) ||
    text.trimStart().startsWith("Current runtime context. This snapshot supersedes earlier runtime-context snapshots.")

private val CONVERSATION_NOISE_EVENTS = setOf(
    "model/selection",
    "turn/start",
    "turn/end",
    "step/start",
    "step/end",
    "request/header",
    "request/context",
    "permission/preset",
    "sandbox/mode",
    "approval/policy",
    "agent-preset/selected",
    "agent/inbox/spliced",
    "plan/mode",
    "session/end-seed",
    "session/title",
    "session/title-llm-request",
)

@Composable
private fun knownEventSummary(item: ConversationItem.SystemSummary): String = when (item.eventType.lowercase()) {
    "approval/asked" -> stringResource(R.string.dsh_event_approval_asked)

    "approval/decided" -> when (item.summary.lowercase()) {
        "allowed-once" -> stringResource(R.string.dsh_event_approval_allowed_once)
        "allowed", "allowed-always" -> stringResource(R.string.dsh_event_approval_allowed)
        "rejected", "denied" -> stringResource(R.string.dsh_event_approval_rejected)
        "cancelled", "canceled" -> stringResource(R.string.dsh_event_approval_cancelled)
        else -> stringResource(R.string.dsh_event_approval_decided)
    }

    "command/run" -> stringResource(R.string.dsh_event_command_run)

    "command/done" -> stringResource(R.string.dsh_event_command_done)

    "compaction/start", "compaction/prune", "compaction/summary" ->
        stringResource(R.string.dsh_event_compaction)

    "compaction/end" -> stringResource(R.string.dsh_event_compaction_done)

    "goal/change" -> stringResource(R.string.dsh_event_goal_change)

    "llm/retry", "llm/retry-started" -> stringResource(R.string.dsh_event_model_retry)

    "hook/invoked" -> stringResource(R.string.dsh_event_hook_invoked)

    "hook/result" -> stringResource(R.string.dsh_event_hook_result)

    "schedule/change" -> stringResource(R.string.dsh_event_schedule_change)

    "team/member", "team/task" -> stringResource(R.string.dsh_event_team_update)

    else -> item.summary
}

private fun selectedSessionIsRunning(state: ConversationUiState, session: DshSessionRef): Boolean = state.hostData[session.hostId]?.sessions?.firstOrNull { it.ref == session }?.running == true

@Composable
private fun ImageReferences(
    images: List<com.dsh.t.remote.ui.conversation.ConversationImageReference>,
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
) {
    images.forEach { image ->
        LaunchedEffect(image.uri) { viewModel.loadConversationThumbnail(image.uri) }
        val bytes = image.uri?.let(state.attachmentThumbnails::get)
        val bitmap = rememberDecodedBitmap(bytes, 256)
        Surface(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp).clickable {
                viewModel.openConversationImage(image.uri)
            },
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = RoundedCornerShape(8.dp),
        ) {
            Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (bitmap == null) {
                    Icon(Icons.Outlined.Image, null)
                } else {
                    Image(
                        bitmap.asImageBitmap(),
                        null,
                        Modifier.size(72.dp),
                        contentScale = ContentScale.Crop,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(image.name ?: image.mediaType, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ExpandableToolCard(
    item: ConversationItem.ToolCall,
    translatedSummary: String?,
    workspacePath: String?,
    session: DshSessionRef,
    viewModel: DshHomeViewModel,
) {
    var expanded by rememberSaveable(session, item.key) { mutableStateOf(false) }
    val detailsKey = remember(session, item.detailRef) { item.detailRef?.let { DshToolDetailsKey(session, it) } }
    LaunchedEffect(expanded, detailsKey) {
        detailsKey?.let { key ->
            if (expanded) viewModel.loadToolDetails(key) else viewModel.releaseToolDetails(key)
        }
    }
    DisposableEffect(detailsKey) {
        onDispose { detailsKey?.let(viewModel::releaseToolDetails) }
    }
    val failed = item.failureKind != null || item.status.equals("failed", true) || item.status.equals("error", true)
    val activityColor = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(vertical = 5.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (item.toolName.contains("bash", true) || item.toolName.contains("shell", true)) {
                    Icons.Outlined.Terminal
                } else {
                    Icons.Outlined.Tune
                },
                null,
                Modifier.size(17.dp),
                tint = activityColor,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                item.toolName.replaceFirstChar { it.uppercase() },
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge,
                color = if (failed) MaterialTheme.colorScheme.error else Color(0xFFE8E8E8),
            )
            val failureDescription = when (item.failureKind) {
                ToolFailureKind.APPROVAL_CANCELLED -> stringResource(R.string.dsh_tool_approval_cancelled)
                ToolFailureKind.APPROVAL_REJECTED -> stringResource(R.string.dsh_tool_approval_rejected)
                ToolFailureKind.OTHER -> stringResource(R.string.dsh_tool_failed)
                null -> null
            }
            val description = failureDescription ?: translatedSummary
                ?: item.summary?.let { compactToolTarget(it, workspacePath) }
                ?: item.status.takeUnless { it.equals("unknown", true) }
            if (description != null) {
                Text(" · ", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    description,
                    modifier = Modifier.weight(1f),
                    color = activityColor,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = if (expanded) Int.MAX_VALUE else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.KeyboardArrowDown,
                null,
                Modifier.size(17.dp),
                tint = activityColor,
            )
        }
        if (expanded) {
            detailsKey?.let { key ->
                val detailsStates by viewModel.toolDetailsStates.collectAsStateWithLifecycle()
                ToolDetailsContent(key, detailsStates[key] ?: DshToolDetailsLoadState.Idle, viewModel)
            }
            item.detail?.let {
                SelectionContainer {
                    Text(
                        it,
                        Modifier.padding(start = 25.dp, top = 7.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun ToolDetailsContent(key: DshToolDetailsKey, state: DshToolDetailsLoadState, viewModel: DshHomeViewModel) {
    Column(Modifier.fillMaxWidth().padding(start = 25.dp, top = 7.dp)) {
        val body = when (state) {
            is DshToolDetailsLoadState.Ready -> state.text
            is DshToolDetailsLoadState.Loading -> state.cachedText
            is DshToolDetailsLoadState.Offline -> state.cachedText
            is DshToolDetailsLoadState.Failed -> state.cachedText
            DshToolDetailsLoadState.Idle -> null
        }
        body?.let { text ->
            SelectionContainer {
                Text(
                    text.ifEmpty { stringResource(R.string.dsh_tool_detail_empty) },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        when (state) {
            is DshToolDetailsLoadState.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.dsh_tool_detail_loading), Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelMedium)
                TextButton(onClick = { viewModel.cancelToolDetails(key) }) { Text(stringResource(R.string.dsh_tool_detail_cancel)) }
            }

            is DshToolDetailsLoadState.Ready -> {
                Text(
                    stringResource(R.string.dsh_tool_detail_cached),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row {
                    if (state.previousOffset != null) {
                        TextButton(onClick = { viewModel.previousToolDetails(key) }) {
                            Text(stringResource(R.string.dsh_tool_detail_previous))
                        }
                    }
                    if (state.hasMore) {
                        TextButton(onClick = { viewModel.nextToolDetails(key) }) {
                            Text(stringResource(R.string.dsh_tool_detail_next))
                        }
                    }
                }
            }

            else -> {
                Text(
                    stringResource(
                        when (state) {
                            is DshToolDetailsLoadState.Offline -> R.string.dsh_tool_detail_offline
                            is DshToolDetailsLoadState.Failed -> R.string.dsh_tool_detail_failed
                            else -> R.string.dsh_tool_detail_not_loaded
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = { viewModel.retryToolDetails(key) }) { Text(stringResource(R.string.dsh_tool_detail_retry)) }
            }
        }
    }
}

internal fun compactToolTarget(summary: String, workspacePath: String?): String {
    val root = workspacePath?.replace('\\', '/')?.trimEnd('/')?.takeIf(String::isNotBlank) ?: return summary
    val normalized = summary.replace('\\', '/')
    val ignoreCase = root.length >= 2 && root[1] == ':'
    return when {
        normalized.equals(root, ignoreCase = ignoreCase) -> "."
        normalized.startsWith("$root/", ignoreCase = ignoreCase) -> normalized.substring(root.length + 1)
        else -> summary
    }
}

@Composable
private fun CompactionRow(item: ConversationItem.Compaction) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    val canExpand = !item.summary.isNullOrBlank()
    val detail = when {
        item.shadowedItemCount != null && item.shadowedTokenCount != null -> stringResource(
            R.string.dsh_compaction_counts,
            item.shadowedItemCount,
            item.shadowedTokenCount,
        )

        canExpand -> stringResource(R.string.dsh_compaction_expand)

        else -> stringResource(R.string.dsh_compaction_unavailable)
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = canExpand) { expanded = !expanded }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Tune, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(R.string.dsh_compaction_title),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(" · $detail", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.weight(1f))
            if (canExpand) {
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.KeyboardArrowDown,
                    null,
                    Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (expanded && canExpand) {
            Column(Modifier.padding(start = 24.dp, top = 4.dp)) {
                ConversationMarkdown(item.summary.orEmpty(), messageId = item.key)
            }
        }
    }
}

@Composable
private fun GoalDock(
    goal: DshGoalProjectionUi,
    busy: Boolean,
    onOpen: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
) {
    val phaseLabel = when (goal.phase) {
        "active" -> stringResource(R.string.dsh_goal_phase_active)
        "paused" -> stringResource(R.string.dsh_goal_phase_paused)
        "blocked" -> stringResource(R.string.dsh_goal_phase_blocked)
        else -> stringResource(R.string.dsh_goal_phase_unknown)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
        color = Color(0xFF1C1C1E),
        contentColor = Color(0xFFF2F2F2),
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 12.dp, end = 5.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Flag, null, Modifier.size(17.dp), tint = ComposerActionYellow)
            Spacer(Modifier.width(8.dp))
            Text(phaseLabel, color = ComposerActionYellow, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.labelLarge)
            Text(" · ", color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                goal.objective.orEmpty(),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelLarge,
            )
            if (busy) {
                CircularProgressIndicator(Modifier.padding(horizontal = 8.dp).size(16.dp), strokeWidth = 2.dp)
            } else if (goal.phase == "active") {
                IconButton(onClick = onPause, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.Pause, stringResource(R.string.dsh_goal_pause), Modifier.size(17.dp))
                }
            } else if (goal.phase == "paused") {
                IconButton(onClick = onResume, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Outlined.PlayArrow, stringResource(R.string.dsh_goal_resume), Modifier.size(17.dp))
                }
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(17.dp))
        }
    }
}

@Composable
private fun TodoPanel(todos: List<ConversationTodoItem>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val completed = todos.count { it.status == ConversationTodoStatus.COMPLETED }
    val active = todos.count { it.status == ConversationTodoStatus.IN_PROGRESS }
    val pending = todos.count { it.status == ConversationTodoStatus.PENDING }
    val progress = listOfNotNull(
        completed.takeIf { it > 0 }?.let { stringResource(R.string.dsh_todo_done, it) },
        active.takeIf { it > 0 }?.let { stringResource(R.string.dsh_todo_active, it) },
        pending.takeIf { it > 0 }?.let { stringResource(R.string.dsh_todo_pending, it) },
    ).joinToString(" · ")

    Surface(
        modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded },
        color = Color(0xFF1C1C1E),
        contentColor = Color(0xFFF2F2F2),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Tune, null, Modifier.size(17.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.dsh_todo_title),
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.labelLarge,
                )
                if (progress.isNotBlank()) {
                    Text(" · $progress", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.KeyboardArrowDown,
                    null,
                    Modifier.size(17.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                todos.forEach { todo ->
                    Row(
                        Modifier.fillMaxWidth().padding(start = 25.dp, top = 7.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        val marker = when (todo.status) {
                            ConversationTodoStatus.COMPLETED -> "✓"
                            ConversationTodoStatus.IN_PROGRESS -> "◉"
                            ConversationTodoStatus.PENDING -> "○"
                        }
                        Text(marker, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            todo.content,
                            modifier = Modifier.weight(1f),
                            color = if (todo.status == ConversationTodoStatus.COMPLETED) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                Color(0xFFF2F2F2)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactStatusCard(text: String, eventType: String) {
    val reasoning = eventType.equals("assistant/reasoning", ignoreCase = true)
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Tune, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(8.dp))
        if (reasoning) {
            Text(
                "Think",
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge,
            )
            Text(" · ", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(
            text,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ConversationComposer(
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    onGallery: () -> Unit,
    onDocument: () -> Unit,
    onCamera: () -> Unit,
    hostName: String,
    running: Boolean,
    imageImporting: Boolean,
    speechAvailable: Boolean,
    onVoice: () -> Unit,
    onGoal: () -> Unit,
    overlay: ConversationOverlay,
    onOverlayChange: (ConversationOverlay) -> Unit,
    onFocusChange: (Boolean) -> Unit,
) {
    val focusRequester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    var confirmFullAccess by remember { mutableStateOf(false) }
    var modelPage by remember { mutableStateOf("root") }
    val session = state.selectedSession
    var fieldValue by rememberSaveable(
        session?.hostId?.value,
        session?.sessionId,
        stateSaver = TextFieldValue.Saver,
    ) {
        mutableStateOf(
            TextFieldValue(
                text = state.prompt,
                selection = TextRange(state.prompt.length),
            ),
        )
    }
    LaunchedEffect(state.prompt) {
        fieldValue = reconcileComposerFieldValue(fieldValue, state.prompt)
    }
    val hasReadyFile = state.pendingFiles.any {
        it.state == com.dsh.t.remote.data.DshFileUploadState.COMPLETED && !it.serverPath.isNullOrBlank()
    }
    val hasDraft = fieldValue.text.isNotBlank() || state.pendingImages.isNotEmpty() || hasReadyFile
    val presentation = composerPresentation(
        focused,
        fieldValue.text.isNotBlank(),
        state.pendingImages.isNotEmpty() || state.pendingFiles.isNotEmpty(),
        running,
    )
    val online = state.selectedSession?.hostId?.let(state.runtimes::get)?.phase == HostConnectionPhase.ONLINE
    val placeholder = when {
        state.sessionProjection.plan.effectiveActive -> stringResource(R.string.dsh_plan_prompt)
        hostName.isNotBlank() -> stringResource(R.string.dsh_work_on_host, hostName)
        else -> stringResource(R.string.dsh_prompt_placeholder)
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
        color = Color(0xFF222224),
        contentColor = Color(0xFFF2F2F2),
        shape = RoundedCornerShape(if (presentation == ComposerPresentation.COMPACT) 28.dp else 24.dp),
        shadowElevation = 1.dp,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp)) {
            if (state.pendingImages.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    state.pendingImages.forEach { image -> PendingImagePreview(image, viewModel::removePendingImage) }
                }
            }
            if (state.pendingFiles.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    state.pendingFiles.forEach { file ->
                        PendingFilePreview(
                            file = file,
                            onRemove = viewModel::removePendingFile,
                            onRetry = viewModel::retryPendingFile,
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (presentation == ComposerPresentation.COMPACT) {
                    ComposerAddMenu(
                        state,
                        viewModel,
                        onGallery,
                        onDocument,
                        onCamera,
                        overlay,
                        onOverlayChange,
                        enabled = online,
                        onGoal = onGoal,
                        onSlash = {
                            viewModel.insertSlashCommandPrefix()
                            focusRequester.requestFocus()
                        },
                    )
                }
                TextField(
                    value = fieldValue,
                    onValueChange = { value ->
                        fieldValue = value
                        viewModel.updatePrompt(value.text)
                    },
                    modifier = Modifier.weight(1f).focusRequester(focusRequester).onFocusChanged {
                        focused = it.isFocused
                        onFocusChange(it.isFocused)
                    },
                    enabled = online,
                    minLines = 1,
                    maxLines = if (presentation == ComposerPresentation.COMPACT) 1 else 5,
                    placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    colors = TextFieldDefaults.colors(
                        focusedTextColor = Color(0xFFF2F2F2),
                        unfocusedTextColor = Color(0xFFF2F2F2),
                        disabledTextColor = Color(0xFF8A8A8E),
                        cursorColor = Color(0xFFF2F2F2),
                        focusedPlaceholderColor = Color(0xFFAAAAB0),
                        unfocusedPlaceholderColor = Color(0xFFAAAAB0),
                        disabledPlaceholderColor = Color(0xFF77777D),
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        disabledIndicatorColor = Color.Transparent,
                    ),
                )
                if (presentation == ComposerPresentation.COMPACT) {
                    ModelConfigurationMenu(
                        state = state,
                        viewModel = viewModel,
                        overlay = overlay,
                        onOverlayChange = onOverlayChange,
                        page = modelPage,
                        enabled = online,
                        compact = true,
                        onPageChange = { modelPage = it },
                    )
                }
                if (presentation == ComposerPresentation.COMPACT && speechAvailable && online) {
                    IconButton(onClick = onVoice) { Icon(Icons.Outlined.Mic, stringResource(R.string.dsh_voice_input)) }
                }
            }
            if (presentation == ComposerPresentation.EXPANDED) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    ComposerAddMenu(
                        state,
                        viewModel,
                        onGallery,
                        onDocument,
                        onCamera,
                        overlay,
                        onOverlayChange,
                        enabled = online,
                        onGoal = onGoal,
                        onSlash = {
                            viewModel.insertSlashCommandPrefix()
                            focusRequester.requestFocus()
                        },
                    )
                    PermissionMenu(state, viewModel, overlay, onOverlayChange, enabled = online) {
                        confirmFullAccess = true
                    }
                    if (state.sessionProjection.plan.effectiveActive) {
                        AssistChip(
                            onClick = { viewModel.setPlanMode(false) },
                            enabled = !state.isPlanCommandSending,
                            label = { Text(stringResource(R.string.dsh_plan_active)) },
                            trailingIcon = { Icon(Icons.Outlined.Close, null, Modifier.size(15.dp)) },
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    if (running) {
                        PromptModeSelector(
                            promptMode = state.promptMode,
                            onPromptModeChange = viewModel::setPromptMode,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (imageImporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    ModelConfigurationMenu(
                        state,
                        viewModel,
                        overlay,
                        onOverlayChange,
                        modelPage,
                        enabled = online,
                        compact = true,
                    ) { modelPage = it }
                    if (running) {
                        ComposerPrimaryActionButton(
                            onClick = viewModel::cancelSession,
                            enabled = online,
                            contentDescription = stringResource(R.string.dsh_cancel_session),
                            icon = { description -> Icon(Icons.Filled.Stop, description, Modifier.size(16.dp)) },
                        )
                        Spacer(Modifier.width(5.dp))
                    }
                    when {
                        hasDraft -> ComposerPrimaryActionButton(
                            onClick = viewModel::sendPrompt,
                            enabled = online,
                            contentDescription = stringResource(R.string.dsh_send_prompt),
                            icon = { description -> Icon(Icons.Outlined.ArrowUpward, description, Modifier.size(16.dp)) },
                        )

                        !running && speechAvailable && online -> IconButton(onClick = onVoice) {
                            Icon(Icons.Outlined.Mic, stringResource(R.string.dsh_voice_input))
                        }
                    }
                }
            }
        }
    }
    if (confirmFullAccess) {
        AlertDialog(
            onDismissRequest = { confirmFullAccess = false },
            title = { Text(stringResource(R.string.dsh_permission_full)) },
            text = { Text(stringResource(R.string.dsh_permission_full_warning)) },
            dismissButton = {
                TextButton(onClick = { confirmFullAccess = false }) { Text(stringResource(R.string.dsh_cancel)) }
            },
            confirmButton = {
                Button(onClick = {
                    confirmFullAccess = false
                    viewModel.selectPermissionPreset("danger-full-access")
                }) { Text(stringResource(R.string.dsh_confirm_full_access)) }
            },
        )
    }
}

@Composable
private fun PromptModeSelector(
    promptMode: String,
    onPromptModeChange: (String) -> Unit,
) {
    Surface(
        color = Color(0xFF303034),
        contentColor = Color(0xFFC9C9CE),
        shape = RoundedCornerShape(18.dp),
    ) {
        Row(Modifier.padding(2.dp)) {
            PromptModeSegment(
                label = stringResource(R.string.dsh_prompt_queue),
                selected = promptMode == "queue",
                onClick = { onPromptModeChange("queue") },
            )
            PromptModeSegment(
                label = stringResource(R.string.dsh_prompt_steer),
                selected = promptMode == "steer",
                onClick = { onPromptModeChange("steer") },
            )
        }
    }
}

@Composable
private fun PromptModeSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        modifier = Modifier.clickable(onClick = onClick),
        color = if (selected) ComposerActionYellow else Color.Transparent,
        contentColor = if (selected) Color(0xFF171717) else Color(0xFFC3C3C8),
        shape = RoundedCornerShape(15.dp),
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

@Composable
private fun ComposerPrimaryActionButton(
    onClick: () -> Unit,
    enabled: Boolean,
    contentDescription: String,
    icon: @Composable (String) -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(ComposerPrimaryActionTouchSize),
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = Color.Transparent,
            contentColor = Color(0xFF111111),
            disabledContainerColor = Color.Transparent,
            disabledContentColor = Color(0xFF8C897A),
        ),
    ) {
        Box(
            modifier = Modifier
                .size(ComposerPrimaryActionSize)
                .background(
                    if (enabled) ComposerActionYellow else Color(0xFF4A4736),
                    CircleShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            icon(contentDescription)
        }
    }
}

@Composable
private fun ComposerAddMenu(
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    onGallery: () -> Unit,
    onDocument: () -> Unit,
    onCamera: () -> Unit,
    overlay: ConversationOverlay,
    onOverlayChange: (ConversationOverlay) -> Unit,
    enabled: Boolean,
    onGoal: () -> Unit,
    onSlash: () -> Unit,
) {
    Box {
        IconButton(
            onClick = { onOverlayChange(ConversationOverlay.ADD) },
            enabled = enabled,
            modifier = Modifier.size(40.dp),
        ) {
            Icon(Icons.Outlined.Add, null)
        }
        DropdownMenu(
            expanded = overlay == ConversationOverlay.ADD,
            onDismissRequest = { onOverlayChange(ConversationOverlay.NONE) },
            properties = PopupProperties(focusable = false),
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dsh_choose_image)) },
                leadingIcon = { Icon(Icons.Outlined.Image, null) },
                onClick = {
                    onOverlayChange(ConversationOverlay.NONE)
                    onGallery()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dsh_choose_file)) },
                leadingIcon = { Icon(Icons.Outlined.Folder, null) },
                onClick = {
                    onOverlayChange(ConversationOverlay.NONE)
                    onDocument()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dsh_take_photo)) },
                leadingIcon = { Icon(Icons.Outlined.PhotoCamera, null) },
                onClick = {
                    onOverlayChange(ConversationOverlay.NONE)
                    onCamera()
                },
            )
            if (state.sessionProjection.plan.available) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.dsh_plan_mode)) },
                    onClick = {
                        onOverlayChange(ConversationOverlay.NONE)
                        viewModel.setPlanMode(!state.sessionProjection.plan.effectiveActive)
                    },
                    trailingIcon = {
                        if (state.sessionProjection.plan.effectiveActive) Text("✓")
                    },
                )
            }
            if (state.sessionProjection.goal.available) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.dsh_goal_mode)) },
                    onClick = {
                        onOverlayChange(ConversationOverlay.NONE)
                        onGoal()
                    },
                    trailingIcon = {
                        if (state.sessionProjection.goal.objective != null) Text("✓")
                    },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.dsh_slash_command)) },
                onClick = {
                    onOverlayChange(ConversationOverlay.NONE)
                    onSlash()
                },
            )
        }
    }
}

@Composable
private fun ModelConfigurationMenu(
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    overlay: ConversationOverlay,
    onOverlayChange: (ConversationOverlay) -> Unit,
    page: String,
    enabled: Boolean,
    compact: Boolean,
    onPageChange: (String) -> Unit,
) {
    val selected = state.selectedModel
    val currentOption = state.modelOptions.firstOrNull {
        selected != null && it.provider == selected.provider && it.model == selected.model
    }
    val showProgress = shouldShowModelProgress(state.isModelSelecting)
    val progressDescription = stringResource(R.string.dsh_model_selecting)
    val selectedLabel = selected?.let { model -> model.reasoningEffort?.let { "${model.model} · $it" } ?: model.model }
        ?: stringResource(if (state.isModelLoading) R.string.dsh_model_loading else R.string.dsh_model_select)
    val buttonLabel = if (state.isModelSelectionWaitingLong && selected != null) {
        "$selectedLabel · ${stringResource(R.string.dsh_model_waiting_long)}"
    } else {
        selectedLabel
    }
    Box {
        TextButton(
            onClick = {
                onPageChange("root")
                onOverlayChange(ConversationOverlay.MODEL)
            },
            enabled = enabled && !state.isModelSelecting,
            modifier = if (compact) {
                Modifier.widthIn(max = if (state.isModelSelectionWaitingLong) 180.dp else 96.dp)
            } else {
                Modifier
            },
            contentPadding = if (compact) PaddingValues(horizontal = 4.dp, vertical = 0.dp) else PaddingValues(horizontal = 12.dp),
        ) {
            if (showProgress) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp).semantics { contentDescription = progressDescription },
                    strokeWidth = 1.5.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(4.dp))
            }
            Text(
                buttonLabel,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(
            expanded = overlay == ConversationOverlay.MODEL,
            onDismissRequest = { onOverlayChange(ConversationOverlay.NONE) },
            properties = PopupProperties(focusable = false),
        ) {
            when (page) {
                "models" -> state.modelOptions.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(option.modelName) },
                        trailingIcon = {
                            if (selected != null && option.model == selected.model && option.provider == selected.provider) Text("✓")
                        },
                        onClick = {
                            viewModel.selectModel(option)
                            onOverlayChange(ConversationOverlay.NONE)
                        },
                    )
                }

                "presets" -> state.agentPresets.forEach { preset ->
                    DropdownMenuItem(
                        text = { Text(preset.name ?: preset.id) },
                        trailingIcon = { if (preset.id == state.selectedAgentPreset) Text("✓") },
                        onClick = {
                            viewModel.selectAgentPreset(preset)
                            onOverlayChange(ConversationOverlay.NONE)
                        },
                    )
                }

                else -> {
                    if (state.isModelSelectionWaitingLong) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_model_waiting_long)) },
                            enabled = false,
                            onClick = {},
                        )
                    }
                    state.modelError?.let { message ->
                        DropdownMenuItem(
                            text = { Text(message, color = MaterialTheme.colorScheme.error) },
                            trailingIcon = { Text(stringResource(R.string.dsh_retry)) },
                            onClick = viewModel::retryModels,
                        )
                        HorizontalDivider()
                    }
                    if (currentOption != null && currentOption.reasoningEfforts.isNotEmpty()) {
                        currentOption.reasoningEfforts.forEach { effort ->
                            DropdownMenuItem(
                                text = { Text(effort) },
                                trailingIcon = { if (effort == selected?.reasoningEffort) Text("✓") },
                                onClick = {
                                    viewModel.selectModel(currentOption, effort)
                                    onOverlayChange(ConversationOverlay.NONE)
                                },
                            )
                        }
                        HorizontalDivider()
                    }
                    if (state.modelOptions.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_model_select)) },
                            trailingIcon = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null) },
                            onClick = { onPageChange("models") },
                        )
                    }
                    if (state.agentPresets.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_agent_preset)) },
                            trailingIcon = { Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null) },
                            onClick = { onPageChange("presets") },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionMenu(
    state: ConversationUiState,
    viewModel: DshHomeViewModel,
    overlay: ConversationOverlay,
    onOverlayChange: (ConversationOverlay) -> Unit,
    enabled: Boolean,
    onConfirmFullAccess: () -> Unit,
) {
    val availablePresets = state.sessionProjection.permissionOptions.ifEmpty {
        listOf("workspace-write", "danger-full-access")
    }
    Box {
        IconButton(
            onClick = { onOverlayChange(ConversationOverlay.PERMISSION) },
            enabled = enabled && !state.isPermissionSelecting,
            modifier = Modifier.size(40.dp),
        ) {
            if (state.isPermissionSelecting) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                Icon(Icons.Outlined.Settings, permissionLabel(state.permissionPreset))
            }
        }
        DropdownMenu(
            expanded = overlay == ConversationOverlay.PERMISSION,
            onDismissRequest = { onOverlayChange(ConversationOverlay.NONE) },
            properties = PopupProperties(focusable = false),
        ) {
            if ("read-only" in availablePresets) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(R.string.dsh_permission_read_only))
                            Text(stringResource(R.string.dsh_permission_read_only_detail), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = { if (state.permissionPreset == "read-only") Text("✓") },
                    onClick = {
                        onOverlayChange(ConversationOverlay.NONE)
                        viewModel.selectPermissionPreset("read-only")
                    },
                )
            }
            if ("workspace-write" in availablePresets) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(R.string.dsh_permission_workspace))
                            Text(stringResource(R.string.dsh_permission_workspace_detail), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = { if (state.permissionPreset == "workspace-write") Text("✓") },
                    onClick = {
                        onOverlayChange(ConversationOverlay.NONE)
                        viewModel.selectPermissionPreset("workspace-write")
                    },
                )
            }
            if ("danger-full-access" in availablePresets) {
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(stringResource(R.string.dsh_permission_full), color = MaterialTheme.colorScheme.error)
                            Text(stringResource(R.string.dsh_permission_full_detail), style = MaterialTheme.typography.bodySmall)
                        }
                    },
                    trailingIcon = { if (state.permissionPreset == "danger-full-access") Text("✓") },
                    onClick = {
                        onOverlayChange(ConversationOverlay.NONE)
                        onConfirmFullAccess()
                    },
                )
            }
            if (state.permissionPreset !in availablePresets) {
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.dsh_permission_custom)) },
                    trailingIcon = { Text("✓") },
                    enabled = false,
                    onClick = {},
                )
            }
        }
    }
}

@Composable
private fun permissionLabel(preset: String): String = when (preset) {
    "read-only" -> stringResource(R.string.dsh_permission_read_only)
    "workspace-write" -> stringResource(R.string.dsh_permission_workspace)
    "danger-full-access" -> stringResource(R.string.dsh_permission_full)
    else -> stringResource(R.string.dsh_permission_custom)
}

@Composable
private fun PendingImagePreview(image: PendingImageUi, onRemove: (String) -> Unit) {
    val bitmap = rememberDecodedBitmap(image.bytes, 144)
    val dimensions = if (image.width != null && image.height != null) {
        "${image.width}×${image.height}"
    } else {
        null
    }
    val badge = listOfNotNull(
        stringResource(R.string.dsh_image_adapted).takeIf { image.adapted },
        dimensions,
    ).joinToString(" · ").takeIf { it.isNotEmpty() }
    Box(Modifier.size(72.dp)) {
        if (bitmap != null) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Surface(Modifier.fillMaxSize()) { Icon(Icons.Outlined.Image, null, Modifier.padding(20.dp)) }
        }
        if (badge != null) {
            Surface(
                modifier = Modifier.align(Alignment.BottomStart).padding(2.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                shape = RoundedCornerShape(4.dp),
            ) {
                Text(
                    badge,
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(
            onClick = { onRemove(image.reference) },
            modifier = Modifier.align(Alignment.TopEnd).size(28.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f)),
        ) { Icon(Icons.Outlined.Close, null, Modifier.size(16.dp)) }
    }
}

/** Parameter-only card keeps upload state rendering testable without an Activity or document provider. */
@Composable
private fun PendingFilePreview(
    file: PendingFileUi,
    onRemove: (String) -> Unit,
    onRetry: (String) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Folder, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(file.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${fileTransferStatusLabel(file.state)} · ${file.progressPercent}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                file.serverPath?.let { path ->
                    Text(
                        "@$path",
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                file.errorMessage?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (file.state in setOf(
                    com.dsh.t.remote.data.DshFileUploadState.PAUSED,
                    com.dsh.t.remote.data.DshFileUploadState.FAILED,
                )
            ) {
                IconButton(onClick = { onRetry(file.transferId) }) {
                    Icon(Icons.Outlined.Refresh, stringResource(R.string.dsh_retry))
                }
            }
            IconButton(onClick = { onRemove(file.transferId) }) {
                Icon(Icons.Outlined.Close, stringResource(R.string.dsh_close))
            }
        }
    }
}

internal fun fileTransferStatusLabel(state: com.dsh.t.remote.data.DshFileUploadState): String = when (state) {
    com.dsh.t.remote.data.DshFileUploadState.QUEUED -> "等待上传"
    com.dsh.t.remote.data.DshFileUploadState.UPLOADING -> "上传中"
    com.dsh.t.remote.data.DshFileUploadState.VERIFYING -> "校验中"
    com.dsh.t.remote.data.DshFileUploadState.COMPLETED -> "已完成"
    com.dsh.t.remote.data.DshFileUploadState.PAUSED -> "已暂停"
    com.dsh.t.remote.data.DshFileUploadState.DELETING -> "删除中"
    com.dsh.t.remote.data.DshFileUploadState.FAILED -> "上传失败"
    com.dsh.t.remote.data.DshFileUploadState.SENT -> "已发送"
}

@Composable
private fun rememberDecodedBitmap(bytes: ByteArray?, maxDimension: Int): Bitmap? {
    val bitmap by produceState<Bitmap?>(initialValue = null, bytes, maxDimension) {
        value = withContext(Dispatchers.Default) { bytes?.let { decodeSampledBitmap(it, maxDimension) } }
    }
    return bitmap
}

private fun decodeSampledBitmap(bytes: ByteArray, maxDimension: Int): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / sample > maxDimension || bounds.outHeight / sample > maxDimension) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample.coerceAtLeast(1) }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
private fun PendingInteractionPanel(
    pending: PendingInteraction,
    responding: Boolean,
    onApprove: (com.dsh.t.remote.model.HostRpcRef, Boolean) -> Unit,
    onAnswer: (com.dsh.t.remote.model.HostRpcRef, List<NativeQuestionAnswer>) -> Unit,
) {
    val questions = remember(pending.payloadJson) { parseNativeQuestions(pending.payloadJson) }
    var flow by remember(pending.ref.rpcId, pending.payloadJson) {
        mutableStateOf(NativeQuestionFlowState.create(questions))
    }
    var validationError by remember(pending.ref.rpcId) { mutableStateOf<String?>(null) }
    Surface(
        color = Color(0xFF1C1C1E),
        contentColor = Color(0xFFF2F2F2),
        shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp),
        shadowElevation = 8.dp,
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp).verticalScroll(rememberScrollState())) {
            if (pending.kind == PendingInteractionKind.APPROVAL) {
                Text(pending.title, fontWeight = FontWeight.Bold)
                pending.detail?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                InteractionSendingIndicator(responding)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onApprove(pending.ref, true) }, enabled = !responding) {
                        Text(stringResource(R.string.dsh_approve))
                    }
                    OutlinedButton(onClick = { onApprove(pending.ref, false) }, enabled = !responding) {
                        Text(stringResource(R.string.dsh_deny))
                    }
                }
            } else {
                val question = questions.getOrNull(flow.index)
                if (question == null) {
                    Text(pending.title, fontWeight = FontWeight.Bold)
                    Text(
                        stringResource(R.string.dsh_question_invalid),
                        Modifier.padding(top = 8.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    val unansweredMessage = stringResource(R.string.dsh_question_unanswered)
                    val incompleteMessage = stringResource(R.string.dsh_question_incomplete)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                question.header ?: pending.title,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text(question.question, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            flow.progressLabel(questions),
                            color = ComposerActionYellow,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    question.detail?.let {
                        Text(it, Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    val draft = flow.drafts[question.id] ?: NativeQuestionDraft()
                    question.options.forEachIndexed { optionIndex, option ->
                        val active = option.label in draft.selected
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(top = 7.dp).clickable(enabled = !responding) {
                                flow = flow.choose(questions, option.label)
                                validationError = null
                            },
                            color = if (active) Color(0xFF393521) else Color(0xFF29292C),
                            shape = RoundedCornerShape(10.dp),
                            border = if (active) BorderStroke(1.dp, ComposerActionYellow) else null,
                        ) {
                            Row(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), verticalAlignment = Alignment.Top) {
                                Text(
                                    if (question.multiSelect) {
                                        if (active) "✓" else "□"
                                    } else {
                                        "${optionIndex + 1}"
                                    },
                                    color = if (active) ComposerActionYellow else MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.width(10.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(option.label)
                                    option.description?.let {
                                        Text(
                                            it,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = draft.custom,
                        onValueChange = {
                            flow = flow.editCustom(questions, it)
                            validationError = null
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 7.dp).onFocusChanged { focus ->
                            if (focus.isFocused) {
                                flow = flow.focusCustom(questions)
                                validationError = null
                            }
                        },
                        placeholder = { Text(stringResource(R.string.dsh_answer_placeholder)) },
                        enabled = !responding,
                    )
                    validationError?.let {
                        Text(
                            it,
                            Modifier.padding(top = 5.dp),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    InteractionSendingIndicator(responding)
                    Row(
                        Modifier.fillMaxWidth().padding(top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = {
                                flow = flow.previous()
                                validationError = null
                            },
                            enabled = flow.index > 0 && !responding,
                        ) { Text(stringResource(R.string.dsh_question_previous)) }
                        TextButton(
                            onClick = {
                                flow = flow.next(questions)
                                validationError = null
                            },
                            enabled = flow.index < questions.lastIndex && !responding,
                        ) { Text(stringResource(R.string.dsh_question_next)) }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                val skipped = flow.skip(questions)
                                if (flow.index == questions.lastIndex) {
                                    val answers = skipped.answersOrNull(questions)
                                    if (answers == null) {
                                        val missing = questions.indexOfFirst { skipped.drafts[it.id]?.complete != true }
                                        flow = if (missing >= 0) skipped.copy(index = missing) else skipped
                                        validationError = incompleteMessage
                                    } else {
                                        flow = skipped
                                        onAnswer(pending.ref, answers)
                                        validationError = null
                                    }
                                } else {
                                    flow = skipped
                                    validationError = null
                                }
                            },
                            enabled = !responding,
                        ) { Text(stringResource(R.string.dsh_question_skip)) }
                        Button(
                            onClick = {
                                val current = flow.drafts[question.id] ?: NativeQuestionDraft()
                                if (!current.answered) {
                                    validationError = unansweredMessage
                                } else if (flow.index < questions.lastIndex) {
                                    flow = flow.next(questions)
                                    validationError = null
                                } else {
                                    val answers = flow.answersOrNull(questions)
                                    if (answers == null) {
                                        val missing = questions.indexOfFirst { flow.drafts[it.id]?.complete != true }
                                        if (missing >= 0) flow = flow.copy(index = missing)
                                        validationError = incompleteMessage
                                    } else {
                                        onAnswer(pending.ref, answers)
                                        validationError = null
                                    }
                                }
                            },
                            enabled = !responding,
                        ) {
                            Text(
                                if (flow.index == questions.lastIndex) {
                                    stringResource(R.string.dsh_answer)
                                } else {
                                    stringResource(R.string.dsh_question_next)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InteractionSendingIndicator(visible: Boolean) {
    if (!visible) return
    Row(
        Modifier.padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
        Text(stringResource(R.string.dsh_interaction_sending))
    }
}

@Composable
private fun DirectoryBrowserDialog(state: DirectoryBrowserUi, viewModel: DshHomeViewModel) {
    var newFolder by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = viewModel::closeAddProject,
        title = { Text(stringResource(R.string.dsh_add_project)) },
        text = {
            Column(Modifier.height(430.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val parent = state.crumbs.dropLast(1).lastOrNull()?.path ?: state.home
                            viewModel.browseDirectory(parent)
                        },
                    ) { Icon(Icons.Outlined.ExpandLess, stringResource(R.string.dsh_parent_folder)) }
                    Text(state.path, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { newFolder = true }) { Icon(Icons.Outlined.Add, stringResource(R.string.dsh_new_folder)) }
                }
                HorizontalDivider()
                if (state.loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(state.entries, key = { it.path }) { entry ->
                            Row(
                                Modifier.fillMaxWidth().clickable { viewModel.browseDirectory(entry.path) }.padding(vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Outlined.Folder, null)
                                Spacer(Modifier.width(10.dp))
                                Text(entry.name, Modifier.weight(1f))
                                Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = viewModel::closeAddProject) { Text(stringResource(R.string.dsh_cancel)) } },
        confirmButton = { Button(onClick = viewModel::confirmAddProject, enabled = !state.loading && state.path.isNotBlank()) { Text(stringResource(R.string.dsh_add_project)) } },
    )
    if (newFolder) {
        TextEntryDialog(
            stringResource(R.string.dsh_new_folder),
            "",
            onDismiss = { newFolder = false },
            onConfirm = {
                newFolder = false
                viewModel.createDirectory(it)
            },
        )
    }
}

@Composable
private fun TextEntryDialog(title: String, initial: String, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true) },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dsh_cancel)) } },
        confirmButton = { Button(onClick = { onConfirm(text) }, enabled = text.isNotBlank()) { Text(stringResource(R.string.dsh_save)) } },
    )
}

@Composable
private fun GoalDialog(
    goal: DshGoalProjectionUi,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onClear: () -> Unit,
) {
    var objective by remember(goal.id) { mutableStateOf("") }
    val hasGoal = goal.id != null && goal.revision != null && goal.objective != null
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(stringResource(R.string.dsh_goal_mode)) },
        text = {
            if (hasGoal) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(goal.objective.orEmpty(), style = MaterialTheme.typography.bodyLarge)
                    Text(
                        stringResource(R.string.dsh_goal_status, goalPhaseLabel(goal.phase)),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            R.string.dsh_goal_rounds,
                            goal.roundsStarted,
                            goal.maxGoalRounds?.toString() ?: "—",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                OutlinedTextField(
                    value = objective,
                    onValueChange = { objective = it.take(MAX_GOAL_INPUT_CHARS) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.dsh_goal_objective)) },
                    minLines = 3,
                    maxLines = 6,
                    enabled = !busy,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.dsh_cancel)) }
        },
        confirmButton = {
            if (!hasGoal) {
                Button(
                    onClick = { onCreate(objective) },
                    enabled = objective.isNotBlank() && !busy,
                ) { Text(stringResource(R.string.dsh_goal_create)) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    when (goal.phase) {
                        "active" -> TextButton(onClick = onPause, enabled = !busy) {
                            Text(stringResource(R.string.dsh_goal_pause))
                        }

                        "paused", "blocked" -> TextButton(onClick = onResume, enabled = !busy) {
                            Text(stringResource(R.string.dsh_goal_resume))
                        }
                    }
                    TextButton(onClick = onClear, enabled = !busy) {
                        Text(stringResource(R.string.dsh_goal_clear))
                    }
                }
            }
        },
    )
}

@Composable
private fun goalPhaseLabel(phase: String?): String = when (phase) {
    "active" -> stringResource(R.string.dsh_goal_phase_active)
    "paused" -> stringResource(R.string.dsh_goal_phase_paused)
    "blocked" -> stringResource(R.string.dsh_goal_phase_blocked)
    "complete" -> stringResource(R.string.dsh_goal_phase_complete)
    else -> stringResource(R.string.dsh_goal_phase_unknown)
}

@Composable
private fun TerminalGroupsPane(
    state: TerminalSummaryUiState,
    viewModel: DshHomeViewModel,
    terminalManager: org.connectbot.service.TerminalManager?,
    onOpenTerminal: (Host, TerminalInstanceId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    Column(modifier.fillMaxSize().statusBarsPadding()) {
        Text(
            stringResource(R.string.dsh_tab_terminals),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(16.dp),
        )
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(state.hosts, key = { it.id }) { host ->
                val terminals = state.terminalSummariesByHost[host.id].orEmpty()
                val expanded = host.id in state.expandedTerminalHostIds
                Card(Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.toggleTerminalHost(host.id) }
                                .padding(start = 14.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(host.displayName(), fontWeight = FontWeight.SemiBold)
                                Text(
                                    stringResource(R.string.dsh_terminal_count, terminals.size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            IconButton(
                                enabled = terminalManager != null,
                                onClick = {
                                    scope.launch {
                                        val terminalId = viewModel.createTerminal(host.id)
                                        if (terminalId != null) {
                                            viewModel.expandTerminalHost(host.id)
                                            onOpenTerminal(host, terminalId)
                                        }
                                    }
                                },
                            ) {
                                Icon(Icons.Outlined.Add, stringResource(R.string.dsh_terminal_new))
                            }
                        }
                        if (expanded) {
                            if (terminals.isEmpty()) {
                                Text(
                                    stringResource(R.string.dsh_terminal_none),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 46.dp, end = 14.dp, bottom = 12.dp),
                                )
                            } else {
                                terminals.forEachIndexed { index, terminal ->
                                    TerminalRow(
                                        terminal = terminal,
                                        ordinal = index + 1,
                                        onOpen = { onOpenTerminal(host, terminal.id) },
                                        onReconnect = { viewModel.reconnectTerminal(terminal.id) },
                                        onClose = { viewModel.closeTerminal(terminal.id) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (state.hosts.isEmpty()) item { EmptyText(stringResource(R.string.dsh_hosts_empty_detail)) }
        }
    }
}

@Composable
private fun TerminalRow(
    terminal: TerminalInstanceSummary,
    ordinal: Int,
    onOpen: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
) {
    val status = when {
        terminal.inNetworkRecovery -> stringResource(R.string.dsh_terminal_network_recovery)
        terminal.connecting -> stringResource(R.string.dsh_terminal_connecting)
        terminal.online -> stringResource(R.string.dsh_terminal_online)
        terminal.disconnected -> stringResource(R.string.dsh_terminal_reconnectable)
        else -> stringResource(R.string.dsh_terminal_waiting)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 46.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Terminal, null, Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.dsh_terminal_number, ordinal))
            Text(
                buildString {
                    append(status)
                    terminal.progress?.let { append(" · $it%") }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (terminal.disconnected && !terminal.awaitingClose) {
            TextButton(onClick = onReconnect) { Text(stringResource(R.string.console_menu_reconnect)) }
            IconButton(onClick = onClose) { Icon(Icons.Outlined.Close, stringResource(R.string.dsh_close)) }
        }
    }
}

@Composable
private fun HostListPane(
    state: DshHomeUiState,
    onOpenHost: (Host) -> Unit,
    modifier: Modifier = Modifier,
    onAddHost: (() -> Unit)? = null,
    onOpenHostManager: (() -> Unit)? = null,
) {
    val hosts = state.hosts
    var menuOpen by remember { mutableStateOf(false) }
    Column(modifier.fillMaxSize().statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.dsh_tab_hosts),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.weight(1f))
            if (onAddHost != null) IconButton(onClick = onAddHost) { Icon(Icons.Outlined.Add, stringResource(R.string.dsh_add_host)) }
            if (onOpenHostManager != null) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Outlined.MoreVert, stringResource(R.string.dsh_more_actions))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_advanced_host_manager)) },
                            onClick = {
                                menuOpen = false
                                onOpenHostManager()
                            },
                        )
                    }
                }
            }
        }
        LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(hosts, key = { it.id }) { host ->
                val phase = state.runtimes[HostId(host.id.toString())]?.phase
                Card(Modifier.fillMaxWidth().clickable { onOpenHost(host) }) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        HostStatusDot(phase)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(host.displayName(), fontWeight = FontWeight.SemiBold)
                            Text(
                                stringResource(
                                    R.string.dsh_host_summary,
                                    if (host.routeKind == Host.ROUTE_TAILNET) stringResource(R.string.dsh_route_tailnet) else stringResource(R.string.dsh_route_direct),
                                    phaseLabel(phase),
                                    state.terminalSummariesByHost[host.id].orEmpty().size,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
                    }
                }
            }
            if (hosts.isEmpty()) item { EmptyText(stringResource(R.string.dsh_hosts_empty_detail)) }
        }
    }
}

@Composable
private fun HostDetailPane(
    host: Host,
    state: DshHomeUiState,
    viewModel: DshHomeViewModel,
    terminalManager: org.connectbot.service.TerminalManager?,
    onEditHost: (Host) -> Unit,
    onOpenTerminal: (Host, TerminalInstanceId?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val hostId = HostId(host.id.toString())
    val runtime = state.runtimes[hostId]
    val bridges by terminalManager?.bridgesFlow?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf(emptyList()) }
    val controlBridge = selectLatestDshControlBridge(bridges, host.id)
    val controlPrompt by controlBridge?.promptManager?.promptState?.collectAsStateWithLifecycle()
        ?: remember { mutableStateOf<PromptRequest?>(null) }
    var confirmDelete by remember(host.id) { mutableStateOf(false) }
    var confirmPluginInstall by remember(host.id) { mutableStateOf(false) }
    BackHandler(onBack = viewModel::closeHostDetail)
    Column(modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = {
                Column {
                    Text(host.displayName(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        phaseLabel(runtime?.phase),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            navigationIcon = {
                IconButton(onClick = viewModel::closeHostDetail) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.button_navigate_up))
                }
            },
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = terminalManager != null,
                        onClick = {
                            scope.launch {
                                val terminalId = viewModel.createTerminal(host.id)
                                if (terminalId != null) {
                                    viewModel.expandTerminalHost(host.id)
                                    onOpenTerminal(host, terminalId)
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.dsh_terminal_new)) }
                    OutlinedButton(onClick = { viewModel.connectDsh(host) }) {
                        Text(stringResource(R.string.dsh_connect_retry_dsh))
                    }
                }
            }
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        DetailLine(stringResource(R.string.dsh_host_route_label), if (host.routeKind == Host.ROUTE_TAILNET) stringResource(R.string.dsh_route_tailnet) else stringResource(R.string.dsh_route_direct))
                        DetailLine(stringResource(R.string.dsh_host_endpoint), "${host.hostname}:${host.port}")
                        DetailLine(stringResource(R.string.dsh_host_dsh_port), host.dshPort.toString())
                        DetailLine(
                            stringResource(R.string.dsh_host_fingerprint),
                            state.hostFingerprints[host.id].orEmpty().ifBlank { stringResource(R.string.dsh_not_confirmed) },
                        )
                        DetailLine(stringResource(R.string.dsh_host_terminals), state.terminalSummariesByHost[host.id].orEmpty().size.toString())
                        runtime?.error?.let {
                            DetailLine(stringResource(R.string.dsh_host_recent_error), sanitizeUiError(it))
                        }
                    }
                }
            }
            item {
                val pluginStatus = state.sessionSyncPlugins[hostId]
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.dsh_session_sync_plugin), fontWeight = FontWeight.SemiBold)
                        Text(
                            sessionSyncPluginLabel(pluginStatus?.phase),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (
                            pluginStatus?.phase == SessionSyncPluginPhase.MISSING ||
                            pluginStatus?.phase == SessionSyncPluginPhase.INCOMPATIBLE ||
                            pluginStatus?.phase == SessionSyncPluginPhase.ERROR
                        ) {
                            Button(
                                enabled = runtime?.phase == HostConnectionPhase.ONLINE,
                                onClick = { confirmPluginInstall = true },
                            ) {
                                Text(stringResource(R.string.dsh_install_upgrade_plugin))
                            }
                        }
                    }
                }
            }
            item {
                Text(stringResource(R.string.dsh_diagnostics), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            items(
                buildList {
                    add(HostDiagnosticKind.NETWORK)
                    if (host.routeKind == Host.ROUTE_TAILNET) add(HostDiagnosticKind.TAILNET)
                    add(HostDiagnosticKind.SSH)
                    add(HostDiagnosticKind.DSH)
                },
                key = { it.name },
            ) { kind ->
                DiagnosticRow(
                    kind = kind,
                    record = state.diagnostics[host.id]?.get(kind),
                    running = (host.id to kind) in state.runningDiagnostics,
                    onRun = { viewModel.runDiagnostic(host, kind) },
                )
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onEditHost(host) }) { Text(stringResource(R.string.dsh_edit_host)) }
                    TextButton(onClick = { confirmDelete = true }) { Text(stringResource(R.string.dsh_delete_host)) }
                }
            }
        }
        if (controlPrompt is PromptRequest.HostKeyFingerprintPrompt) {
            InlinePrompt(
                promptRequest = controlPrompt,
                onResponse = { response -> controlBridge?.promptManager?.respond(response) },
                onCancel = { controlBridge?.promptManager?.cancelPrompt() },
            )
        }
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.dsh_delete_host)) },
            text = { Text(stringResource(R.string.dsh_delete_host_confirm, host.displayName())) },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.dsh_cancel)) } },
            confirmButton = {
                Button(onClick = {
                    confirmDelete = false
                    viewModel.deleteHost(host)
                }) { Text(stringResource(R.string.dsh_delete_host)) }
            },
        )
    }
    if (confirmPluginInstall) {
        AlertDialog(
            onDismissRequest = { confirmPluginInstall = false },
            title = { Text(stringResource(R.string.dsh_install_upgrade_plugin)) },
            text = {
                Text(
                    stringResource(
                        R.string.dsh_install_plugin_confirmation,
                        host.displayName(),
                        DshSessionSyncInstallSpec.PROFILE,
                        DshSessionSyncInstallSpec.VERSION,
                        DshSessionSyncInstallSpec.SHA256,
                    ),
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmPluginInstall = false }) {
                    Text(stringResource(R.string.dsh_cancel))
                }
            },
            confirmButton = {
                Button(onClick = {
                    confirmPluginInstall = false
                    viewModel.installSessionSyncPlugin(host)
                }) {
                    Text(stringResource(R.string.dsh_confirm_install))
                }
            },
        )
    }
}

@Composable
private fun sessionSyncPluginLabel(phase: SessionSyncPluginPhase?): String = stringResource(
    when (phase) {
        SessionSyncPluginPhase.CHECKING -> R.string.dsh_session_sync_checking
        SessionSyncPluginPhase.AVAILABLE -> R.string.dsh_session_sync_available
        SessionSyncPluginPhase.MISSING -> R.string.dsh_session_sync_missing
        SessionSyncPluginPhase.INCOMPATIBLE -> R.string.dsh_session_sync_incompatible
        SessionSyncPluginPhase.INSTALLING -> R.string.dsh_session_sync_installing
        SessionSyncPluginPhase.RESTART_REQUIRED -> R.string.dsh_session_sync_restart_required
        SessionSyncPluginPhase.ERROR -> R.string.dsh_session_sync_error
        else -> R.string.dsh_session_sync_unknown
    },
)

@Composable
private fun DetailLine(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DiagnosticRow(
    kind: HostDiagnosticKind,
    record: HostDiagnosticEntity?,
    running: Boolean,
    onRun: () -> Unit,
) {
    val summary = if (record != null) {
        diagnosticRecordLabel(record)
    } else {
        stringResource(R.string.dsh_diagnostic_not_run)
    }
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(diagnosticKindLabel(kind), fontWeight = FontWeight.SemiBold)
                Text(
                    summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (record != null) {
                    Text(
                        android.text.format.DateUtils.getRelativeTimeSpanString(
                            record.checkedAt,
                            System.currentTimeMillis(),
                            android.text.format.DateUtils.MINUTE_IN_MILLIS,
                        ).toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (running) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            } else {
                TextButton(onClick = onRun) { Text(stringResource(R.string.dsh_run_test)) }
            }
        }
    }
}

@Composable
private fun diagnosticKindLabel(kind: HostDiagnosticKind): String = stringResource(
    when (kind) {
        HostDiagnosticKind.NETWORK -> R.string.dsh_diagnostic_network
        HostDiagnosticKind.TAILNET -> R.string.dsh_diagnostic_tailnet
        HostDiagnosticKind.SSH -> R.string.dsh_diagnostic_ssh
        HostDiagnosticKind.DSH -> R.string.dsh_diagnostic_dsh
    },
)

@Composable
private fun diagnosticRecordLabel(record: HostDiagnosticEntity): String {
    val status = when (runCatching { HostDiagnosticStatus.valueOf(record.status) }.getOrNull()) {
        HostDiagnosticStatus.SUCCESS -> stringResource(R.string.dsh_diagnostic_success)
        HostDiagnosticStatus.ACTION_REQUIRED -> stringResource(R.string.dsh_diagnostic_action_required)
        else -> stringResource(R.string.dsh_diagnostic_failed)
    }
    val detail = diagnosticCodeLabel(record.code)
    return stringResource(R.string.dsh_diagnostic_result, status, detail, record.durationMs)
}

@Composable
private fun diagnosticCodeLabel(code: String): String = when (code) {
    "ssh_authenticated" -> stringResource(R.string.dsh_diag_ssh_authenticated)
    "interactive_auth_required" -> stringResource(R.string.dsh_diag_auth_required)
    "dsh_compatible" -> stringResource(R.string.dsh_diag_dsh_compatible)
    "dsh_incompatible" -> stringResource(R.string.dsh_diag_dsh_incompatible)
    "tailnet_peer_online" -> stringResource(R.string.dsh_diag_tailnet_online)
    "tailnet_login_required", "tailnet_machine_auth_required", "tailnet_consent_required" -> stringResource(R.string.dsh_diag_tailnet_action)
    "network_not_validated" -> stringResource(R.string.dsh_diag_network_not_validated)
    "network_unavailable" -> stringResource(R.string.dsh_diag_network_unavailable)
    else -> if (code.startsWith("network_validated_")) stringResource(R.string.dsh_diag_network_validated) else stringResource(R.string.dsh_diag_generic_failure)
}

@Composable
private fun phaseLabel(phase: HostConnectionPhase?): String = stringResource(
    when (phase) {
        HostConnectionPhase.ONLINE -> R.string.dsh_status_online
        HostConnectionPhase.CONNECTING -> R.string.dsh_status_connecting
        HostConnectionPhase.RECONNECTING -> R.string.dsh_status_reconnecting
        HostConnectionPhase.INCOMPATIBLE -> R.string.dsh_status_incompatible
        HostConnectionPhase.ERROR -> R.string.dsh_status_error
        else -> R.string.dsh_status_offline
    },
)

private fun sanitizeUiError(raw: String): String = raw
    .replace(Regex("(?i)(password|token|secret|authorization)\\s*[:=]\\s*\\S+"), "\$1=•••")
    .replace(Regex("[\\r\\n]+"), " ")
    .take(180)

@Composable
private fun ListRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null)
    }
    HorizontalDivider()
}

@Composable
private fun EmptyText(text: String, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun HostStatusDot(phase: HostConnectionPhase?) {
    val color = when (phase) {
        HostConnectionPhase.ONLINE -> Color(0xFF59C77D)
        HostConnectionPhase.CONNECTING, HostConnectionPhase.RECONNECTING -> Color(0xFFFFB74D)
        HostConnectionPhase.ERROR, HostConnectionPhase.INCOMPATIBLE -> Color(0xFFFF6B6B)
        else -> Color(0xFF77777D)
    }
    Box(Modifier.size(10.dp).background(color, RoundedCornerShape(50)))
}

@Composable
private fun SessionStatusIndicator(status: SessionRowStatus) {
    val animatedAlpha = if (status == SessionRowStatus.RUNNING) {
        val transition = rememberInfiniteTransition(label = "session-running")
        val value by transition.animateFloat(
            initialValue = 0.25f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2_000),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "session-running-alpha",
        )
        value
    } else {
        1f
    }
    val description = stringResource(
        when (status) {
            SessionRowStatus.WAITING_APPROVAL -> R.string.dsh_session_waiting_approval
            SessionRowStatus.WAITING_ANSWER -> R.string.dsh_session_waiting_answer
            SessionRowStatus.RUNNING -> R.string.dsh_session_running_status
        },
    )
    val color = when (status) {
        SessionRowStatus.WAITING_APPROVAL, SessionRowStatus.WAITING_ANSWER -> Color(0xFFFFB74D)
        SessionRowStatus.RUNNING -> Color(0xFF59C77D)
    }
    Box(
        Modifier
            .size(10.dp)
            .alpha(animatedAlpha)
            .background(color, CircleShape)
            .semantics { contentDescription = description },
    )
}

@Composable
private fun hostPhaseLabel(phase: HostConnectionPhase?): String = when (phase) {
    HostConnectionPhase.ONLINE -> stringResource(R.string.dsh_runtime_online)
    HostConnectionPhase.CONNECTING, HostConnectionPhase.RECONNECTING -> stringResource(R.string.dsh_runtime_connecting)
    HostConnectionPhase.INCOMPATIBLE -> stringResource(R.string.dsh_runtime_incompatible)
    HostConnectionPhase.ERROR -> stringResource(R.string.dsh_error_title)
    else -> stringResource(R.string.dsh_status_disconnected)
}

private fun Host.displayName(): String = nickname.ifBlank { hostname }

private const val MAX_GOAL_INPUT_CHARS = 1_024

@Composable
private fun SessionSyncStatusLine(status: SessionSyncPluginStatus?) {
    val label = when (status?.phase) {
        SessionSyncPluginPhase.ERROR -> R.string.dsh_sync_content_error

        SessionSyncPluginPhase.AVAILABLE -> when (status.detail) {
            "caught_up" -> R.string.dsh_sync_content_current
            "backfilling" -> R.string.dsh_sync_content_backfill
            else -> R.string.dsh_sync_content_catching_up
        }

        SessionSyncPluginPhase.MISSING, SessionSyncPluginPhase.INCOMPATIBLE -> R.string.dsh_sync_content_legacy

        else -> R.string.dsh_sync_content_preparing
    }
    Text(
        stringResource(label) + if (status?.installedProtocol == 2) stringResource(R.string.dsh_sync_v2_suffix) else "",
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        style = MaterialTheme.typography.labelSmall,
        color = if (status?.phase == SessionSyncPluginPhase.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
