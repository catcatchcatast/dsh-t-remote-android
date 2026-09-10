package com.dsh.t.remote.ui.filetransfer

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dsh.t.remote.filetransfer.AndroidFileBrowserEntry
import com.dsh.t.remote.filetransfer.DshBrowserEntryKind
import com.dsh.t.remote.filetransfer.DshBrowserTransferDirection
import com.dsh.t.remote.filetransfer.DshFileBrowserDescription
import com.dsh.t.remote.filetransfer.DshFileBrowserEntry
import com.dsh.t.remote.filetransfer.DshFileBrowserListing
import com.dsh.t.remote.filetransfer.DshFileConflictPolicy
import com.dsh.t.remote.filetransfer.DshGenericFileTransfer
import com.dsh.t.remote.filetransfer.DshGenericTransferState
import com.dsh.t.remote.filetransfer.androidSafDocumentId
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.ui.DshHomeViewModel
import kotlinx.coroutines.launch
import org.connectbot.R

internal enum class BrowserSide { PHONE, REMOTE }

internal enum class FileBrowserPaneMode { EXPANDED, PATH_ONLY }

internal fun fileBrowserPaneMode(
    pane: BrowserSide,
    expandedSide: BrowserSide,
): FileBrowserPaneMode = if (expandedSide != pane) {
    FileBrowserPaneMode.PATH_ONLY
} else {
    FileBrowserPaneMode.EXPANDED
}

internal fun shouldClearFileBrowserSelectionForNavigation(
    selectedSide: BrowserSide?,
    navigatedSide: BrowserSide,
): Boolean = selectedSide == navigatedSide

private data class RenameTarget(
    val side: BrowserSide,
    val name: String,
    val remotePath: String? = null,
    val phoneUri: Uri? = null,
)

private data class DeleteSelection(
    val side: BrowserSide,
    val remotePaths: List<String> = emptyList(),
    val phoneUris: List<Uri> = emptyList(),
    val containsDirectory: Boolean,
    val stage: Int = 1,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileTransferScreen(
    ref: DshSessionRef,
    hostName: String,
    sshUsername: String?,
    workspaceId: String,
    workspacePath: String?,
    viewModel: DshHomeViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val phoneListFailed = stringResource(R.string.dsh_file_browser_phone_list_failed)
    val remoteListFailed = stringResource(R.string.dsh_file_browser_remote_list_failed)
    val transferStartFailed = stringResource(R.string.dsh_file_browser_transfer_start_failed)
    val phonePermissionFailed = stringResource(R.string.dsh_file_browser_phone_permission_failed)
    val protocolUnavailable = stringResource(R.string.dsh_file_browser_protocol_unavailable)
    val phoneCreateFailed = stringResource(R.string.dsh_file_browser_phone_create_failed)
    val createFailed = stringResource(R.string.dsh_file_browser_create_failed)
    val phoneRenameFailed = stringResource(R.string.dsh_file_browser_phone_rename_failed)
    val renameFailed = stringResource(R.string.dsh_file_browser_rename_failed)
    val phoneDeleteFailed = stringResource(R.string.dsh_file_browser_phone_delete_failed)
    val deleteFailed = stringResource(R.string.dsh_file_browser_delete_failed)
    val transfers by remember(ref) { viewModel.observeGenericFileTransfers(ref) }.collectAsState(initial = emptyList())
    var description by remember(ref) { mutableStateOf<DshFileBrowserDescription?>(null) }
    var remoteListing by remember(ref) { mutableStateOf<DshFileBrowserListing?>(null) }
    var remotePathInput by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(workspacePath.orEmpty()) }
    var phoneTreeUri by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf<String?>(null) }
    val phoneStack = remember(ref) { mutableStateListOf<Uri>() }
    var phoneEntries by remember(ref) { mutableStateOf<List<AndroidFileBrowserEntry>>(emptyList()) }
    var phoneCapabilities by remember(ref) { mutableStateOf(com.dsh.t.remote.filetransfer.AndroidSafFileCapabilities(false, false, false)) }
    var loading by remember(ref) { mutableStateOf(true) }
    var operationError by remember(ref) { mutableStateOf<String?>(null) }
    var selectedSide by remember(ref) { mutableStateOf<BrowserSide?>(null) }
    val selectedPhone = remember(ref) { mutableStateListOf<String>() }
    val selectedRemote = remember(ref) { mutableStateListOf<String>() }
    var expandedSideName by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(BrowserSide.PHONE.name) }
    var createDirectorySide by remember { mutableStateOf<BrowserSide?>(null) }
    var renameTarget by remember { mutableStateOf<RenameTarget?>(null) }
    var deleteSelection by remember { mutableStateOf<DeleteSelection?>(null) }
    var remotePathEditorOpen by remember { mutableStateOf(false) }
    var transferConfirmationSide by remember { mutableStateOf<BrowserSide?>(null) }
    var queueExpanded by rememberSaveable(ref.hostId.value, ref.sessionId) { mutableStateOf(true) }

    LaunchedEffect(operationError) {
        val message = operationError ?: return@LaunchedEffect
        operationError = null
        snackbarHostState.showSnackbar(message)
    }

    val expandedSide = BrowserSide.valueOf(expandedSideName)
    val phonePaneMode = fileBrowserPaneMode(BrowserSide.PHONE, expandedSide)
    val remotePaneMode = fileBrowserPaneMode(BrowserSide.REMOTE, expandedSide)

    fun clearSelection() {
        selectedPhone.clear()
        selectedRemote.clear()
        selectedSide = null
    }

    fun expand(side: BrowserSide) {
        if (expandedSide == side) return
        expandedSideName = side.name
    }

    fun clearSelectionWhenNavigating(side: BrowserSide) {
        if (shouldClearFileBrowserSelectionForNavigation(selectedSide, side)) clearSelection()
    }

    fun currentPhoneDirectory() = currentFileBrowserDestination(phoneStack)

    fun persistLocation(remotePath: String? = remoteListing?.path) {
        scope.launch {
            viewModel.saveFileBrowserLocation(
                ref = ref,
                workspaceId = workspaceId,
                phoneTreeUri = phoneTreeUri,
                phoneDirectoryUri = currentPhoneDirectory()?.toString(),
                remotePath = remotePath,
            )
        }
    }

    fun refreshPhone() {
        val current = currentPhoneDirectory() ?: return
        scope.launch {
            phoneEntries = runCatching { viewModel.listPhoneFiles(current) }
                .onFailure { operationError = it.message ?: phoneListFailed }
                .getOrDefault(emptyList())
            phoneCapabilities = viewModel.phoneFileCapabilities(current)
        }
    }

    fun loadRemote(path: String, sourceNavigation: Boolean = true) {
        scope.launch {
            loading = true
            runCatching { viewModel.listRemoteFiles(ref, path) }
                .onSuccess { listing ->
                    remoteListing = listing
                    remotePathInput = listing.path
                    if (sourceNavigation) clearSelectionWhenNavigating(BrowserSide.REMOTE)
                    viewModel.saveFileBrowserLocation(
                        ref = ref,
                        workspaceId = workspaceId,
                        phoneTreeUri = phoneTreeUri,
                        phoneDirectoryUri = currentPhoneDirectory()?.toString(),
                        remotePath = listing.path,
                    )
                }
                .onFailure { operationError = it.message ?: remoteListFailed }
            loading = false
        }
    }

    fun startTransfer(sourceSide: BrowserSide) {
        scope.launch {
            loading = true
            runCatching {
                check(selectedSide == sourceSide) { "transfer source changed before confirmation" }
                when (sourceSide) {
                    BrowserSide.PHONE -> {
                        val entries = phoneEntries.filter { it.uri.toString() in selectedPhone }
                        check(entries.isNotEmpty()) { "no phone files selected" }
                        viewModel.enqueuePhoneUploads(
                            ref,
                            entries,
                            checkNotNull(remoteListing).path,
                            DshFileConflictPolicy.ERROR,
                        )
                    }

                    BrowserSide.REMOTE -> {
                        val entries = checkNotNull(remoteListing).entries.filter { it.path in selectedRemote }
                        check(entries.isNotEmpty()) { "no computer files selected" }
                        viewModel.enqueueRemoteDownloads(
                            ref,
                            entries,
                            checkNotNull(currentPhoneDirectory()),
                            DshFileConflictPolicy.ERROR,
                        )
                    }
                }
            }.onSuccess { clearSelection() }
                .onFailure { operationError = it.message ?: transferStartFailed }
            loading = false
        }
    }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { viewModel.takePhoneTreePermission(uri) }
                .onFailure { operationError = it.message ?: phonePermissionFailed }
                .onSuccess {
                    clearSelectionWhenNavigating(BrowserSide.PHONE)
                    phoneTreeUri = uri.toString()
                    phoneStack.clear()
                    phoneStack += uri
                    refreshPhone()
                    persistLocation()
                }
        }
    }

    LaunchedEffect(ref, workspaceId) {
        loading = true
        val location = runCatching { viewModel.loadFileBrowserLocation(ref, workspaceId) }.getOrNull()
        location?.phoneTreeUri?.let { raw ->
            val uri = Uri.parse(raw)
            phoneTreeUri = raw
            phoneStack.clear()
            phoneStack += uri
            location.phoneDirectoryUri?.takeIf { it != raw }?.let { currentRaw ->
                phoneStack += Uri.parse(currentRaw)
            }
            refreshPhone()
        }
        runCatching { viewModel.describeRemoteFiles(ref) }
            .onSuccess { value ->
                description = value
                val initial = location?.remotePath ?: workspacePath ?: value.workspacePath
                runCatching { viewModel.listRemoteFiles(ref, initial) }
                    .recoverCatching { viewModel.listRemoteFiles(ref, value.workspacePath) }
                    .onSuccess { listing ->
                        remoteListing = listing
                        remotePathInput = listing.path
                    }
                    .onFailure { operationError = it.message ?: remoteListFailed }
            }
            .onFailure { operationError = it.message ?: protocolUnavailable }
        loading = false
    }

    Scaffold(
        modifier = modifier,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.dsh_file_browser_title), maxLines = 1)
                        Text(
                            stringResource(R.string.dsh_file_browser_host_workspace, hostName, workspaceId),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.dsh_file_browser_back_to_session))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 10.dp),
        ) {
            sshUsername?.takeIf { it.isNotBlank() }?.let { user ->
                Text(
                    stringResource(R.string.dsh_file_browser_ssh_user, user),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            description?.processUser?.takeIf { it.isNotBlank() }?.let { user ->
                Text(
                    stringResource(R.string.dsh_file_browser_process_user, user),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            val processUser = description?.processUser?.takeIf { it.isNotBlank() }
            val configuredSshUser = sshUsername?.takeIf { it.isNotBlank() }
            if (processUser != null && configuredSshUser != null && processUser != configuredSshUser) {
                Text(
                    stringResource(R.string.dsh_file_browser_user_mismatch, processUser, configuredSshUser),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            val phonePath = currentPhoneDirectory()
                ?.let { current -> runCatching { androidSafDocumentId(current) }.getOrNull() }
                ?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.dsh_file_browser_no_authorized_directory)
            BrowserPaneHeader(
                title = stringResource(R.string.dsh_file_browser_phone_files),
                icon = { Icon(Icons.Outlined.Smartphone, null) },
                path = phonePath,
                expanded = phonePaneMode == FileBrowserPaneMode.EXPANDED,
                onExpand = { expand(BrowserSide.PHONE) },
                actions = {
                    BrowserNavigationActions(
                        onEditPath = null,
                        onWorkspace = null,
                        onHome = phoneTreeUri?.let { raw ->
                            {
                                phoneStack.clear()
                                phoneStack += Uri.parse(raw)
                                refreshPhone()
                                clearSelectionWhenNavigating(BrowserSide.PHONE)
                                persistLocation()
                            }
                        },
                        homeContentDescription = stringResource(R.string.dsh_file_browser_return_authorized_directory),
                        onUp = if (phoneStack.size > 1) {
                            {
                                phoneStack.removeAt(phoneStack.lastIndex)
                                refreshPhone()
                                clearSelectionWhenNavigating(BrowserSide.PHONE)
                                persistLocation()
                            }
                        } else {
                            null
                        },
                        onRefresh = if (phoneStack.isNotEmpty()) ::refreshPhone else null,
                        onCreateDirectory = if (phoneStack.isNotEmpty() && phoneCapabilities.supportsCreate) {
                            { createDirectorySide = BrowserSide.PHONE }
                        } else {
                            null
                        },
                        transferSourceSide = BrowserSide.PHONE,
                        selectedCount = if (selectedSide == BrowserSide.PHONE) selectedPhone.size else 0,
                        canTransfer = selectedSide == BrowserSide.PHONE &&
                            selectedPhone.isNotEmpty() &&
                            description?.canUpload == true &&
                            remoteListing != null,
                        onTransfer = { transferConfirmationSide = BrowserSide.PHONE },
                    )
                },
            )
            if (phonePaneMode == FileBrowserPaneMode.EXPANDED) {
                if (phoneStack.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(0.34f), contentAlignment = Alignment.Center) {
                        FilledTonalButton(onClick = { treePicker.launch(null) }) {
                            Text(stringResource(R.string.dsh_file_browser_choose_phone_directory))
                        }
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(0.34f)) {
                        items(phoneEntries, key = { it.uri.toString() }) { entry ->
                            PhoneEntryRow(
                                entry = entry,
                                selected = entry.uri.toString() in selectedPhone,
                                onSelect = {
                                    if (selectedSide != BrowserSide.PHONE) {
                                        selectedRemote.clear()
                                        selectedSide = BrowserSide.PHONE
                                    }
                                    entry.uri.toString().let { value ->
                                        if (value in selectedPhone) selectedPhone.remove(value) else selectedPhone.add(value)
                                    }
                                    if (selectedPhone.isEmpty()) selectedSide = null
                                },
                                onOpen = if (entry.isDirectory) {
                                    {
                                        phoneStack += entry.uri
                                        refreshPhone()
                                        clearSelectionWhenNavigating(BrowserSide.PHONE)
                                        persistLocation()
                                    }
                                } else {
                                    null
                                },
                                onRename = if (entry.supportsRename) {
                                    { renameTarget = RenameTarget(BrowserSide.PHONE, entry.name, phoneUri = entry.uri) }
                                } else {
                                    null
                                },
                                onDelete = if (entry.supportsDelete) {
                                    {
                                        deleteSelection = DeleteSelection(
                                            side = BrowserSide.PHONE,
                                            phoneUris = listOf(entry.uri),
                                            containsDirectory = entry.isDirectory,
                                        )
                                    }
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }
            }

            BrowserPaneHeader(
                title = stringResource(R.string.dsh_file_browser_computer_files),
                icon = { Icon(Icons.Outlined.Computer, null) },
                path = remoteListing?.path ?: remotePathInput,
                expanded = remotePaneMode == FileBrowserPaneMode.EXPANDED,
                onExpand = { expand(BrowserSide.REMOTE) },
                actions = {
                    BrowserNavigationActions(
                        onEditPath = { remotePathEditorOpen = true },
                        onWorkspace = description?.workspacePath?.let { path -> { loadRemote(path) } },
                        onHome = description?.homePath?.let { path -> { loadRemote(path) } },
                        homeContentDescription = stringResource(R.string.dsh_file_browser_home),
                        onUp = remoteListing?.parentPath?.let { path -> { loadRemote(path) } },
                        onRefresh = remoteListing?.path?.let { path -> { loadRemote(path, sourceNavigation = false) } },
                        onCreateDirectory = if (remoteListing != null && description?.canCreateDirectory == true) {
                            { createDirectorySide = BrowserSide.REMOTE }
                        } else {
                            null
                        },
                        transferSourceSide = BrowserSide.REMOTE,
                        selectedCount = if (selectedSide == BrowserSide.REMOTE) selectedRemote.size else 0,
                        canTransfer = selectedSide == BrowserSide.REMOTE &&
                            selectedRemote.isNotEmpty() &&
                            description?.canDownload == true &&
                            phoneStack.isNotEmpty() &&
                            phoneCapabilities.supportsCreate,
                        onTransfer = { transferConfirmationSide = BrowserSide.REMOTE },
                    )
                },
            )
            if (remotePaneMode == FileBrowserPaneMode.EXPANDED) {
                LazyColumn(Modifier.fillMaxWidth().weight(0.34f)) {
                    items(remoteListing?.entries.orEmpty(), key = { it.path }) { entry ->
                        RemoteEntryRow(
                            entry = entry,
                            selected = entry.path in selectedRemote,
                            onSelect = {
                                if (!entry.transferable || entry.kind == DshBrowserEntryKind.SYMLINK) return@RemoteEntryRow
                                if (selectedSide != BrowserSide.REMOTE) {
                                    selectedPhone.clear()
                                    selectedSide = BrowserSide.REMOTE
                                }
                                if (entry.path in selectedRemote) selectedRemote.remove(entry.path) else selectedRemote.add(entry.path)
                                if (selectedRemote.isEmpty()) selectedSide = null
                            },
                            onOpen = if (entry.kind == DshBrowserEntryKind.DIRECTORY) {
                                { loadRemote(entry.path) }
                            } else {
                                null
                            },
                            onRename = if (description?.canRename == true) {
                                { renameTarget = RenameTarget(BrowserSide.REMOTE, entry.name, remotePath = entry.path) }
                            } else {
                                null
                            },
                            onDelete = if (description?.canDelete == true) {
                                {
                                    deleteSelection = DeleteSelection(
                                        side = BrowserSide.REMOTE,
                                        remotePaths = listOf(entry.path),
                                        containsDirectory = entry.kind == DshBrowserEntryKind.DIRECTORY,
                                    )
                                }
                            } else {
                                null
                            },
                        )
                    }
                }
            }

            TransferQueue(
                transfers = transfers,
                expanded = queueExpanded,
                onToggle = { queueExpanded = !queueExpanded },
                onPause = { viewModel.pauseGenericTransfer(ref, it.transferId) },
                onResume = { viewModel.resumeGenericTransfer(ref, it.transferId) },
                onCancel = { viewModel.cancelGenericTransfer(ref, it.transferId) },
                onRetry = { viewModel.retryGenericTransfer(ref, it.transferId) },
                onResolve = { transfer, policy, applyToBatch ->
                    viewModel.resolveGenericTransferConflict(ref, transfer.transferId, policy, applyToBatch)
                },
                onClear = { viewModel.clearCompletedGenericTransfers(ref) },
            )
        }
        if (loading) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Surface(shape = MaterialTheme.shapes.large, tonalElevation = 8.dp) {
                    CircularProgressIndicator(Modifier.padding(24.dp))
                }
            }
        }
    }

    transferConfirmationSide?.let { sourceSide ->
        val selectedNames = when (sourceSide) {
            BrowserSide.PHONE -> phoneEntries.filter { it.uri.toString() in selectedPhone }.map { it.name }
            BrowserSide.REMOTE -> remoteListing?.entries.orEmpty().filter { it.path in selectedRemote }.map { it.name }
        }
        val itemSummary = selectedNames.singleOrNull()
            ?: stringResource(R.string.dsh_file_browser_selected_item_count, selectedNames.size)
        val destinationPath = when (sourceSide) {
            BrowserSide.PHONE -> remoteListing?.path ?: remotePathInput

            BrowserSide.REMOTE -> currentPhoneDirectory()
                ?.let { current -> runCatching { androidSafDocumentId(current) }.getOrNull() }
                .orEmpty()
        }
        AlertDialog(
            onDismissRequest = { transferConfirmationSide = null },
            title = { Text(stringResource(R.string.dsh_file_browser_confirm_transfer_title)) },
            text = {
                Text(
                    stringResource(
                        if (sourceSide == BrowserSide.PHONE) {
                            R.string.dsh_file_browser_confirm_send_to_computer
                        } else {
                            R.string.dsh_file_browser_confirm_send_to_phone
                        },
                        itemSummary,
                        destinationPath,
                    ),
                )
            },
            dismissButton = {
                TextButton(onClick = { transferConfirmationSide = null }) {
                    Text(stringResource(R.string.dsh_file_browser_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        transferConfirmationSide = null
                        startTransfer(sourceSide)
                    },
                    enabled = selectedNames.isNotEmpty() && destinationPath.isNotBlank(),
                ) {
                    Text(stringResource(R.string.dsh_file_browser_send))
                }
            },
        )
    }

    if (remotePathEditorOpen) {
        NameDialog(
            title = stringResource(R.string.dsh_file_browser_remote_path),
            initial = remoteListing?.path ?: remotePathInput,
            onDismiss = { remotePathEditorOpen = false },
            onConfirm = { path ->
                remotePathEditorOpen = false
                remotePathInput = path
                loadRemote(path)
            },
        )
    }

    createDirectorySide?.let { side ->
        NameDialog(
            title = if (side == BrowserSide.PHONE) {
                stringResource(R.string.dsh_file_browser_create_phone_directory)
            } else {
                stringResource(R.string.dsh_file_browser_create_remote_directory_title)
            },
            initial = "",
            onDismiss = { createDirectorySide = null },
            onConfirm = { name ->
                createDirectorySide = null
                scope.launch {
                    runCatching {
                        if (side == BrowserSide.PHONE) {
                            currentPhoneDirectory()?.let { viewModel.createPhoneDirectory(it, name) }
                                ?: error(phoneCreateFailed)
                            refreshPhone()
                        } else {
                            viewModel.createRemoteDirectory(ref, remoteListing!!.path, name)
                            loadRemote(remoteListing!!.path)
                        }
                    }.onFailure { operationError = it.message ?: createFailed }
                }
            },
        )
    }

    renameTarget?.let { target ->
        NameDialog(
            title = stringResource(R.string.dsh_file_browser_rename_title),
            initial = target.name,
            onDismiss = { renameTarget = null },
            onConfirm = { name ->
                renameTarget = null
                scope.launch {
                    runCatching {
                        if (target.side == BrowserSide.PHONE) {
                            viewModel.renamePhoneFile(target.phoneUri!!, name)
                                ?: error(phoneRenameFailed)
                            refreshPhone()
                        } else {
                            viewModel.renameRemoteFile(ref, target.remotePath!!, name)
                            loadRemote(remoteListing!!.path)
                        }
                    }.onFailure { operationError = it.message ?: renameFailed }
                }
            },
        )
    }

    deleteSelection?.let { selection ->
        val permanent = selection.stage == 2
        AlertDialog(
            onDismissRequest = { deleteSelection = null },
            title = {
                Text(
                    stringResource(
                        if (permanent) {
                            R.string.dsh_file_browser_confirm_permanent_delete
                        } else {
                            R.string.dsh_file_browser_delete_selected
                        },
                    ),
                )
            },
            text = {
                val count = selection.remotePaths.size + selection.phoneUris.size
                val warning = if (selection.containsDirectory) {
                    stringResource(R.string.dsh_file_browser_delete_directory_warning)
                } else {
                    ""
                }
                Text(
                    if (permanent) {
                        stringResource(R.string.dsh_file_browser_delete_permanent, warning)
                    } else {
                        stringResource(R.string.dsh_file_browser_delete_first_step, count)
                    },
                )
            },
            dismissButton = {
                TextButton(onClick = { deleteSelection = null }) {
                    Text(stringResource(R.string.dsh_file_browser_cancel))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (!permanent) {
                            deleteSelection = selection.copy(stage = 2)
                            return@Button
                        }
                        deleteSelection = null
                        scope.launch {
                            runCatching {
                                if (selection.side == BrowserSide.PHONE) {
                                    selection.phoneUris.forEach { uri ->
                                        check(viewModel.deletePhoneFile(uri)) {
                                            phoneDeleteFailed
                                        }
                                    }
                                    refreshPhone()
                                } else {
                                    viewModel.deleteRemoteFiles(ref, selection.remotePaths)
                                    loadRemote(remoteListing!!.path)
                                }
                            }.onFailure {
                                operationError = it.message ?: deleteFailed
                            }
                        }
                    },
                ) {
                    Text(
                        stringResource(
                            if (permanent) {
                                R.string.dsh_file_browser_confirm_delete
                            } else {
                                R.string.dsh_file_browser_continue
                            },
                        ),
                    )
                }
            },
        )
    }
}

@Composable
private fun BrowserPaneHeader(
    title: String,
    icon: @Composable () -> Unit,
    path: String,
    expanded: Boolean,
    onExpand: () -> Unit,
    actions: @Composable () -> Unit,
) {
    Surface(Modifier.fillMaxWidth(), tonalElevation = 2.dp) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !expanded, onClick = onExpand)
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                icon()
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        path,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    stringResource(
                        if (expanded) {
                            R.string.dsh_file_browser_section_expanded
                        } else {
                            R.string.dsh_file_browser_expand_section
                        },
                        title,
                    ),
                )
            }
            if (expanded) actions()
        }
    }
}

@Composable
private fun BrowserNavigationActions(
    onEditPath: (() -> Unit)?,
    onWorkspace: (() -> Unit)?,
    onHome: (() -> Unit)?,
    homeContentDescription: String,
    onUp: (() -> Unit)?,
    onRefresh: (() -> Unit)?,
    onCreateDirectory: (() -> Unit)?,
    transferSourceSide: BrowserSide,
    selectedCount: Int,
    canTransfer: Boolean,
    onTransfer: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        onEditPath?.let { action ->
            IconButton(onClick = action) {
                Icon(Icons.Outlined.Edit, stringResource(R.string.dsh_file_browser_remote_path))
            }
        }
        onWorkspace?.let { action ->
            IconButton(onClick = action) {
                Icon(Icons.Outlined.FolderOpen, stringResource(R.string.dsh_file_browser_workspace))
            }
        }
        IconButton(onClick = { onHome?.invoke() }, enabled = onHome != null) {
            Icon(Icons.Outlined.Home, homeContentDescription)
        }
        IconButton(onClick = { onUp?.invoke() }, enabled = onUp != null) {
            Icon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.dsh_file_browser_parent_directory))
        }
        IconButton(onClick = { onRefresh?.invoke() }, enabled = onRefresh != null) {
            Icon(Icons.Outlined.Refresh, stringResource(R.string.dsh_file_browser_refresh))
        }
        IconButton(onClick = { onCreateDirectory?.invoke() }, enabled = onCreateDirectory != null) {
            Icon(Icons.Outlined.CreateNewFolder, stringResource(R.string.dsh_file_browser_create_directory))
        }
        val transferEnabled = canTransfer && selectedCount > 0
        IconButton(onClick = onTransfer, enabled = transferEnabled) {
            Surface(
                modifier = Modifier.size(32.dp),
                shape = CircleShape,
                color = if (transferEnabled) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                },
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        if (transferSourceSide == BrowserSide.PHONE) {
                            Icons.Outlined.ArrowDownward
                        } else {
                            Icons.Outlined.ArrowUpward
                        },
                        stringResource(
                            if (transferSourceSide == BrowserSide.PHONE) {
                                R.string.dsh_file_browser_upload_to_remote
                            } else {
                                R.string.dsh_file_browser_download_to_phone
                            },
                        ),
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun PhoneEntryRow(
    entry: AndroidFileBrowserEntry,
    selected: Boolean,
    onSelect: () -> Unit,
    onOpen: (() -> Unit)?,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) = FileEntryRow(
    name = entry.name,
    secondary = if (entry.isDirectory) stringResource(R.string.dsh_file_browser_directory) else formatBytes(entry.size),
    directory = entry.isDirectory,
    symlink = false,
    selectable = entry.readable,
    selected = selected,
    onSelect = onSelect,
    onOpen = onOpen,
    onRename = onRename,
    onDelete = onDelete,
)

@Composable
private fun RemoteEntryRow(
    entry: DshFileBrowserEntry,
    selected: Boolean,
    onSelect: () -> Unit,
    onOpen: (() -> Unit)?,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) = FileEntryRow(
    name = entry.name,
    secondary = when (entry.kind) {
        DshBrowserEntryKind.DIRECTORY -> stringResource(R.string.dsh_file_browser_directory)
        DshBrowserEntryKind.SYMLINK -> stringResource(R.string.dsh_file_browser_symlink_not_transferable)
        else -> formatBytes(entry.size)
    },
    directory = entry.kind == DshBrowserEntryKind.DIRECTORY,
    symlink = entry.kind == DshBrowserEntryKind.SYMLINK,
    selectable = entry.transferable && entry.readable,
    selected = selected,
    onSelect = onSelect,
    onOpen = onOpen,
    onRename = onRename,
    onDelete = onDelete,
)

@Composable
private fun FileEntryRow(
    name: String,
    secondary: String,
    directory: Boolean,
    symlink: Boolean,
    selectable: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    onOpen: (() -> Unit)?,
    onRename: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    var menu by remember { mutableStateOf(false) }
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected, onCheckedChange = { onSelect() }, enabled = selectable)
            Icon(if (directory) Icons.Outlined.Folder else Icons.Outlined.Description, null)
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                TextButton(onClick = { onOpen?.invoke() ?: onSelect() }, enabled = onOpen != null || selectable) {
                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(secondary, style = MaterialTheme.typography.labelSmall)
            }
            Box {
                IconButton(onClick = { menu = true }, enabled = onRename != null || onDelete != null) {
                    Icon(Icons.Outlined.MoreVert, stringResource(R.string.dsh_file_browser_actions))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    onRename?.let { action ->
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_file_browser_rename)) },
                            leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                            onClick = {
                                menu = false
                                action()
                            },
                        )
                    }
                    onDelete?.let { action ->
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.dsh_file_browser_delete)) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null) },
                            onClick = {
                                menu = false
                                action()
                            },
                        )
                    }
                }
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun TransferQueue(
    transfers: List<DshGenericFileTransfer>,
    expanded: Boolean,
    onToggle: () -> Unit,
    onPause: (DshGenericFileTransfer) -> Unit,
    onResume: (DshGenericFileTransfer) -> Unit,
    onCancel: (DshGenericFileTransfer) -> Unit,
    onRetry: (DshGenericFileTransfer) -> Unit,
    onResolve: (DshGenericFileTransfer, DshFileConflictPolicy, Boolean) -> Unit,
    onClear: () -> Unit,
) {
    Surface(Modifier.fillMaxWidth(), tonalElevation = 4.dp) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onToggle) {
                    Icon(if (expanded) Icons.Outlined.KeyboardArrowDown else Icons.Outlined.KeyboardArrowUp, null)
                    Text(stringResource(R.string.dsh_file_browser_queue_count, transfers.size))
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onClear, enabled = transfers.any { it.state in COMPLETED_STATES }) {
                    Text(stringResource(R.string.dsh_file_browser_clear_finished))
                }
            }
            if (expanded) {
                LazyColumn(Modifier.fillMaxWidth().height(132.dp)) {
                    items(transfers, key = { it.transferId }) { transfer ->
                        var applyToBatch by remember(transfer.transferId) { mutableStateOf(false) }
                        Column(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TransferStateIcon(transfer.state)
                                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                                    Text(transfer.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        stringResource(
                                            R.string.dsh_file_browser_transfer_summary,
                                            if (transfer.direction == DshBrowserTransferDirection.UPLOAD) {
                                                stringResource(R.string.dsh_file_browser_uploading)
                                            } else {
                                                stringResource(R.string.dsh_file_browser_downloading)
                                            },
                                            transfer.progressPercent,
                                            transferStateLabel(transfer.state),
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                when (transfer.state) {
                                    DshGenericTransferState.RUNNING,
                                    DshGenericTransferState.QUEUED,
                                    -> IconButton(onClick = { onPause(transfer) }) {
                                        Icon(Icons.Outlined.Pause, stringResource(R.string.dsh_file_browser_pause))
                                    }

                                    DshGenericTransferState.PAUSED -> IconButton(onClick = { onResume(transfer) }) {
                                        Icon(Icons.Outlined.PlayArrow, stringResource(R.string.dsh_file_browser_resume))
                                    }

                                    DshGenericTransferState.FAILED -> if (transfer.isRetryable) {
                                        IconButton(onClick = { onRetry(transfer) }) {
                                            Icon(Icons.Outlined.Refresh, stringResource(R.string.dsh_file_browser_retry))
                                        }
                                    }

                                    else -> Unit
                                }
                                if (transfer.state !in COMPLETED_STATES) {
                                    IconButton(onClick = { onCancel(transfer) }) {
                                        Icon(Icons.Outlined.Cancel, stringResource(R.string.dsh_file_browser_cancel))
                                    }
                                }
                            }
                            LinearProgressIndicator(
                                progress = { transfer.progressPercent / 100f },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (transfer.state == DshGenericTransferState.WAITING_CONFLICT) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Checkbox(checked = applyToBatch, onCheckedChange = { applyToBatch = it })
                                    Text(
                                        stringResource(R.string.dsh_file_browser_apply_to_batch),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                                Row(Modifier.horizontalScroll(rememberScrollState())) {
                                    TextButton(onClick = {
                                        onResolve(transfer, DshFileConflictPolicy.OVERWRITE, applyToBatch)
                                    }) { Text(stringResource(R.string.dsh_file_browser_overwrite)) }
                                    TextButton(onClick = {
                                        onResolve(transfer, DshFileConflictPolicy.KEEP_BOTH, applyToBatch)
                                    }) { Text(stringResource(R.string.dsh_file_browser_keep_both)) }
                                    TextButton(onClick = {
                                        onResolve(transfer, DshFileConflictPolicy.SKIP, applyToBatch)
                                    }) { Text(stringResource(R.string.dsh_file_browser_skip)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransferStateIcon(state: DshGenericTransferState) {
    val icon = when (state) {
        DshGenericTransferState.COMPLETED -> Icons.Outlined.CheckCircle

        DshGenericTransferState.FAILED -> Icons.Outlined.ErrorOutline

        DshGenericTransferState.PAUSED,
        DshGenericTransferState.WAITING_CONFLICT,
        -> Icons.Outlined.Pause

        else -> Icons.Outlined.Description
    }
    Icon(icon, null, Modifier.size(20.dp))
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { OutlinedTextField(value = value, onValueChange = { value = it }, singleLine = true) },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.dsh_file_browser_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value.trim()) }, enabled = value.trim().isNotEmpty()) {
                Text(stringResource(R.string.dsh_file_browser_confirm))
            }
        },
    )
}

private val COMPLETED_STATES = setOf(
    DshGenericTransferState.COMPLETED,
    DshGenericTransferState.SKIPPED,
    DshGenericTransferState.CANCELLED,
)

@Composable
private fun transferStateLabel(state: DshGenericTransferState): String = when (state) {
    DshGenericTransferState.QUEUED -> stringResource(R.string.dsh_file_browser_state_queued)
    DshGenericTransferState.RUNNING -> stringResource(R.string.dsh_file_browser_state_running)
    DshGenericTransferState.PAUSED -> stringResource(R.string.dsh_file_browser_state_paused)
    DshGenericTransferState.WAITING_CONFLICT -> stringResource(R.string.dsh_file_browser_state_waiting_conflict)
    DshGenericTransferState.COMPLETED -> stringResource(R.string.dsh_file_browser_state_completed)
    DshGenericTransferState.SKIPPED -> stringResource(R.string.dsh_file_browser_state_skipped)
    DshGenericTransferState.CANCELLED -> stringResource(R.string.dsh_file_browser_state_cancelled)
    DshGenericTransferState.FAILED -> stringResource(R.string.dsh_file_browser_state_failed)
}

@Composable
private fun formatBytes(value: Long?): String = when {
    value == null -> ""
    value < 1024 -> stringResource(R.string.dsh_file_browser_bytes, value)
    value < 1024 * 1024 -> stringResource(R.string.dsh_file_browser_kib, value / 1024.0)
    value < 1024L * 1024 * 1024 -> stringResource(R.string.dsh_file_browser_mib, value / (1024.0 * 1024.0))
    else -> stringResource(R.string.dsh_file_browser_gib, value / (1024.0 * 1024.0 * 1024.0))
}

/** Download targets are the currently browsed SAF directory, never merely its authorization root. */
internal fun <T> currentFileBrowserDestination(stack: List<T>): T? = stack.lastOrNull()
