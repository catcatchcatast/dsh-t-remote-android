package com.dsh.t.remote.ui.sessiontree

import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshSessionSummary
import com.dsh.t.remote.model.DshWorkspace
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTreeProjectionTest {
    private val local = HostId("local")
    private val remote = HostId("remote")

    @Test
    fun projectionScopesAllResourcesToSelectedHostAndKeepsCompoundIdentity() {
        val localWorkspace = workspace(local, "project", "/work/project", "same-id")
        val remoteWorkspace = workspace(remote, "project", "/srv/project", "same-id")
        val projection = projectSessionTree(
            hostId = local,
            workspaces = listOf(localWorkspace, remoteWorkspace),
            sessions = listOf(
                session(local, "same-id", updatedAt = 20, title = "Local title"),
                session(remote, "same-id", updatedAt = 30, title = "Remote title"),
            ),
        )

        assertEquals(1, projection.projects.size)
        assertEquals(local, projection.hostId)
        assertEquals(localWorkspace.ref, projection.projects.single().ref)
        assertEquals(DshSessionRef(local, "same-id"), projection.projects.single().sessions.single().ref)
        assertFalse(projection.projects.single().sessions.single().title.contains("Remote"))
    }

    @Test
    fun projectionGroupsUnassignedSessionsAndFiltersArchivedByDefault() {
        val workspace = workspace(local, "project", "/work/project", "in-project")
        val projection = projectSessionTree(
            hostId = local,
            workspaces = listOf(workspace),
            sessions = listOf(
                session(local, "in-project", updatedAt = 1, title = "In project"),
                session(local, "unassigned", updatedAt = 2, title = "Unassigned"),
                session(local, "archived", updatedAt = 3, title = "Archived"),
            ),
            archivedSessionIds = setOf("archived"),
        )

        assertEquals(2, projection.projects.size)
        assertEquals(1, projection.projects.first { !it.isUnassigned }.sessions.size)
        val unassigned = projection.projects.single { it.isUnassigned }
        assertEquals("Unassigned", unassigned.sessions.single().title)
        assertTrue(projection.archivedSessionCount == 1)

        val withArchived = projectSessionTree(
            hostId = local,
            workspaces = listOf(workspace),
            sessions = listOf(
                session(local, "in-project", updatedAt = 1, title = "In project"),
                session(local, "unassigned", updatedAt = 2, title = "Unassigned"),
                session(local, "archived", updatedAt = 3, title = "Archived"),
            ),
            archivedSessionIds = setOf("archived"),
            options = SessionTreeOptions(includeArchived = true),
        )
        assertEquals(1, withArchived.projects.single { !it.isUnassigned }.sessions.size)
        assertEquals(2, withArchived.projects.single { it.isUnassigned }.sessions.size)
        assertTrue(withArchived.projects.single { it.isUnassigned }.sessions.single { it.ref.sessionId == "archived" }.archived)
    }

    @Test
    fun subagentSessionsAreExcludedWhileOrdinaryForksRemainVisible() {
        // A stale workspace reference must not resurrect a filtered subagent as a blank row.
        val workspace = workspace(local, "project", "/work/project", "parent", "child-agent")
        val projection = projectSessionTree(
            hostId = local,
            workspaces = listOf(workspace),
            sessions = listOf(
                session(local, "parent", updatedAt = 1, title = "Parent"),
                session(
                    local,
                    "child-agent",
                    updatedAt = 2,
                    title = "Child agent",
                    parentSessionId = "parent",
                    origin = "subagent",
                ),
                session(
                    local,
                    "ordinary-fork",
                    updatedAt = 3,
                    title = "Ordinary fork",
                    parentSessionId = "parent",
                ),
            ),
        )

        assertEquals(listOf("Parent"), projection.projects.single { !it.isUnassigned }.sessions.map { it.title })
        assertEquals(listOf("Ordinary fork"), projection.projects.single { it.isUnassigned }.sessions.map { it.title })
    }

    @Test
    fun titleUsesRealProjectionTitleAndBlankSessionFallbackWithoutSessionId() {
        val titled = session(
            local,
            "opaque-session-id",
            updatedAt = 1,
            rawJson = """{"projections":{"values":{"session.title":{"title":"真实标题"}}}}""",
        )
        val blank = session(local, "blank-id", updatedAt = 2, blank = true)
        val cwdFallback = session(local, "another-opaque-id", updatedAt = 3, cwd = "/work/fallback")

        assertEquals("真实标题", sessionTreeTitle(titled))
        assertEquals("新会话", sessionTreeTitle(blank))
        assertEquals("fallback", sessionTreeTitle(cwdFallback))
        assertFalse(sessionTreeTitle(cwdFallback).contains("another-opaque-id"))
    }

    @Test
    fun expandedProjectShowsFiveSessionsAndReportsRemainingCount() {
        val refs = (1..6).map { "s$it" }
        val workspace = workspace(local, "project", "/work/project", *refs.toTypedArray())
        val sessions = refs.mapIndexed { index, id -> session(local, id, updatedAt = index.toLong()) }
        val collapsed = projectSessionTree(
            hostId = local,
            workspaces = listOf(workspace),
            sessions = sessions,
            options = SessionTreeOptions(expandedProjectKey = workspace.ref.projectKey),
        ).projects.single()

        assertTrue(collapsed.isExpanded)
        assertEquals(5, collapsed.visibleSessions.size)
        assertEquals(1, collapsed.hiddenSessionCount)
        assertEquals(6, collapsed.sessionsFor(showAll = true).size)
        assertEquals(5, collapsed.sessionsFor(showAll = false).size)

        val revealed = projectSessionTree(
            hostId = local,
            workspaces = listOf(workspace),
            sessions = sessions,
            options = SessionTreeOptions(
                expandedProjectKey = workspace.ref.projectKey,
                expandedSessionProjectKey = workspace.ref.projectKey,
            ),
        ).projects.single()
        assertTrue(revealed.isExpanded)
        assertTrue(revealed.showAllSessions)
        assertEquals(6, revealed.visibleSessions.size)
    }

    @Test
    fun onlyOneProjectCanBeExpandedAndManualOrderingWins() {
        val first = workspace(local, "first", "/work/first", "first-session")
        val second = workspace(local, "second", "/work/second", "second-session")
        val projection = projectSessionTree(
            hostId = local,
            workspaces = listOf(first, second),
            sessions = listOf(
                session(local, "first-session", updatedAt = 20),
                session(local, "second-session", updatedAt = 10),
            ),
            options = SessionTreeOptions(
                sort = SessionTreeSort.MANUAL,
                manualProjectOrder = listOf(second.ref.workspaceId, first.ref.workspaceId),
                expandedProjectKey = second.ref.projectKey,
            ),
        )

        assertEquals(listOf("second", "first"), projection.projects.map { it.title })
        assertFalse(projection.projects[1].isExpanded)
        assertTrue(projection.projects[0].isExpanded)
        assertEquals(second.ref.projectKey, toggleExpandedProject(first.ref.projectKey, second.ref.projectKey))
        assertNull(toggleExpandedProject(second.ref.projectKey, second.ref.projectKey))
    }

    @Test
    fun reusableBlankSessionMustBelongToSameHostAndNotBeArchivedOrRunning() {
        val workspace = workspace(local, "project", "/work/project", "other-host", "running", "archived", "usable")
        val sessions = listOf(
            session(remote, "other-host", updatedAt = 100, blank = true),
            session(local, "running", updatedAt = 200, blank = true, running = true),
            session(local, "archived", updatedAt = 300, blank = true),
            session(local, "usable", updatedAt = 10, blank = true),
        )

        assertEquals(
            DshSessionRef(local, "usable"),
            findReusableBlankSession(local, workspace, sessions, archivedSessionIds = setOf("archived")),
        )
        assertNull(findReusableBlankSession(remote, workspace, sessions))
    }

    @Test
    fun redundantBlankSessionsKeepExactlyOneNewestUnusedBlank() {
        val workspace = workspace(local, "project", "/work/project", "old", "new", "running", "archived")
        val sessions = listOf(
            session(local, "old", updatedAt = 10, blank = true),
            session(local, "new", updatedAt = 20, blank = true),
            session(local, "running", updatedAt = 30, blank = true, running = true),
            session(local, "archived", updatedAt = 40, blank = true),
            session(remote, "old", updatedAt = 50, blank = true),
        )

        assertEquals(
            listOf(DshSessionRef(local, "old")),
            redundantBlankSessions(local, workspace, sessions, archivedSessionIds = setOf("archived")),
        )
    }

    @Test
    fun redundantBlankSessionsPreserveTheBlankCurrentlyOpenByTheUser() {
        val workspace = workspace(local, "project", "/work/project", "old", "new")
        val sessions = listOf(
            session(local, "old", updatedAt = 10, blank = true),
            session(local, "new", updatedAt = 20, blank = true),
        )

        assertEquals(
            listOf(DshSessionRef(local, "new")),
            redundantBlankSessions(
                local,
                workspace,
                sessions,
                preferred = DshSessionRef(local, "old"),
            ),
        )
    }

    private fun workspace(hostId: HostId, title: String, path: String, vararg sessionIds: String) = DshWorkspace(
        ref = DshWorkspaceRef(hostId, title),
        path = path,
        title = title,
        sessionRefs = sessionIds.map { DshSessionRef(hostId, it) },
        createdAt = "2026-01-01T00:00:00Z",
        updatedAt = "2026-01-01T00:00:00Z",
        rawJson = "{}",
    )

    private fun session(
        hostId: HostId,
        id: String,
        updatedAt: Long,
        title: String? = null,
        blank: Boolean = false,
        running: Boolean = false,
        cwd: String? = null,
        parentSessionId: String? = null,
        origin: String? = null,
        rawJson: String = title?.let { """{"title":"$it"}""" } ?: "{}",
    ) = DshSessionSummary(
        ref = DshSessionRef(hostId, id),
        updatedAt = updatedAt,
        running = running,
        blank = blank,
        parentSessionId = parentSessionId,
        origin = origin,
        cwd = cwd,
        agentPreset = null,
        rawJson = rawJson,
    )
}
