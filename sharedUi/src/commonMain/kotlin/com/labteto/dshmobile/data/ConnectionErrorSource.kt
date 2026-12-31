package com.labteto.dshmobile.data

import com.labteto.dshmobile.core.wire.PeerMeshIds

private val WINDOWS_DRIVE_PATH_RE = Regex("^[A-Za-z]:(/.*)?$")

private fun pathLeafName(path: String): String {
    val trimmed = path.trim().trimEnd('/', '\\')
    if (trimmed.isEmpty()) return ""
    val idx = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return if (idx >= 0) trimmed.substring(idx + 1).trim() else trimmed
}

private fun normalizePathKey(path: String): String {
    val normalized = path.trim().replace('\\', '/').trimEnd('/')
    return if (WINDOWS_DRIVE_PATH_RE.matches(normalized)) normalized.lowercase() else normalized
}

internal fun formatConnectionErrorSource(
    sessionId: String?,
    workspaceId: String?,
    workspacePath: String?,
    sessionRows: Map<String, SessionRow>,
    workspaceRows: Map<String, WorkspaceRow>,
    workspaceOrder: List<String>,
): String? {
    val orderedWorkspaces = buildList {
        val seen = HashSet<String>()
        for (id in workspaceOrder) {
            val ws = workspaceRows[id] ?: continue
            if (seen.add(ws.workspaceId)) add(ws)
        }
        for (ws in workspaceRows.values) {
            if (seen.add(ws.workspaceId)) add(ws)
        }
    }

    val cleanSessionId = sessionId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanSessionId != null) {
        val row = sessionRows[cleanSessionId] ?: sessionRows.values.singleOrNull {
            PeerMeshIds.decode(it.sessionId)?.second == cleanSessionId
        }
        val effectiveSessionId = row?.sessionId ?: cleanSessionId
        val sidHost = PeerMeshIds.hostIdOf(effectiveSessionId)
        val workspaceName = orderedWorkspaces
            .firstOrNull { ws -> effectiveSessionId in ws.sessionIds || cleanSessionId in ws.sessionIds }
            ?.let { it.title.ifBlank { pathLeafName(it.path) } }
            ?.takeIf { it.isNotBlank() }
            ?: row?.cwd?.takeIf { it.isNotBlank() }?.let { cwd ->
                val targetKey = normalizePathKey(cwd)
                orderedWorkspaces
                    .firstOrNull { ws ->
                        val wsHost = PeerMeshIds.hostIdOf(ws.workspaceId)
                        ws.path.isNotBlank() &&
                            normalizePathKey(ws.path) == targetKey &&
                            (sidHost == null || wsHost == null || sidHost == wsHost)
                    }
                    ?.let { it.title.ifBlank { pathLeafName(it.path) } }
                    ?.takeIf { it.isNotBlank() }
                    ?: pathLeafName(cwd).takeIf { it.isNotBlank() }
            }
        val sessionName = row?.title?.takeIf { it.isNotBlank() }
            ?: (PeerMeshIds.decode(effectiveSessionId)?.second ?: effectiveSessionId)
        return when {
            workspaceName != null && workspaceName != sessionName -> "来源：$workspaceName · $sessionName"
            workspaceName != null -> "来源：$workspaceName"
            else -> "来源：$sessionName"
        }
    }

    val cleanWorkspaceId = workspaceId?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanWorkspaceId != null) {
        val ws = workspaceRows[cleanWorkspaceId]
        val wsName = ws?.let { it.title.ifBlank { pathLeafName(it.path) } }
            ?.takeIf { it.isNotBlank() }
            ?: (PeerMeshIds.decode(cleanWorkspaceId)?.second ?: cleanWorkspaceId)
        return "来源：$wsName"
    }

    val cleanWorkspacePath = workspacePath?.trim()?.takeIf { it.isNotEmpty() }
    if (cleanWorkspacePath != null) {
        val leaf = pathLeafName(cleanWorkspacePath).ifBlank { cleanWorkspacePath }
        return "来源：$leaf"
    }

    return null
}
