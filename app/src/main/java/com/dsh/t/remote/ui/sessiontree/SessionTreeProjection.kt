package com.dsh.t.remote.ui.sessiontree

import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceList
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import java.time.Instant

/** The ordering used for projects and their child sessions. */
enum class SessionTreeSort {
    RECENT,
    MANUAL,
}

/**
 * Pure input options for [projectSessionTree].
 *
 * `manualProjectOrder` and `manualSessionOrder` accept either a stable project key or the raw
 * workspace id. Accepting both keeps the projection independent of how the UI persists ordering.
 */
data class SessionTreeOptions(
    val includeArchived: Boolean = false,
    val expandedProjectKey: String? = null,
    /** Key of the project whose child-session list has explicitly revealed all rows. */
    val expandedSessionProjectKey: String? = null,
    val sessionLimit: Int = DEFAULT_SESSION_LIMIT,
    val sort: SessionTreeSort = SessionTreeSort.RECENT,
    val manualProjectOrder: List<String> = emptyList(),
    val manualSessionOrder: Map<String, List<String>> = emptyMap(),
) {
    init {
        require(sessionLimit > 0) { "sessionLimit must be positive" }
    }

    companion object {
        const val DEFAULT_SESSION_LIMIT = 5
    }
}

/** A projected session row. [source] is null only for an offline workspace reference. */
data class SessionTreeSession(
    val ref: DshSessionRef,
    val title: String,
    val updatedAt: Long,
    val running: Boolean,
    val blank: Boolean,
    val archived: Boolean,
    val cwd: String?,
    val parentSessionId: String?,
    val source: DshSessionSummary? = null,
)

/** A project folder row and its (possibly truncated) child session rows. */
data class SessionTreeProject(
    val key: String,
    val ref: DshWorkspaceRef?,
    val title: String,
    val path: String?,
    /** All non-filtered sessions. Use [visibleSessions] for the default five-row UI. */
    val sessions: List<SessionTreeSession>,
    val isExpanded: Boolean,
    val sessionLimit: Int,
    /** Folder expansion and "show all sessions" are deliberately separate UI states. */
    val showAllSessions: Boolean = false,
    /** Latest known workspace/session update, in epoch milliseconds. */
    val updatedAt: Long = 0L,
) {
    val isUnassigned: Boolean
        get() = ref == null

    val visibleSessions: List<SessionTreeSession>
        get() = sessionsFor(showAll = showAllSessions)

    val hiddenSessionCount: Int
        get() = (sessions.size - visibleSessions.size).coerceAtLeast(0)

    /** Returns the rows to render without mutating expansion state. */
    fun sessionsFor(showAll: Boolean): List<SessionTreeSession> = if (showAll) sessions else sessions.take(sessionLimit)
}

/** The complete projection for one selected host. */
data class SessionTreeProjection(
    val hostId: HostId,
    val projects: List<SessionTreeProject>,
    val expandedProjectKey: String?,
    val archivedSessionCount: Int,
)

/** A stable key for a workspace folder, including the host scope. */
val DshWorkspaceRef.projectKey: String
    get() = workspaceProjectKey(hostId, workspaceId)

/** The key used for the virtual unassigned project. */
fun unassignedProjectKey(hostId: HostId): String = "unassigned:${hostId.value}"

/** Build the project/session tree for [hostId], never leaking another host into the result. */
fun projectSessionTree(
    hostId: HostId,
    workspaces: List<DshWorkspace>,
    sessions: List<DshSessionSummary>,
    archivedSessionIds: Collection<String> = emptySet(),
    options: SessionTreeOptions = SessionTreeOptions(),
): SessionTreeProjection {
    val hostWorkspaces = workspaces
        .asSequence()
        .filter { it.ref.hostId == hostId }
        .distinctBy { it.ref.workspaceId }
        .toList()
    val scopedSessions = sessions
        .asSequence()
        .filter { it.ref.hostId == hostId }
        .groupBy { it.ref.sessionId }
        .mapValues { (_, values) -> values.maxWithOrNull(sessionRecencyComparator)!! }
    // Subagents are reached through their parent conversation. Matching the desktop tree's
    // durable origin rule keeps them out of both workspace rows and the virtual unassigned
    // project without hiding ordinary forks, which may also carry a parentSessionId.
    val subagentSessionIds = scopedSessions
        .filterValues { it.origin == "subagent" }
        .keys
    val hostSessions = scopedSessions.filterKeys { it !in subagentSessionIds }
    val claimed = linkedSetOf<String>()

    val workspaceProjects = hostWorkspaces.map { workspace ->
        val workspaceSessions = workspace.sessionRefs
            .asSequence()
            .filter { it.hostId == hostId }
            .filter { it.sessionId !in subagentSessionIds }
            .distinctBy { it.sessionId }
            .mapNotNull { ref ->
                claimed += ref.sessionId
                projectSession(ref, hostSessions[ref.sessionId], archivedSessionIds.contains(ref.sessionId))
            }
            .filter { options.includeArchived || !it.archived }
            .toList()

        SessionTreeProject(
            key = workspace.ref.projectKey,
            ref = workspace.ref,
            title = workspaceTitle(workspace),
            path = workspace.path.takeIf { it.isNotBlank() },
            sessions = sortSessions(workspace.ref.projectKey, workspace.ref.workspaceId, workspaceSessions, options),
            isExpanded = options.expandedProjectKey == workspace.ref.projectKey,
            sessionLimit = options.sessionLimit,
            showAllSessions = options.expandedSessionProjectKey == workspace.ref.projectKey,
            updatedAt = maxOf(
                parseTimestamp(workspace.updatedAt),
                workspaceSessions.maxOfOrNull { it.updatedAt } ?: 0L,
            ),
        )
    }

    val unassignedSessions = hostSessions
        .asSequence()
        .filter { (id, _) -> id !in claimed }
        .map { (id, summary) -> projectSession(summary.ref, summary, archivedSessionIds.contains(id)) }
        .filter { options.includeArchived || !it.archived }
        .toList()
    val allProjects = buildList {
        addAll(workspaceProjects)
        if (unassignedSessions.isNotEmpty()) {
            add(
                SessionTreeProject(
                    key = unassignedProjectKey(hostId),
                    ref = null,
                    title = "未分组",
                    path = null,
                    sessions = sortSessions(
                        unassignedProjectKey(hostId),
                        UNASSIGNED_PROJECT_ID,
                        unassignedSessions,
                        options,
                    ),
                    isExpanded = options.expandedProjectKey == unassignedProjectKey(hostId),
                    sessionLimit = options.sessionLimit,
                    showAllSessions = options.expandedSessionProjectKey == unassignedProjectKey(hostId),
                    updatedAt = unassignedSessions.maxOfOrNull { it.updatedAt } ?: 0L,
                ),
            )
        }
    }

    return SessionTreeProjection(
        hostId = hostId,
        projects = sortProjects(allProjects, options),
        expandedProjectKey = options.expandedProjectKey?.takeIf { key -> allProjects.any { it.key == key } },
        archivedSessionCount = archivedSessionIds.toSet().count { it in hostSessions },
    )
}

/** Convenience overload for the exact [DshWorkspaceList] returned by the DSH API. */
fun projectSessionTree(
    hostId: HostId,
    workspaceList: DshWorkspaceList,
    sessions: List<DshSessionSummary>,
    options: SessionTreeOptions = SessionTreeOptions(),
): SessionTreeProjection = projectSessionTree(
    hostId = hostId,
    workspaces = workspaceList.items,
    sessions = sessions,
    archivedSessionIds = workspaceList.archivedSessionIds,
    options = options,
)

/** The title shown in a session row; opaque ids are deliberately never used as a title fallback. */
fun sessionTreeTitle(
    session: DshSessionSummary,
    blankLabel: String = "新会话",
    unnamedLabel: String = "未命名会话",
): String {
    if (session.blank) return blankLabel
    val jsonTitle = extractSessionTitle(session.rawJson)
    return jsonTitle
        ?: session.cwd
            ?.trimEnd('/', '\\')
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
        ?: unnamedLabel
}

/**
 * Select an unused blank session for a project. The returned reference is always scoped to
 * [hostId]; a same-named session on another host can never be reused.
 */
fun findReusableBlankSession(
    hostId: HostId,
    workspace: DshWorkspace,
    sessions: List<DshSessionSummary>,
    archivedSessionIds: Collection<String> = emptySet(),
): DshSessionRef? {
    if (workspace.ref.hostId != hostId) return null
    val byRef = sessions
        .asSequence()
        .filter { it.ref.hostId == hostId }
        .associateBy { it.ref }
    return workspace.sessionRefs
        .asSequence()
        .filter { it.hostId == hostId && it.sessionId !in archivedSessionIds }
        .mapNotNull { byRef[it] }
        .filter { it.blank && !it.running }
        .maxWithOrNull(sessionRecencyComparator)
        ?.ref
}

/**
 * Returns redundant unused blank sessions that can be archived safely. Exactly one blank is kept
 * per workspace. The currently visible blank wins; otherwise the newest blank is retained.
 */
fun redundantBlankSessions(
    hostId: HostId,
    workspace: DshWorkspace,
    sessions: List<DshSessionSummary>,
    archivedSessionIds: Collection<String> = emptySet(),
    preferred: DshSessionRef? = null,
): List<DshSessionRef> {
    if (workspace.ref.hostId != hostId) return emptyList()
    val workspaceRefs = workspace.sessionRefs
        .asSequence()
        .filter { it.hostId == hostId && it.sessionId !in archivedSessionIds }
        .toSet()
    val blanks = sessions
        .asSequence()
        .filter { it.ref in workspaceRefs && it.blank && !it.running }
        .sortedWith(sessionRecencyComparator.reversed())
        .toList()
    if (blanks.size <= 1) return emptyList()
    val keep = blanks.firstOrNull { it.ref == preferred } ?: blanks.first()
    return blanks.asSequence().filterNot { it.ref == keep.ref }.map { it.ref }.toList()
}

/** Single-expand state transition suitable for a Compose click handler. */
fun toggleExpandedProject(currentProjectKey: String?, clickedProjectKey: String): String? = if (currentProjectKey == clickedProjectKey) null else clickedProjectKey

private const val UNASSIGNED_PROJECT_ID = "__unassigned__"

private fun workspaceProjectKey(hostId: HostId, workspaceId: String): String = "workspace:${hostId.value}:$workspaceId"

private fun projectSession(
    ref: DshSessionRef,
    summary: DshSessionSummary?,
    archived: Boolean,
): SessionTreeSession = if (summary == null) {
    SessionTreeSession(
        ref = ref,
        title = "新会话",
        updatedAt = 0L,
        running = false,
        blank = true,
        archived = archived,
        cwd = null,
        parentSessionId = null,
    )
} else {
    SessionTreeSession(
        ref = summary.ref,
        title = sessionTreeTitle(summary),
        updatedAt = summary.updatedAt,
        running = summary.running,
        blank = summary.blank,
        archived = archived,
        cwd = summary.cwd,
        parentSessionId = summary.parentSessionId,
        source = summary,
    )
}

private fun sortProjects(
    projects: List<SessionTreeProject>,
    options: SessionTreeOptions,
): List<SessionTreeProject> {
    val recent = compareByDescending<SessionTreeProject> { project ->
        project.updatedAt
    }.thenBy { it.title.lowercase() }
        .thenBy { it.key }
    if (options.sort == SessionTreeSort.RECENT) return projects.sortedWith(recent)

    return projects.sortedWith(
        compareBy<SessionTreeProject> { project ->
            manualRank(options.manualProjectOrder, project.key, project.ref?.workspaceId ?: UNASSIGNED_PROJECT_ID)
        }.then(recent),
    )
}

private fun sortSessions(
    projectKey: String,
    workspaceId: String,
    sessions: List<SessionTreeSession>,
    options: SessionTreeOptions,
): List<SessionTreeSession> {
    val recent = compareByDescending<SessionTreeSession> { it.updatedAt }
        .thenBy { it.title.lowercase() }
        .thenBy { it.ref.sessionId }
    if (options.sort == SessionTreeSort.RECENT) return sessions.sortedWith(recent)

    val order = options.manualSessionOrder[projectKey]
        ?: options.manualSessionOrder[workspaceId]
        ?: options.manualSessionOrder[UNASSIGNED_PROJECT_ID]
        ?: emptyList()
    return sessions.sortedWith(
        compareBy<SessionTreeSession> { session -> manualRank(order, session.ref.sessionId, session.ref.sessionId) }
            .then(recent),
    )
}

private fun manualRank(order: List<String>, stableKey: String, rawKey: String): Int {
    val index = order.indexOf(stableKey)
    return if (index >= 0) index else order.indexOf(rawKey).takeIf { it >= 0 } ?: Int.MAX_VALUE
}

private fun workspaceTitle(workspace: DshWorkspace): String = workspace.title.trim().takeIf { it.isNotBlank() }
    ?: workspace.path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\')
        .takeIf { it.isNotBlank() }
    ?: "项目"

private fun parseTimestamp(value: String): Long = value.toLongOrNull()
    ?: runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)

private val sessionRecencyComparator = compareBy<DshSessionSummary> { it.updatedAt }
    .thenBy { it.ref.sessionId }

private fun extractSessionTitle(rawJson: String): String? {
    // Keep this projection free of an Android JSON dependency. The server title is a JSON string;
    // this small scanner handles escaped quotes, backslashes and unicode without exposing any
    // other raw event payload to the UI.
    val scopedTitle = rawJson
        .indexOf("\"session.title\"")
        .takeIf { it >= 0 }
        ?.let { marker -> extractJsonString(rawJson.substring(marker), "title") }
    return (scopedTitle ?: extractJsonString(rawJson, "title"))
        ?.trim()
        ?.takeIf { it.isNotBlank() }
}

private fun extractJsonString(json: String, key: String): String? {
    val token = "\"$key\""
    var searchFrom = 0
    while (searchFrom < json.length) {
        val keyStart = json.indexOf(token, searchFrom)
        if (keyStart < 0) return null
        val colon = json.indexOf(':', keyStart + token.length)
        if (colon < 0) return null
        var valueStart = colon + 1
        while (valueStart < json.length && json[valueStart].isWhitespace()) valueStart++
        if (valueStart < json.length && json[valueStart] == '"') {
            return parseJsonString(json, valueStart + 1)
        }
        searchFrom = keyStart + token.length
    }
    return null
}

private fun parseJsonString(json: String, contentStart: Int): String? {
    val result = StringBuilder()
    var index = contentStart
    while (index < json.length) {
        when (val character = json[index++]) {
            '"' -> return result.toString()

            '\\' -> {
                if (index >= json.length) return null
                when (val escaped = json[index++]) {
                    '"', '\\', '/' -> result.append(escaped)

                    'b' -> result.append('\b')

                    'f' -> result.append('\u000C')

                    'n' -> result.append('\n')

                    'r' -> result.append('\r')

                    't' -> result.append('\t')

                    'u' -> {
                        if (index + 4 > json.length) return null
                        val code = json.substring(index, index + 4).toIntOrNull(16) ?: return null
                        result.append(code.toChar())
                        index += 4
                    }

                    else -> result.append(escaped)
                }
            }

            else -> result.append(character)
        }
    }
    return null
}
