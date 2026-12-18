package com.labteto.dshmobile.ui.screens.main

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.data.MoveOutcome
import com.labteto.dshmobile.data.QuestionOutcome
import com.labteto.dshmobile.data.SessionRow
import com.labteto.dshmobile.data.anchorAfterMove
import com.labteto.dshmobile.data.failureNotice
import com.labteto.dshmobile.data.moveByStep
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chatlist_archived
import com.labteto.dshmobile.shared.resources.chatlist_archived_none
import com.labteto.dshmobile.shared.resources.chatlist_empty
import com.labteto.dshmobile.shared.resources.chatlist_group_other
import com.labteto.dshmobile.shared.resources.chatlist_pinned
import com.labteto.dshmobile.shared.resources.chatlist_refresh
import com.labteto.dshmobile.shared.resources.chatlist_refresh_failed
import com.labteto.dshmobile.shared.resources.chatlist_reorder_blocked
import com.labteto.dshmobile.shared.resources.chatlist_reorder_failed
import com.labteto.dshmobile.shared.resources.chatlist_reorder_project_failed
import com.labteto.dshmobile.shared.resources.chatlist_reorder_projects
import com.labteto.dshmobile.shared.resources.chatlist_reorder_scope
import com.labteto.dshmobile.shared.resources.chatlist_search_empty
import com.labteto.dshmobile.shared.resources.chatlist_search_refine
import com.labteto.dshmobile.shared.resources.common_search
import com.labteto.dshmobile.shared.resources.ink_chat_sessions
import com.labteto.dshmobile.shared.resources.questions_answer_refused
import com.labteto.dshmobile.shared.resources.questions_answer_unsent
import com.labteto.dshmobile.ui.LocalSessionStore
import com.labteto.dshmobile.ui.components.AmbientOrbBackdrop
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsToastHost
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.PlatformBackHandler
import com.labteto.dshmobile.ui.components.PrtsStripeBand
import com.labteto.dshmobile.ui.components.PullToRefreshIndicator
import com.labteto.dshmobile.ui.components.prtsHalftone
import com.labteto.dshmobile.ui.components.rememberDsHaptics
import com.labteto.dshmobile.ui.components.rememberDsToast
import com.labteto.dshmobile.ui.components.rememberPullToRefresh
import com.labteto.dshmobile.ui.input.AppShortcut
import com.labteto.dshmobile.ui.input.LocalShortcutRouter
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Base nonblank prefix and Show more step for a compact workspace in the project view.
 */
internal const val WORKSPACE_PREVIEW_LIMIT = 5

/** The quick filters above the list. */
internal enum class DrawerFilter { All, Running, NeedsYou, Archived }

// ---------------------------------------------------------------------------
// What the drawer needs from the platform it runs on
// ---------------------------------------------------------------------------

/**
 * The drawer's own preferences, kept on the phone per harness: the order of the list, the order of the
 * sessions that belong to no workspace, and which project headers are folded shut.
 *
 * Android keeps them in `HostsStore` (DataStore). Each flow gives what is saved, then every change.
 */
interface SessionDrawerPrefs {
    /** The saved order as written, normalized by the reader with [normalizeSessionSort]. */
    val sessionSort: Flow<String>
    suspend fun setSessionSort(value: String)

    /** The sessions in no workspace, in the order arranged on this phone, for the harness [hostKey]. */
    fun ungroupedOrder(hostKey: String?): Flow<List<String>>
    suspend fun setUngroupedOrder(hostKey: String, ids: List<String>)

    /** The project headers folded shut on this phone, for the harness [hostKey]. */
    fun collapsedProjects(hostKey: String?): Flow<Set<String>>
    suspend fun setProjectCollapsed(hostKey: String, projectKey: String, collapsed: Boolean)
}

/**
 * The local calendar, for the list's date headings.
 *
 * A day is an opaque number: two instants on the same local day give the same one, and [label] turns it
 * back into words. Android answers with `java.time` in the device's zone and the app's locale.
 */
interface DrawerCalendar {
    /** The local day [epochMs] falls on. */
    fun dayOf(epochMs: Long): Long

    /** "Today", "Yesterday", or the date in the locale's medium style. */
    @Composable
    fun label(day: Long): String
}

/**
 * Which of the drawer's dialogs are open. The host holds it, because its own verbs (a project being
 * started from the new-session dialog) close a dialog too.
 */
@Stable
class SessionDrawerDialogs {
    var newSession by mutableStateOf(false)
    var newWorkspace by mutableStateOf(false)
    var workspaces by mutableStateOf(false)
}

/**
 * The built-in harness's project verbs: Android only, and only while that harness is the one connected.
 * The drawer shows none of them when the host passes null.
 */
class DrawerProjects(
    /** The overflow menu's Projects entry. */
    val onOpen: () -> Unit,
    /** Rows at the foot of the new-session dialog: the ways to start a project there. */
    val newSessionRows: @Composable ColumnScope.() -> Unit,
    /**
     * What the workspace list adds to each row, and the dialogs those rows open. Composed inside that
     * dialog, so whatever it remembers lives as long as the list; [onDismiss] closes the list.
     */
    val workspaceExtras: @Composable (onDismiss: () -> Unit) -> WorkspaceListExtras,
)

/**
 * The sessions drawer: the Ink redesign's "Sessions" screen.
 *
 * The structure follows the mock — wordmark and harness status at the top, a hero title with the
 * current workspace and model, quick filters with live counts, the one session that needs a person,
 * the list of sessions, and a "start a task" bar pinned to the bottom.
 *
 * What it keeps from the old drawer is all the behaviour: manual vs recency ordering, the search
 * field and content results, pinning, subagent nesting with its disclosure chevrons, archiving (now
 * a filter rather than a section at the foot), and the per-session hold menu. Workspace management
 * moved into the overflow menu, because the mock's flat list has no room for a workspace header —
 * but the verbs are all still there.
 *
 * Three orders, one preference ([SessionDrawerPrefs.sessionSort]):
 *  - **Manual** follows the harness's own workspace order in one list with no date headings (that
 *    order does not follow the dates, so a heading over it would repeat; each row says how long ago
 *    it changed), and a session can be moved to a new place *within its workspace* (the harness
 *    cannot move a session between workspaces): "Move session" in its hold menu lifts it, then a drag
 *    places it. Sessions in no workspace are ordered on the phone.
 *  - **Last updated** is newest first under date headings, each day named once.
 *  - **By project** groups under collapsible workspace headers, same order inside each, same move;
 *    a project is moved by holding its header and dragging.
 *
 * It reads the store from [LocalSessionStore]. What only a platform can answer comes in as parameters:
 * [prefs] for the phone-side preferences, [calendar] for the date headings, [announceMove] to tell a
 * screen reader where a moved row landed (its 1-based position and the size of its group),
 * [onOpenAutomations] (null hides the entry) and [projects] (null hides the built-in harness's
 * project verbs). [features] says what else the platform has: Settings (the gear and the harness
 * pill open it), or, where there is none yet, a Disconnect entry that calls [onDisconnect]. The
 * Android host is `ChatListDrawer` in `:app`; the iOS one is `IosSessionDrawer`.
 */
@Composable
fun SessionDrawer(
    prefs: SessionDrawerPrefs,
    calendar: DrawerCalendar,
    dialogs: SessionDrawerDialogs,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenAutomations: (() -> Unit)?,
    announceMove: (position: Int, size: Int) -> Unit,
    projects: DrawerProjects?,
    features: MainFeatures = MainFeatures.Android,
    onDisconnect: () -> Unit = {},
    pinControl: (@Composable () -> Unit)? = null,
    hostBadges: Map<String, com.labteto.dshmobile.core.wire.HostBadgeInfo> = emptyMap(),
    peerHomes: Map<String, String> = emptyMap(),
    onOpenHosts: (() -> Unit)? = null,
    onOpenQrScan: (() -> Unit)? = null,
) {
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val haptics = rememberDsHaptics()
    val store = LocalSessionStore.current
    val automationAvailable by store.automationAvailable.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val sessions by store.sessions.collectAsStateWithLifecycle()
    val workspaces by store.workspaces.collectAsStateWithLifecycle()
    val archivedIds by store.archivedSessionIds.collectAsStateWithLifecycle()
    val searchResults by store.searchResults.collectAsStateWithLifecycle()
    val contentSearchAvailable by store.contentSearchAvailable.collectAsStateWithLifecycle()
    val currentSessionId by store.currentSessionId.collectAsStateWithLifecycle()
    val unreadCompletedIds by store.unreadCompletedSessionIds.collectAsStateWithLifecycle()
    val activeHostId by store.activeHostId.collectAsStateWithLifecycle()
    val hostInfo by store.hostInfo.collectAsStateWithLifecycle()
    val workspaceTitleBySessionId = remember(workspaces) {
        buildMap<String, String> {
            for (ws in workspaces) {
                val label = ws.title.ifBlank { basename(ws.path) }
                if (label.isNotBlank()) {
                    for (sid in ws.sessionIds) {
                        if (sid !in this) put(sid, label)
                    }
                }
            }
        }
    }
    // Null against a harness without pinning (before 0.1.7), which hides the action.
    val pinnedIds by store.pinnedSessionIds.collectAsStateWithLifecycle()
    val pendingApproval by store.pendingApproval.collectAsStateWithLifecycle()
    val models by store.models.collectAsStateWithLifecycle()
    val connection by store.connectionState.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(DrawerFilter.All) }
    var selectedHostId by remember { mutableStateOf<String?>(null) }
    // If the user selects a specific host tab whose sessions are missing (e.g. initial fan-out missed
    // a large host over mobile Tailnet), trigger a targeted single-host fetch immediately.
    LaunchedEffect(selectedHostId, connection.phase) {
        val targetHost = selectedHostId ?: return@LaunchedEffect
        if (connection.phase != ConnectionPhase.CONNECTED) return@LaunchedEffect
        val hasRows = sessions.any { com.labteto.dshmobile.core.wire.PeerMeshIds.hostIdOf(it.sessionId) == targetHost }
        if (!hasRows) {
            store.refreshSessionsForHost(targetHost)
        }
    }
    val orderedHosts = remember(hostBadges) { orderedHostBadges(hostBadges) }
    val hostTabs = remember(orderedHosts) {
        buildList {
            add(null to "全部")
            orderedHosts.forEach { badge -> add(badge.hostId to badge.displayLabel) }
        }
    }
    val onlineHostCount = remember(hostBadges) {
        if (hostBadges.isEmpty()) null else hostBadges.values.count { it.state == com.labteto.dshmobile.core.wire.PeerConnectionState.CONNECTED }
    }
    val totalHostCount = if (hostBadges.isEmpty()) null else hostBadges.size
    // Persisted, not remembered: the order you read your sessions in is a preference.
    val sessionSort by prefs.sessionSort.collectAsStateWithLifecycle(initialValue = SORT_PROJECT)
    val sort = normalizeSessionSort(sessionSort)
    val sortByRecency = sort == SORT_UPDATED
    val byProject = !sortByRecency

    // Per-host, per-phone state the harness has no place for: the order of sessions that belong to no
    // workspace, and which project headers the reader folded shut.
    val hostKey = connection.host?.let { "${it.baseUrl}|${it.id}" }
    val savedUngrouped by remember(hostKey) { prefs.ungroupedOrder(hostKey) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    // What the reader just arranged, shown until the saved copy catches up so a drop never flickers.
    var ungroupedOverride by remember(hostKey) { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(savedUngrouped) {
        if (ungroupedOverride != null && ungroupedOverride == savedUngrouped) ungroupedOverride = null
    }
    val savedCollapsed by remember(hostKey) { prefs.collapsedProjects(hostKey) }
        .collectAsStateWithLifecycle(initialValue = emptySet())
    val collapsedNow = remember(hostKey) { mutableStateMapOf<String, Boolean>() }
    fun collapsePrefKey(key: String): String =
        if (key == OTHER_BLOCK_KEY && selectedHostId != null) "$OTHER_BLOCK_KEY:$selectedHostId" else key
    fun isProjectCollapsed(key: String): Boolean {
        val prefKey = collapsePrefKey(key)
        collapsedNow[prefKey]?.let { return it }
        if (prefKey in savedCollapsed) return true
        if (key == OTHER_BLOCK_KEY && selectedHostId != null) {
            if ("open:$prefKey" in savedCollapsed) return false
            return OTHER_BLOCK_KEY in savedCollapsed
        }
        return false
    }

    val toast = rememberDsToast()
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val reorder = remember(listState, haptics, scope, density) {
        ReorderState(
            listState = listState,
            scope = scope,
            haptics = haptics,
            edgePx = with(density) { 72.dp.toPx() },
            maxStepPx = with(density) { 14.dp.toPx() },
        )
    }
    // Keyboard shortcuts that act on this list: Ctrl+N opens the new-session picker, Ctrl+F opens
    // the search (and takes focus again when it is already open). The shell reveals the list first.
    val shortcutRouter = LocalShortcutRouter.current
    var searchFocusTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(shortcutRouter) {
        shortcutRouter.events.collect { shortcut ->
            when (shortcut) {
                AppShortcut.NewSession -> dialogs.newSession = true
                AppShortcut.SearchSessions -> {
                    searchOpen = true
                    searchFocusTick++
                }
                else -> Unit
            }
        }
    }
    // Subagent disclosure is independent of compact workspace expansion and keyed by host.
    val collapsed = remember(hostKey) { mutableStateMapOf<String, Boolean>() }
    val hapticsTap = { haptics.tap() }

    // ---- Pull to refresh -------------------------------------------------------------------
    // The store keeps this list current by itself: pushes carry most changes and the fallback
    // re-reads on open, on resume and every so often. This is the manual version — a person who
    // wants to be sure, and the only refresh that says so where the gesture happened. The read is
    // quiet: a failure lands as a toast in the drawer, not as a banner on the chat underneath it.
    val refreshLabel = stringResource(Res.string.chatlist_refresh)
    val refreshFailedLabel = stringResource(Res.string.chatlist_refresh_failed)
    var refreshFailure by remember { mutableStateOf<String?>(null) }
    val refresh = rememberPullRefreshCycle(
        scope = scope,
        read = { store.refreshSessions(quiet = true) },
        onDone = { haptics.confirm() },
        onFailed = { _ ->
            haptics.reject()
        },
    )
    val refreshPhase by refresh.phase.collectAsStateWithLifecycle()
    val pull = rememberPullToRefresh(
        phase = refreshPhase,
        onRefresh = refresh::start,
        // A held row is being dragged by the finger; the pull would fight it for the same gesture.
        enabled = !reorder.active,
    )
    // The toast waits for the cross to leave: two floating plates in the same place would collide.
    LaunchedEffect(refreshFailure) {
        val failure = refreshFailure ?: return@LaunchedEffect
        delay(320)
        toast.second(failure)
        refreshFailure = null
    }

    LaunchedEffect(query) {
        delay(250)
        store.search(query.trim())
    }

    // Local matching is not debounced: it is a string comparison over a list already in memory, and
    // making someone wait a quarter second for it is what made search feel like it did nothing.
    val searchHits = remember(sessions, workspaces, archivedIds, query, searchResults) {
        deriveSearchResults(
            sessions = sessions,
            workspaces = workspaces,
            archivedIds = archivedIds,
            query = query,
            contentHits = searchResults,
        )
    }

    // Blank sessions are scratch space the harness reuses; subagent transcripts belong under their
    // parent, not as top-level rows.
    val sessionsById = remember(sessions) { sessions.associateBy { it.sessionId } }
    val listable = remember(sessions, archivedIds) {
        sessions.filter { it.sessionId !in archivedIds && !it.blank }
    }
    val archivedSessions = remember(sessions, archivedIds) {
        sessions.filter { it.sessionId in archivedIds && it.origin != "subagent" }
    }
    val archivedSorted = remember(archivedSessions) {
        archivedSessions.sortedByDescending(SessionRow::updatedAt)
    }

    // Subagents are never rendered in the sidebar (minimum hierarchy is session; subagents remain
    // reachable from the chat top bar's Team / Subagents controls). Keep `childrenByParent` only for
    // workspace-level attention badges and exclude every subagent from top-level rows.
    val childrenByParent = remember(listable) { indexSubagents(listable, sessionsById) }
    val nestedIds = remember(listable, childrenByParent) {
        buildSet {
            childrenByParent.values.forEach { list -> list.forEach { add(it.sessionId) } }
            listable.forEach { if (it.origin == "subagent") add(it.sessionId) }
        }
    }
    // Every session between the open one and the root, so its ancestors default to open.
    val openPath = remember(currentSessionId, sessionsById) {
        sessionOpenPath(currentSessionId, sessionsById)
    }
    val workspaceExpansion = rememberWorkspaceExpansion()
    // A newly opened target (including a search hit) reveals its lineage once. A subsequent manual
    // fold is respected; do not force a project open on every recomposition.
    val targetProjects = remember(workspaces, openPath) {
        workspaces.filter { workspace -> workspace.sessionIds.any { it in openPath } }.map { it.workspaceId }
    }
    LaunchedEffect(hostKey, currentSessionId, openPath, targetProjects) {
        openPath.forEach { collapsed.remove(it) }
        targetProjects.forEach { collapsedNow[it] = false }
    }
    fun isExpanded(sessionId: String): Boolean = collapsed[sessionId]?.not() ?: (sessionId in openPath)
    fun toggleChildren(sessionId: String) {
        collapsed[sessionId] = isExpanded(sessionId)
    }

    // Top-level rows grouped into blocks that share one order: each workspace's sessions in the
    // harness's order, then the sessions that belong to none, in the order saved on this phone.
    // Manual order is the blocks end to end, which is what `sessionSort = manual` means.
    val ungroupedOrder = ungroupedOverride ?: savedUngrouped
    val blocks = remember(listable, workspaces, nestedIds, ungroupedOrder, byProject) {
        val built = buildSessionBlocks(listable, workspaces, nestedIds, ungroupedOrder)
        if (byProject) sortBlocksByRecentActivity(built) else built
    }
    val roots = remember(blocks, sortByRecency) {
        val ordered = flattenBlocks(blocks)
        if (sortByRecency) ordered.sortedByDescending(SessionRow::updatedAt) else ordered
    }
    LaunchedEffect(hostKey, byProject, filter, query.isBlank(), blocks, childrenByParent) {
        if (byProject && filter == DrawerFilter.All && query.isBlank()) blocks.filterNot { it.isOther }.forEach { block ->
            workspaceExpansion.observeAttention(
                hostKey, block.key, workspaceAttentionBaseline(block.roots, childrenByParent), block.roots.size,
            )
        }
    }
    // While a unit is held, the blocks show its live order; the rest of the screen keeps `blocks`.
    val liveBlocks = when {
        !reorder.active -> blocks
        reorder.groupKey == PROJECTS_GROUP -> withLiveBlockOrder(blocks, reorder.liveOrder)
        else -> withLiveOrder(blocks, reorder.groupKey, reorder.liveOrder)
    }
    // A move only makes sense on the whole list: a filtered or searched view hides the neighbours a
    // row would be placed between, and an archived row is not part of any order.
    val reorderEnabled = !sortByRecency && filter == DrawerFilter.All && query.isBlank() &&
        connection.phase == ConnectionPhase.CONNECTED
    // A row lifted from its menu has no finger holding it, so it can outlive the conditions that let
    // it move: the filter, the search, the order or the connection changing underneath it puts it back.
    LaunchedEffect(reorderEnabled) { if (!reorderEnabled && reorder.active) reorder.cancel() }
    // Back puts a lifted row down before it does anything else.
    PlatformBackHandler(enabled = reorder.active) { reorder.onGestureEnd() }
    val runningCount = remember(listable) { listable.count { it.running } }
    val needsYouCount = remember(listable) { listable.count { it.pendingInteraction != null } }
    val pinnedIdSet = remember(pinnedIds) { pinnedIds?.toHashSet() }
    val pinnedRows = remember(pinnedIds, sessionsById, archivedIds) {
        pinnedIds.orEmpty().mapNotNull { id ->
            sessionsById[id]?.takeIf { !it.blank && it.sessionId !in archivedIds && it.origin != "subagent" }
        }
    }

    /** Left sidebar minimum hierarchy is session — subagents are not expanded in the drawer. */
    fun subtree(root: SessionRow): List<Pair<SessionRow, Int>> = listOf(root to 0)

    fun openSession(sessionId: String) {
        // A lifted row is put down where it stands before anything else opens.
        if (reorder.active) reorder.onGestureEnd()
        // Close first. Waiting for the session to load before the drawer moved made every switch
        // feel like a stall; the transcript shows its own skeleton.
        hapticsTap()
        onClose()
        scope.launch { store.openSession(sessionId) }
    }

    // ---- Reordering: what a drop, or a "Move up" from TalkBack, actually does ---------------------
    val moveFailedText = stringResource(Res.string.chatlist_reorder_failed)
    val projectMoveFailedText = stringResource(Res.string.chatlist_reorder_project_failed)
    val staysInProjectText = stringResource(Res.string.chatlist_reorder_blocked)
    val otherName = stringResource(Res.string.chatlist_group_other)
    val answerRefused = stringResource(Res.string.questions_answer_refused)
    val answerUnsent = stringResource(Res.string.questions_answer_unsent)

    /** What to tell the person about an approval answer, or null when the harness took it. */
    fun refusalOf(outcome: QuestionOutcome): String? = when (outcome) {
        is QuestionOutcome.Accepted -> null
        // The template's one `%1$s`, filled as `String.format` filled it (the reason is known only later).
        is QuestionOutcome.Refused -> answerRefused.replace("%1\$s", outcome.reason)
        is QuestionOutcome.Unsent -> answerUnsent
    }
    // The list's own keys, so the held unit can be found and measured: a session row, or a project
    // header. Computed lazily on demand during reorder rather than traversing all sessions on every recomposition.
    val blockOf = remember(liveBlocks) {
        HashMap<String, SessionBlock>(listable.size).apply {
            for (block in liveBlocks) for (root in block.roots) put(root.sessionId, block)
        }
    }
    val blockByKey = remember(liveBlocks) { liveBlocks.associateBy { it.key } }
    val blockOrderByKey = remember(liveBlocks) {
        liveBlocks.associate { block -> block.key to block.roots.map { it.sessionId } }
    }
    val blockIndexByKey = remember(blockOrderByKey) {
        blockOrderByKey.mapValues { (_, ids) ->
            HashMap<String, Int>(ids.size).apply {
                ids.forEachIndexed { idx, id -> put(id, idx) }
            }
        }
    }
    fun keysForUnit(id: String): List<String> {
        val block = blockByKey[id]
        if (block != null) {
            val expanded = byProject && !isProjectCollapsed(block.key)
            if (!expanded) return projectUnitKeys(projectKey(block.key), emptyList(), block.key, false)
            val rowKeys = ArrayList<String>(block.roots.size)
            for (root in block.roots) {
                for ((row, _) in subtree(root)) rowKeys += rowKey(row.sessionId)
            }
            return projectUnitKeys(projectKey(block.key), rowKeys, block.key, true)
        }
        val row = sessionsById[id] ?: return emptyList()
        return subtree(row).map { (r, _) -> rowKey(r.sessionId) }
    }
    SideEffect {
        reorder.itemKeyOf = { group, id -> if (group == PROJECTS_GROUP) projectKey(id) else rowKey(id) }
        reorder.keysOf = ::keysForUnit
        reorder.onDropped = { drop ->
            if (drop.changed) {
                scope.launch {
                    val anchor = anchorAfterMove(drop.order, drop.id)
                    val failure: String? = when (drop.group) {
                        PROJECTS_GROUP -> (store.moveWorkspace(drop.id, anchor) as? MoveOutcome.Failed)
                            ?.let { failureNotice(projectMoveFailedText, it.reason) }
                        // No workspace, so no host-side order to move within: the arrangement is
                        // this phone's, kept per host.
                        OTHER_BLOCK_KEY -> {
                            ungroupedOverride = drop.order
                            val kept = hostKey?.let { key ->
                                runCatching { prefs.setUngroupedOrder(key, drop.order) }.isSuccess
                            } ?: false
                            if (kept) null else moveFailedText.also { ungroupedOverride = null }
                        }
                        else -> (store.moveSession(drop.group, drop.id, anchor) as? MoveOutcome.Failed)
                            ?.let { failureNotice(moveFailedText, it.reason) }
                    }
                    if (failure != null) {
                        haptics.reject()
                        toast.second(failure)
                    }
                }
            }
        }
    }

    /** "Move up" / "Move down" for a screen reader: the same commit path as a drag, one place at a time. */
    fun stepUnit(group: String, order: List<String>, id: String, step: Int): Boolean {
        val next = moveByStep(order, id, step) ?: return false
        haptics.selection()
        reorder.onDropped(DropResult(id, group, next, changed = true, releasedOutside = false))
        announceMove(next.indexOf(id) + 1, next.size)
        return true
    }

    val hostName = connection.host?.name
        ?: connection.host?.host
        ?: hostInfo?.home?.let { basename(it) }
        ?: "DSH"
    val workspacePath = sessionsById[currentSessionId]?.cwd
        ?: workspaces.firstOrNull()?.path
        ?: hostInfo?.home
    val modelLabel = models?.let { catalogue ->
        val current = catalogue.current
        catalogue.groups.firstOrNull { it.id == current.provider }
            ?.models?.firstOrNull { it.id == current.model }?.name
            ?: technicalDisplay(current.model)
    }

    val needsYouSession = remember(roots, sessionsById, pendingApproval) {
        val approvalSession = pendingApproval?.sessionId
        roots.firstOrNull { it.sessionId == approvalSession }
            ?: roots.firstOrNull { it.pendingInteraction != null }
    }
    val approval = pendingApproval?.takeIf { it.sessionId == needsYouSession?.sessionId }

    // ---- The header's pieces. A tall drawer lays them out in its column; a short one (a phone on its
    // side) makes them the list's own first items, so they scroll away and the sessions get the height.
    // ---- Quick filters. A horizontal row, because four counted chips cannot fit one phone
    // width at large type — the mock pushed the last one off the screen. The row scrolls and
    // fades at its trailing edge so there is never a chip half-cut with no way to reach it.
    // Each chip is drawn 36dp tall inside a 48dp touch target, so the row is 48dp and needs no
    // spacer above it.
    // While a row is held, the chips (which cannot be used mid-drag anyway) give way to a pill
    // that says what the held unit can and cannot do: the limit is the harness's (a session
    // cannot change workspace), so it is named rather than left to be discovered by a row that
    // will not go. It sits in the chips' own row, so it can never cover a session row.
    val projectsHint = stringResource(Res.string.chatlist_reorder_projects)
    val hintNow = when (val group = reorder.groupKey) {
        null -> ""
        PROJECTS_GROUP -> projectsHint
        else -> stringResource(
            Res.string.chatlist_reorder_scope,
            blocks.firstOrNull { it.key == group }?.workspace?.let { it.title.ifBlank { basename(it.path) } }
                ?: otherName,
        )
    }
    // What a short drawer says while a row is held: its filter row may be scrolled out of sight, so the
    // pill floats over the list instead. Kept past the drop so it fades out with its words.
    var shortHintShown by remember { mutableStateOf("") }
    if (hintNow.isNotEmpty()) shortHintShown = hintNow
    val titleRow: @Composable () -> Unit = {
        // ---- Hero title, workspace · model, quick actions --------------------------------------
        // The title is never cut: in a narrow pane it steps down a size, then the order moves into the
        // More menu, then the actions move under the title (DrawerTitleRow).
        DrawerTitleRow(
            title = stringResource(Res.string.ink_chat_sessions),
            subtitle = listOfNotNull(
                workspacePath?.takeIf { it.isNotBlank() }?.let { technicalDisplay(it) },
                modelLabel,
            ).joinToString(" · "),
            actionCount = 3,
            foldedActionCount = 2,
        ) { sortFolded ->
            val pickSort: (String) -> Unit = { next -> scope.launch { prefs.setSessionSort(next) } }
            // Search, sort and more are one family: bare 48dp icon buttons with a circular press, all
            // outline glyphs. (Sort and more used to be a bare clickable box, so their press was a
            // rectangle next to search's circle.)
            DsIconButton(
                icon = FeatherIcons.Search,
                contentDescription = stringResource(Res.string.common_search),
                onClick = {
                    searchOpen = !searchOpen
                    if (!searchOpen) query = ""
                },
                tint = colors.labelTertiary,
                iconSize = 20.dp,
                selected = searchOpen,
            )
            if (!sortFolded) SortButton(sort, pickSort)
            MoreMenu(
                automationAvailable = automationAvailable != false && onOpenAutomations != null,
                onNewSession = { dialogs.newSession = true },
                onNewWorkspace = { dialogs.newWorkspace = true },
                onWorkspaces = { dialogs.workspaces = true },
                onProjects = projects?.onOpen,
                onAutomations = onOpenAutomations ?: {},
                onRefresh = refresh::start,
                onDisconnect = if (features.disconnect) onDisconnect else null,
                // With no room for the Sort button its three orders are in this menu instead.
                sort = if (sortFolded) sort else null,
                onSort = pickSort,
            )
        }
    }
    val pickSort: (String) -> Unit = { next ->
        listState.requestScrollToItem(0)
        scope.launch { prefs.setSessionSort(next) }
    }
    LaunchedEffect(selectedHostId, filter, sort) {
        listState.scrollToItem(0)
    }
    val filterRow: @Composable (holding: Boolean) -> Unit = { holding ->
        PrtsDrawerFilterStrip(
            hostTabs = hostTabs,
            selectedHostId = selectedHostId,
            onSelectHost = { nextHost ->
                if (nextHost != selectedHostId) {
                    listState.requestScrollToItem(0)
                    selectedHostId = nextHost
                }
            },
            filter = filter,
            onFilter = { nextFilter ->
                if (nextFilter != filter) {
                    listState.requestScrollToItem(0)
                    filter = nextFilter
                }
            },
            runningCount = runningCount,
            needsYouCount = needsYouCount,
            sort = if (sortByRecency) SORT_UPDATED else SORT_PROJECT,
            onSelectSort = pickSort,
            holding = holding,
            hint = hintNow,
            pressing = reorder.atBoundary,
            onDone = reorder::onGestureEnd,
        )
    }
    val searchField: @Composable ColumnScope.() -> Unit = {
        DrawerSearch(
            open = searchOpen,
            query = query,
            onQueryChange = { query = it },
            focusTick = searchFocusTick,
            contentSearchAvailable = contentSearchAvailable,
        )
    }

    // Whether the needs-you card is open in place of the drawer. Only a short drawer has the choice; a
    // taller one keeps the card where it is. It starts shut for each session that needs you.
    var needsYouOpen by remember(needsYouSession?.sessionId) { mutableStateOf(false) }
    // Searching shows results, not the card.
    LaunchedEffect(searchOpen) { if (searchOpen) needsYouOpen = false }
    // The card, for wherever it is drawn: in the column, or [bounded] to the drawer once it has taken it over.
    val needsYouCard: @Composable (SessionRow, Boolean) -> Unit = { session, bounded ->
        NeedsYouCard(
            session = session,
            approvalTool = approval?.toolName,
            // The command alone, not "Run this command?" in front of it.
            approvalReason = approval?.let {
                val prompt = com.labteto.dshmobile.core.permission.approvalPromptOf(it.toolName, it.rawReason, it.reason)
                prompt.detail ?: prompt.text
            },
            onReview = { openSession(session.sessionId) },
            onApprove = approval?.let {
                approve@{
                    haptics.confirm()
                    // The result is not discarded: a refused or unsent approval leaves the
                    // host's wait open, and a card that quietly did nothing would read as
                    // a button that does nothing.
                    scope.launch {
                        refusalOf(store.respondApproval(it.sessionId, it.approvalId, true))?.let { message ->
                            haptics.reject()
                            toast.second(message)
                        }
                    }
                }
            },
            bounded = bounded,
            onCollapse = if (bounded) ({ needsYouOpen = false }) else null,
        )
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Judged here, on the drawer's own height, so that the very first frame is already the right one.
        val shortDrawer = drawerIsShort(maxHeight, LocalDensity.current.fontScale)
        // The strip, opened: the card takes the whole drawer (after the column, below), and Back closes it
        // before it does anything else.
        val needsYouExpanded = shortDrawer && needsYouOpen && needsYouSession != null && query.isBlank()
        PlatformBackHandler(enabled = needsYouExpanded) { needsYouOpen = false }
        // Opening the search puts its field in view.
        LaunchedEffect(searchOpen, shortDrawer) { if (searchOpen && shortDrawer) listState.animateScrollToItem(0) }
        Box(Modifier.fillMaxSize()) {
            AmbientOrbBackdrop(Modifier.fillMaxSize())
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.sidebar.copy(alpha = if (isDark) 0.88f else 0.90f))
                    .safeDrawingPadding()
                    // Kept, state and all, but not drawn while the opened card has the drawer.
                    .notPlacedWhen(needsYouExpanded),
            ) {
                // ---- Frosted PRTS / Rhine Top Chrome + Halftone + Filter Strip + Stripe Band ----
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.sidebar.copy(alpha = if (isDark) 0.92f else 0.94f))
                        .prtsHalftone(isDark),
                ) {
                    DrawerBrandRow(
                        hostName = hostName,
                        phase = connection.phase,
                        onPill = onOpenHosts ?: if (features.settings) ({ hapticsTap(); onOpenSettings() }) else null,
                        onSettings = if (features.settings) onOpenSettings else null,
                        pinControl = pinControl,
                        onlineHostCount = onlineHostCount,
                        totalHostCount = totalHostCount,
                        onSearch = {
                            hapticsTap()
                            searchOpen = !searchOpen
                            if (!searchOpen) query = ""
                        },
                        searchOpen = searchOpen,
                        onQrScan = onOpenQrScan,
                        moreControl = {
                            MoreMenu(
                                automationAvailable = automationAvailable != false && onOpenAutomations != null,
                                onNewSession = { dialogs.newSession = true },
                                onNewWorkspace = { dialogs.newWorkspace = true },
                                onWorkspaces = { dialogs.workspaces = true },
                                onProjects = projects?.onOpen,
                                onAutomations = onOpenAutomations ?: {},
                                onRefresh = refresh::start,
                                onDisconnect = if (features.disconnect) onDisconnect else null,
                            )
                        },
                        modifier = Modifier.padding(horizontal = 10.dp),
                    )
                    if (!shortDrawer) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderL1))
                        filterRow(reorder.active)
                        PrtsStripeBand()
                        if (searchOpen) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                                searchField()
                            }
                        }
                    } else {
                        PrtsStripeBand()
                    }
                }

                if (!shortDrawer) {
                    AnimatedVisibility(visible = needsYouSession != null && query.isBlank()) {
                        val session = needsYouSession
                        if (session != null) {
                            Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) { needsYouCard(session, false) }
                        }
                    }
                }

                Box(Modifier.weight(1f)) {
                LazyColumn(
                    state = listState,
                    // A lifted row is placed by a drag on it; a finger on the list would scroll it out from
                    // under the row. The list still scrolls by itself at its edges, to reach farther rows.
                    userScrollEnabled = !reorder.active,
                    modifier = Modifier
                        .fillMaxSize()
                        .then(pull.modifier)
                        // The list slides down to make room for the pill, so the indicator never sits
                        // on the first row; the pull lays it out, so a drag does not recompose the list.
                        .then(pull.followModifier)
                        // A pull is not reachable with a screen reader, so the same read is exposed as
                        // an action on the list (and in the overflow menu) with the same wording.
                        .semantics {
                            customActions = listOf(
                                CustomAccessibilityAction(refreshLabel) {
                                    refresh.start()
                                    true
                                },
                            )
                        },
                ) {
                    // A short drawer's header is the list's own first items, so it scrolls away with the list: the
                    // title row, the filters, the needs-you strip and the search field. Only the brand row (the
                    // gear and the harness) stays pinned above. Their keys are theirs alone, so the reorder code,
                    // which finds a held row by its key, never mistakes one for a session.
                    if (shortDrawer) {
                        item(key = "drawer-filters") { filterRow(false) }
                        val waiting = needsYouSession
                        if (waiting != null && query.isBlank()) {
                            item(key = "drawer-needs-you") {
                                NeedsYouStrip(
                                    waiting,
                                    open = needsYouOpen,
                                    onToggle = { needsYouOpen = !needsYouOpen },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                        item(key = "drawer-search") { Column(Modifier.padding(horizontal = 12.dp)) { searchField() } }
                    }

                    if (query.isNotBlank()) {
                        item(key = "search-header") {
                            Text(
                                stringResource(Res.string.common_search).uppercase(),
                                style = DsType.label12,
                                color = colors.labelTertiary,
                                modifier = Modifier.padding(vertical = DsSpacing.xsmall),
                            )
                        }
                        if (searchHits.items.isEmpty()) {
                            item(key = "search-empty") {
                                Text(
                                    stringResource(Res.string.chatlist_search_empty),
                                    style = DsType.std14,
                                    color = colors.labelTertiary,
                                    modifier = Modifier.padding(vertical = DsSpacing.small),
                                )
                            }
                        }
                        itemsIndexed(searchHits.items, key = { _, hit -> hit.session.sessionId }) { index, hit ->
                            SearchResultRow(hit, index, onOpen = { openSession(hit.session.sessionId) })
                        }
                        if (searchHits.hasMore) {
                            item(key = "search-more") {
                                Text(
                                    stringResource(Res.string.chatlist_search_refine),
                                    style = DsType.caption11,
                                    color = colors.labelCaption,
                                    modifier = Modifier.padding(vertical = DsSpacing.xsmall),
                                )
                            }
                        }
                        return@LazyColumn
                    }

                    if (filter == DrawerFilter.Archived) {
                        item(key = "archived-header") {
                            DateHeading(stringResource(Res.string.chatlist_archived), Modifier.padding(top = DsSpacing.xsmall))
                        }
                        if (archivedSessions.isEmpty()) {
                            item(key = "archived-empty") {
                                // Nothing archived is its own state, not "nothing matches": there is no
                                // query on this list for anything to have failed to match.
                                Text(
                                    stringResource(Res.string.chatlist_archived_none),
                                    style = DsType.std14,
                                    color = colors.labelTertiary,
                                    modifier = Modifier.padding(vertical = DsSpacing.small),
                                )
                            }
                        }
                        itemsIndexed(
                            archivedSorted,
                            key = { _, session -> session.sessionId },
                        ) { index, session ->
                            val rowBadge = resolveHostBadge(session.sessionId, hostBadges)
                            SessionRowItem(
                                session = session,
                                index = index,
                                isCurrent = session.sessionId == currentSessionId,
                                store = store,
                                scope = scope,
                                reorder = reorder,
                                archived = true,
                                onNotice = { toast.second(it) },
                                pinned = null,
                                workspaceLabel = workspaceTitleBySessionId[session.sessionId] ?: rowBadge?.displayLabel,
                                hostStatusState = rowBadge?.state,
                                childCount = 0,
                                childrenExpanded = false,
                                onToggleChildren = {},
                                onOpen = { openSession(session.sessionId) },
                            )
                        }
                        return@LazyColumn
                    }

                    fun passes(session: SessionRow): Boolean {
                        val hostMatch = selectedHostId == null ||
                            com.labteto.dshmobile.core.wire.PeerMeshIds.hostIdOf(session.sessionId) == selectedHostId
                        if (!hostMatch) return false
                        return when (filter) {
                            DrawerFilter.Running -> session.running
                            DrawerFilter.NeedsYou -> session.pendingInteraction != null
                            else -> true
                        }
                    }

                    // The order on screen: the blocks end to end (live, while a unit is held), or newest
                    // first when sorted by recency.
                    val renderRoots = if (sortByRecency) roots else flattenBlocks(liveBlocks)
                    val visibleRoots = renderRoots.filter(::passes)
                    val projectsDraggable = reorderEnabled && byProject && liveBlocks.count { !it.isOther } > 1

                    val compactWindows = liveBlocks.filter { usesCompactWorkspace(byProject, filter == DrawerFilter.All, it.isOther) }
                        .associate { block ->
                            block.key to compactWorkspaceWindow(
                                block.roots, workspaceExpansion.requested(hostKey, block.key), openPath, childrenByParent,
                                retainedAttention = workspaceExpansion.attention(hostKey, block.key),
                            )
                        }

                    /** A partial prefix must never supply hidden neighbours to a reorder operation. */
                    fun dragFor(block: SessionBlock, root: SessionRow): RowDrag? {
                        if (!canReorderWorkspace(reorderEnabled, compactWindows[block.key]) || sortByRecency || block.roots.size < 2) return null
                        val order = blockOrderByKey[block.key] ?: return null
                        val at = blockIndexByKey[block.key]?.get(root.sessionId) ?: return null
                        return RowDrag(
                            onPickUp = {
                                if (compactWindows[block.key] != null) {
                                    workspaceExpansion.retainForDrag(hostKey, block.key, block.roots.size)
                                }
                                reorder.start(root.sessionId, block.key, order)
                            },
                            canMoveUp = at > 0,
                            canMoveDown = at < order.lastIndex,
                            onStep = { step -> stepUnit(block.key, order, root.sessionId, step) },
                        )
                    }

                    /** One root and whatever is open under it. Returns the next running row index. */
                    fun LazyListScope.rootRows(root: SessionRow, block: SessionBlock?, firstIndex: Int): Int {
                        var index = firstIndex
                        subtree(root).forEach { (session, depth) ->
                            val rowIndex = index++
                            item(key = rowKey(session.sessionId), contentType = "session-row") {
                                val held = reorder.draggedId == session.sessionId
                                val otherRowBadge = if (block == null || block.isOther) resolveHostBadge(session.sessionId, hostBadges) else null
                                SessionRowItem(
                                    session = session,
                                    index = rowIndex,
                                    isCurrent = session.sessionId == currentSessionId || session.sessionId in openPath,
                                    store = store,
                                    scope = scope,
                                    // Only animate item placement while a row/project is actively being dragged so
                                    // neighbours glide out of its way. During workspace expand/collapse or filter
                                    // switches, placement springs race against newly-inserted/removed rows and cause
                                    // headers to slide directly over session text or leave blank voids.
                                    modifier = when {
                                        held -> Modifier
                                        reorder.active -> Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)
                                        else -> Modifier.animateItem(
                                            fadeInSpec = androidx.compose.animation.core.tween(140, easing = com.labteto.dshmobile.ui.theme.DsAnimations.inkStandard),
                                            placementSpec = null,
                                            fadeOutSpec = null,
                                        )
                                    },
                                    reorder = reorder,
                                    blockKey = block?.key,
                                    drag = if (depth == 0 && block != null) dragFor(block, root) else null,
                                    onNotice = { toast.second(it) },
                                    depth = depth,
                                    pinned = pinnedIdSet?.let { session.sessionId in it },
                                    workspaceLabel = otherRowBadge?.displayLabel,
                                    hostStatusState = otherRowBadge?.state,
                                    inProjectTree = byProject && block != null,
                                    unreadCompleted = session.sessionId in unreadCompletedIds,
                                    childCount = 0,
                                    childrenExpanded = false,
                                    onToggleChildren = {},
                                    onOpen = { openSession(session.sessionId) },
                                )
                            }
                        }
                        return index
                    }

                    // Pinned sessions are a shortcut, not a second copy: they stay in their own group, and
                    // since their place is the harness's pin list rather than an order of the reader's, they
                    // cannot be moved (no "Move session" in their menu, no Move up or Move down).
                    if (filter == DrawerFilter.All && pinnedRows.isNotEmpty()) {
                        item(key = "pinned-header") {
                            DateHeading(
                                stringResource(Res.string.chatlist_pinned),
                                Modifier.padding(top = DsSpacing.xsmall).reorderPresentation(reorder, null, null),
                            )
                        }
                        itemsIndexed(pinnedRows, key = { _, session -> "pinned-${session.sessionId}" }) { index, session ->
                            SessionRowItem(
                                session = session,
                                index = index,
                                isCurrent = session.sessionId == currentSessionId || session.sessionId in openPath,
                                store = store,
                                scope = scope,
                                reorder = reorder,
                                blockKey = null,
                                onNotice = { toast.second(it) },
                                pinned = true,
                                workspaceLabel = workspaceTitleBySessionId[session.sessionId],
                                hostStatusState = resolveHostBadge(session.sessionId, hostBadges)?.state,
                                unreadCompleted = session.sessionId in unreadCompletedIds,
                                childCount = 0,
                                childrenExpanded = false,
                                onToggleChildren = {},
                                onOpen = { openSession(session.sessionId) },
                            )
                        }
                    }

                    if (byProject) {
                        // Projects, in the harness's workspace order, each with its own sessions in the
                        // workspace's manual order under a header you can fold. The sessions that belong to
                        // no workspace are the last group.
                        var rowIndex = 0
                        workspaceGroups(
                            blocks = liveBlocks,
                            passes = ::passes,
                            otherName = otherName,
                            isCollapsed = ::isProjectCollapsed,
                            onCollapse = { blockKey, next ->
                                val prefKey = collapsePrefKey(blockKey)
                                collapsedNow[prefKey] = next
                                hostKey?.let { key ->
                                    scope.launch {
                                        prefs.setProjectCollapsed(key, prefKey, next)
                                        if (blockKey == OTHER_BLOCK_KEY && selectedHostId != null) {
                                            prefs.setProjectCollapsed(key, "open:$prefKey", !next)
                                        }
                                    }
                                }
                            },
                            reorder = reorder,
                            projectsDraggable = projectsDraggable,
                            onStep = ::stepUnit,
                            compactWindows = compactWindows,
                            onShowMore = { blockKey, shown -> workspaceExpansion.showMore(hostKey, blockKey, shown) },
                            onShowLess = { blockKey -> workspaceExpansion.collapse(hostKey, blockKey) },
                            hostBadges = hostBadges,
                            onNewSessionInWorkspace = { ws ->
                                scope.launch {
                                    store.createSession(workspaceId = ws.workspaceId)
                                    onClose()
                                }
                            },
                        ) { root, block -> rowIndex = rootRows(root, block, rowIndex) }
                    } else {
                        // Date headings only over the newest-first order, where each day is one run and is
                        // named once. Manual order is the reader's own: the rows are not in date order, and a
                        // heading that opened a group whenever the day changed went "Today", "Nov 26",
                        // "Today" down the list. There the rows carry their own age instead (see [dayGroups]).
                        val groups = dayGroups(SORT_UPDATED, visibleRoots.map { calendar.dayOf(it.updatedAt) })
                        val groupAt = groups.associateBy(DayGroup::firstRow)
                        val groupOrderByDay = groups.mapIndexed { idx, g -> g.day to idx }.toMap()
                        val groupCountByDay = visibleRoots.groupingBy { calendar.dayOf(it.updatedAt) }.eachCount()
                        // The Pinned group used to end at the next date heading; without one the rest of the
                        // list needs its own, or it would read as more pinned sessions.
                        if (needsRestHeading(filter == DrawerFilter.All && pinnedRows.isNotEmpty(), groups, visibleRoots.size)) {
                            item(key = "sessions-header", contentType = "day-heading") {
                                DateHeading(
                                    stringResource(Res.string.ink_chat_sessions),
                                    Modifier
                                        .padding(top = DsSpacing.small)
                                        .then(if (reorder.active) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null) else Modifier)
                                        .reorderPresentation(reorder, null, null),
                                )
                            }
                        }
                        val flatEntries = ArrayList<FlatDrawerEntry>(visibleRoots.size + groups.size)
                        var rowIndex = 0
                        visibleRoots.forEachIndexed { position, root ->
                            groupAt[position]?.let { group ->
                                flatEntries.add(
                                    FlatDrawerEntry.DayHeadingEntry(
                                        key = "day-${group.day}",
                                        group = group,
                                    ),
                                )
                            }
                            val block = if (sortByRecency) null else blockOf[root.sessionId]
                            for ((session, depth) in subtree(root)) {
                                flatEntries.add(
                                    FlatDrawerEntry.SessionItemEntry(
                                        key = rowKey(session.sessionId),
                                        session = session,
                                        depth = depth,
                                        rowIndex = rowIndex++,
                                        root = root,
                                        block = block,
                                    ),
                                )
                            }
                        }
                        items(
                            items = flatEntries,
                            key = { it.key },
                            contentType = { entry ->
                                if (entry is FlatDrawerEntry.DayHeadingEntry) "day-heading" else "session-row"
                            },
                        ) { entry ->
                            when (entry) {
                                is FlatDrawerEntry.DayHeadingEntry -> {
                                    val gIdx = groupOrderByDay[entry.group.day] ?: 0
                                    DateHeading(
                                        text = calendar.label(entry.group.day),
                                        count = groupCountByDay[entry.group.day],
                                        showTopDivider = gIdx > 0,
                                        modifier = Modifier
                                            .then(if (reorder.active) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null) else Modifier)
                                            .reorderPresentation(reorder, null, null),
                                    )
                                }
                                is FlatDrawerEntry.SessionItemEntry -> {
                                    val session = entry.session
                                    val held = reorder.draggedId == session.sessionId
                                    SessionRowItem(
                                        session = session,
                                        index = entry.rowIndex,
                                        isCurrent = session.sessionId == currentSessionId || session.sessionId in openPath,
                                        store = store,
                                        scope = scope,
                                        modifier = if (!held && reorder.active) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null) else Modifier,
                                        reorder = reorder,
                                        blockKey = entry.block?.key,
                                        drag = if (entry.depth == 0 && entry.block != null) dragFor(entry.block, entry.root) else null,
                                        onNotice = { toast.second(it) },
                                        depth = entry.depth,
                                        pinned = pinnedIdSet?.let { session.sessionId in it },
                                        workspaceLabel = workspaceTitleBySessionId[session.sessionId],
                                        hostStatusState = resolveHostBadge(session.sessionId, hostBadges)?.state,
                                        unreadCompleted = session.sessionId in unreadCompletedIds,
                                        childCount = 0,
                                        childrenExpanded = false,
                                        onToggleChildren = {},
                                        onOpen = { openSession(session.sessionId) },
                                    )
                                }
                            }
                        }
                    }

                    if (visibleRoots.isEmpty() && (filter != DrawerFilter.All || pinnedRows.isEmpty())) {
                        item(key = "empty") {
                            Text(
                                stringResource(if (filter == DrawerFilter.All) Res.string.chatlist_empty else Res.string.chatlist_search_empty),
                                style = DsType.std14,
                                color = colors.labelTertiary,
                                modifier = Modifier.padding(vertical = DsSpacing.large),
                            )
                        }
                    }
                }

                // A short drawer's filter row scrolls away, and the pill that says where a held row may go (and
                // how to put it down) lives in it. So it floats over the top of the list instead.
                if (shortDrawer) {
                    // On the side of the list that the held row is not on, so it never covers the row it is about.
                    val heldInUpperHalf by remember(reorder, listState) {
                        derivedStateOf {
                            val id = reorder.draggedId
                            val layout = listState.layoutInfo
                            val item = id?.let { held -> layout.visibleItemsInfo.firstOrNull { it.key == reorder.itemKeyOf(reorder.groupKey, held) } }
                            item != null && item.offset + item.size / 2 < (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                        }
                    }
                    ReorderHint(
                        visible = reorder.active,
                        text = shortHintShown,
                        pressing = reorder.atBoundary,
                        modifier = Modifier
                            .align(if (heldInUpperHalf) Alignment.BottomCenter else Alignment.TopCenter)
                            .padding(vertical = 6.dp),
                        onDone = reorder::onGestureEnd,
                    )
                }

                // The pull indicator paints over the list's top edge; the toast still wins the top
                // centre, which is why a failed read waits for the pill to leave before it speaks.
                PullToRefreshIndicator(
                    pull = pull,
                    phase = refreshPhase,
                    modifier = Modifier.align(Alignment.TopCenter),
                )

                // A drop the harness refused, or an approval it did not take: said here, where the
                // person is looking, rather than on a chat banner behind the drawer.
                DsToastHost(toast, modifier = Modifier.align(Alignment.TopCenter), belowStatusBar = false)
            }

            // ---- Start a task + 1-tap QR Scan dock ------------------------------------------------
            val dockHostLabel = (selectedHostId?.let { hostBadges[it] }
                ?: activeHostId?.let { hostBadges[it] }
                ?: orderedHosts.firstOrNull())?.displayLabel
                ?: hostName
            StartTaskBar(
                hostName = dockHostLabel,
                onClick = { hapticsTap(); dialogs.newSession = true },
                compact = shortDrawer,
                onQrScan = onOpenQrScan,
            )
        }
        }


        // ---- The opened needs-you card of a short drawer: the whole drawer, with the column kept under it
        val expandedSession = needsYouSession
        if (needsYouExpanded && expandedSession != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(colors.sidebar)
                    .safeDrawingPadding()
                    .padding(horizontal = DsSpacing.comfortable, vertical = DsSpacing.small),
            ) {
                Box(Modifier.align(Alignment.TopCenter)) { needsYouCard(expandedSession, true) }
                // The column's own host is not drawn while the column is hidden, and a refused approval must still say so.
                DsToastHost(toast, modifier = Modifier.align(Alignment.TopCenter), belowStatusBar = false)
            }
        }
    }
    if (dialogs.newSession) {
        NewSessionDialog(
            workspaces = workspaces,
            homeCwd = hostInfo?.home,
            hostBadges = hostBadges,
            activeHostId = activeHostId,
            peerHomes = peerHomes,
            extraRows = projects?.newSessionRows,
            onPick = { workspaceId, targetHostId ->
                dialogs.newSession = false
                scope.launch {
                    store.createSession(workspaceId = workspaceId, targetHostId = targetHostId)
                    onClose()
                }
            },
            onDismiss = { dialogs.newSession = false },
        )
    }

    if (dialogs.newWorkspace) {
        NewWorkspaceDialog(
            hostBadges = hostBadges,
            activeHostId = activeHostId,
            onDismiss = { dialogs.newWorkspace = false },
            onCreate = { path, targetHostId ->
                scope.launch {
                    store.createWorkspace(path, targetHostId = targetHostId)
                    dialogs.newWorkspace = false
                }
            },
        )
    }

    if (dialogs.workspaces) {
        WorkspacesDialog(
            workspaces = workspaces,
            store = store,
            scope = scope,
            hostBadges = hostBadges,
            extras = projects?.workspaceExtras,
            onDismiss = { dialogs.workspaces = false },
        )
    }
}

/** The lazy-list key of a session row. Also what [ReorderState] looks a lifted session up by. */
internal fun rowKey(sessionId: String) = "row-$sessionId"

/** The lazy-list key of a project header. */
internal fun projectKey(blockKey: String) = "project-$blockKey"

/**
 * Group subagent sessions under the visible session that spawned them.
 *
 * Keyed by immediate parent, so a subagent that spawned its own subagents nests as deeply as the
 * run actually went. Free function so the rules that are easy to get wrong — forks staying at the
 * top level, orphans re-attaching, cycles not hanging — can be tested without a device.
 */
internal fun indexSubagents(
    listable: List<SessionRow>,
    sessionsById: Map<String, SessionRow>,
): Map<String, List<SessionRow>> {
    val listableIds = listable.mapTo(HashSet()) { it.sessionId }

    /**
     * The nearest ancestor that is actually on screen.
     *
     * Usually the immediate parent. The walk exists for the case that used to lose rows entirely:
     * archiving a session, or the harness reusing a blank one, removes it from the list while its
     * subagents remain — those attach to the next ancestor up rather than vanishing with it. The
     * visited set guards against a lineage cycle, which would otherwise hang the drawer.
     */
    fun attachPoint(child: SessionRow): String? {
        val visited = hashSetOf(child.sessionId)
        var cursor = child.parentSessionId
        while (cursor != null && visited.add(cursor)) {
            if (cursor in listableIds) return cursor
            cursor = sessionsById[cursor]?.parentSessionId
        }
        return null
    }

    return listable
        .filter { it.origin == "subagent" }
        .mapNotNull { child -> attachPoint(child)?.let { it to child } }
        .groupBy({ it.first }, { it.second })
}

/** Display title: an explicit title, else the working directory's folder, else the id. */
fun displaySessionTitle(session: SessionRow): String =
    sessionTitle(session).let { if (session.title.isNullOrBlank()) technicalDisplay(it) else it }

/**
 * The slice of a workspace's sessions to draw while it is in preview mode.
 *
 * Kept for the unit tests that pin its ordering rules; the day-grouped drawer draws the whole list.
 * Order is preserved exactly as passed in — this function sorts nothing.
 */
internal fun visibleWorkspaceRoots(
    roots: List<SessionRow>,
    limit: Int,
    openPath: Set<String>,
): List<SessionRow> {
    if (limit <= 0 || roots.size <= limit) return roots
    val keep = roots.indices.take(limit).toMutableSet()
    roots.forEachIndexed { index, row -> if (row.sessionId in openPath) keep += index }
    return roots.filterIndexed { index, _ -> index in keep }
}

fun sessionTitle(session: SessionRow): String {
    val title = session.title?.takeIf { it.isNotBlank() }
    val folder = session.cwd?.takeIf { it.isNotBlank() }?.let { basename(it) }?.takeIf { it.isNotBlank() }
    return title ?: folder ?: session.sessionId
}

private sealed interface FlatDrawerEntry {
    val key: String

    data class DayHeadingEntry(
        override val key: String,
        val group: DayGroup,
    ) : FlatDrawerEntry

    data class SessionItemEntry(
        override val key: String,
        val session: SessionRow,
        val depth: Int,
        val rowIndex: Int,
        val root: SessionRow,
        val block: SessionBlock?,
    ) : FlatDrawerEntry
}
