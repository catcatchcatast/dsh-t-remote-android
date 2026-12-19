package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.labteto.dshmobile.core.session.ChatNode
import com.labteto.dshmobile.core.session.ToolCallNode
import com.labteto.dshmobile.core.session.ToolResultNode
import com.labteto.dshmobile.ui.components.PrtsInvertedTag
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Where an A2UI surface belongs in the conversation, matching `dsh-genui-a2ui` placement semantics. */
enum class A2uiPlacement { Answer, Inline, Dock }

/**
 * A parsed A2UI 1.0 surface ready for rendering by a platform renderer ([LocalA2uiRenderer]).
 *
 * For settled `a2ui_render` / `a2ui_ask` results, [messages] holds the compiled A2UI 1.0 JSON
 * messages from `tool/result.meta`. For a live pending `a2ui_ask` call that has not settled yet,
 * [expressUi] holds the raw A2UI Express DSL from `tool/call.arguments` so the runtime's
 * `StreamingExpressSession` can compile and display the blocking form immediately.
 */
data class A2uiSurfacePayload(
    val key: String,
    val callId: String,
    val seq: Long,
    val turn: Int,
    val title: String?,
    val placement: A2uiPlacement,
    val surfaceIds: List<String>,
    val messages: JsonArray,
    val isAsk: Boolean = false,
    val askStatus: String? = null,
    val readOnly: Boolean = false,
    val expressUi: String? = null,
)

/** An interactive action emitted by a rendered A2UI surface (button click, form submit, etc.). */
data class A2uiActionRequest(
    val payload: A2uiSurfacePayload,
    val promptText: String,
    val actionEvent: JsonObject? = null,
    val dataModels: JsonObject? = null,
    val skipped: Boolean = false,
)

/**
 * Platform-supplied composable that renders an [A2uiSurfacePayload] (e.g. Android's lightweight
 * WebView shell running the official `dsh-genui-a2ui` `SurfaceGroupView` runtime).
 */
typealias A2uiSurfaceRenderer = @Composable (
    payload: A2uiSurfacePayload,
    autoExpand: Boolean,
    onAction: (A2uiActionRequest) -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    modifier: Modifier,
) -> Unit

/** Active platform A2UI renderer; null falls back to a concise native summary card. */
val LocalA2uiRenderer = staticCompositionLocalOf<A2uiSurfaceRenderer?> { null }

/** Callback wired by the chat host so A2UI surfaces can dispatch actions / ask answers. */
val LocalA2uiActionHandler = staticCompositionLocalOf<((A2uiActionRequest) -> Unit)?> { null }

private val a2uiJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** Extract surfaceIds from A2UI 1.0 messages when `meta.surfaceIds` is absent. */
private fun inferSurfaceIds(messages: JsonArray): List<String> {
    val ids = LinkedHashSet<String>()
    for (msg in messages) {
        val obj = msg as? JsonObject ?: continue
        for (value in obj.values) {
            val sid = (value as? JsonObject)?.get("surfaceId")?.jsonPrimitive?.contentOrNull
            if (!sid.isNullOrBlank()) ids.add(sid)
        }
    }
    return ids.toList()
}

private fun parsePlacement(raw: String?): A2uiPlacement = when (raw?.trim()?.lowercase()) {
    "inline" -> A2uiPlacement.Inline
    "dock" -> A2uiPlacement.Dock
    else -> A2uiPlacement.Answer
}

/** Parse one settled `tool/result` into an [A2uiSurfacePayload] when `meta.kind` is `dsh-a2ui` or `dsh-a2ui-ask`. */
fun parseA2uiResult(result: ToolResultNode): A2uiSurfacePayload? {
    val meta = result.meta as? JsonObject ?: return null
    val kind = meta["kind"]?.jsonPrimitive?.contentOrNull
    val version = meta["version"]?.jsonPrimitive?.intOrNull
    if (version != 1) return null
    val messages = meta["messages"] as? JsonArray ?: return null
    if (messages.isEmpty()) return null
    val title = meta["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val surfaceIds = (meta["surfaceIds"] as? JsonArray)
        ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) }
        ?.takeIf { it.isNotEmpty() }
        ?: inferSurfaceIds(messages)

    return when (kind) {
        "dsh-a2ui" -> A2uiSurfacePayload(
            key = "render-${result.callId}-${result.seq}",
            callId = result.callId,
            seq = result.seq,
            turn = result.turn,
            title = title,
            placement = parsePlacement(meta["placement"]?.jsonPrimitive?.contentOrNull),
            surfaceIds = surfaceIds,
            messages = messages,
            isAsk = false,
            readOnly = false,
        )
        "dsh-a2ui-ask" -> {
            val status = meta["status"]?.jsonPrimitive?.contentOrNull
            if (status !in setOf("answered", "skipped", "timed_out")) return null
            A2uiSurfacePayload(
                key = "ask-${result.callId}-${result.seq}",
                callId = result.callId,
                seq = result.seq,
                turn = result.turn,
                title = title,
                placement = A2uiPlacement.Inline,
                surfaceIds = surfaceIds,
                messages = messages,
                isAsk = true,
                askStatus = status,
                readOnly = true,
            )
        }
        else -> null
    }
}

/** Find the latest active (unsettled) `a2ui_ask` tool call while the session is running. */
fun pendingA2uiAsk(nodes: List<ChatNode>, running: Boolean): A2uiSurfacePayload? {
    if (!running) return null
    val settledCallIds = nodes.filterIsInstance<ToolResultNode>().mapTo(HashSet()) { it.callId }
    val pendingCall = nodes.asReversed()
        .filterIsInstance<ToolCallNode>()
        .firstOrNull { it.name == "a2ui_ask" && it.callId !in settledCallIds }
        ?: return null
    val args = runCatching { a2uiJson.parseToJsonElement(pendingCall.arguments) as? JsonObject }.getOrNull()
        ?: return null
    val ui = args["ui"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val title = args["title"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    return A2uiSurfacePayload(
        key = "ask-live-${pendingCall.callId}",
        callId = pendingCall.callId,
        seq = pendingCall.seq,
        turn = pendingCall.turn,
        title = title,
        placement = A2uiPlacement.Dock,
        surfaceIds = emptyList(),
        messages = JsonArray(emptyList()),
        isAsk = true,
        askStatus = null,
        readOnly = false,
        expressUi = ui,
    )
}

/** Find the latest `placement = "dock"` A2UI surface in [nodes] to pin above the composer. */
fun latestA2uiDock(nodes: List<ChatNode>): A2uiSurfacePayload? {
    val dockPayloads = nodes.filterIsInstance<ToolResultNode>()
        .mapNotNull(::parseA2uiResult)
        .filter { !it.isAsk && it.placement == A2uiPlacement.Dock }
    if (dockPayloads.isEmpty()) return null
    val mergedMessages = ArrayList<JsonElement>()
    val mergedSurfaceIds = LinkedHashSet<String>()
    var latestTitle: String? = null
    for (p in dockPayloads) {
        mergedMessages.addAll(p.messages)
        mergedSurfaceIds.addAll(p.surfaceIds)
        if (!p.title.isNullOrBlank()) latestTitle = p.title
    }
    val last = dockPayloads.last()
    return last.copy(
        key = "dock-${last.seq}-${mergedMessages.size}",
        title = latestTitle ?: last.title,
        surfaceIds = mergedSurfaceIds.toList(),
        messages = JsonArray(mergedMessages),
    )
}

/**
 * Promote settled A2UI surfaces (`placement = answer` at the tail of their turn, `placement = inline`
 * right after their call's row) into standalone [TranscriptRow.A2ui] rows so they are never hidden
 * inside collapsed [TranscriptRow.Process] folds.
 *
 * Only the newest [MAX_AUTO_EXPAND_A2UI] surfaces default to [TranscriptRow.A2ui.autoExpand] = true
 * so long sessions remain smooth at 60 fps while older surfaces expand on demand.
 */
internal fun attachA2uiRows(
    rows: List<TranscriptRow>,
    nodes: List<ChatNode>,
    turnStarts: List<Long>,
): List<TranscriptRow> {
    val payloads = nodes.filterIsInstance<ToolResultNode>()
        .mapNotNull(::parseA2uiResult)
        .filter { it.placement != A2uiPlacement.Dock }
    if (payloads.isEmpty()) return rows

    val callSeqById = nodes.filterIsInstance<ToolCallNode>().associate { it.callId to it.seq }

    // 1. Merge `Answer` surfaces per turn (matches Desktop `conversation.chat.turnTail`).
    val answerByTurn = LinkedHashMap<Int, MutableList<A2uiSurfacePayload>>()
    val inlinePayloads = mutableListOf<A2uiSurfacePayload>()
    for (p in payloads) {
        if (p.placement == A2uiPlacement.Answer && !p.isAsk) {
            val turnKey = turnBucketOf(p.seq, turnStarts)
            answerByTurn.getOrPut(turnKey) { mutableListOf() }.add(p)
        } else {
            inlinePayloads.add(p)
        }
    }

    val mergedAnswerByTurn = LinkedHashMap<Int, A2uiSurfacePayload>()
    for ((turnKey, list) in answerByTurn) {
        val mergedMsgs = ArrayList<JsonElement>()
        val mergedIds = LinkedHashSet<String>()
        var title: String? = null
        for (item in list) {
            mergedMsgs.addAll(item.messages)
            mergedIds.addAll(item.surfaceIds)
            if (!item.title.isNullOrBlank()) title = item.title
        }
        val last = list.last()
        mergedAnswerByTurn[turnKey] = last.copy(
            key = "turn-$turnKey-${last.seq}-${mergedMsgs.size}",
            title = title ?: last.title,
            surfaceIds = mergedIds.toList(),
            messages = JsonArray(mergedMsgs),
        )
    }

    // 2. Insert inline surfaces right after their call's owning row, and answer surfaces at each turn's tail.
    val out = ArrayList<TranscriptRow>(rows.size + mergedAnswerByTurn.size + inlinePayloads.size)
    val placedInline = HashSet<String>()
    val placedTurns = HashSet<Int>()

    for (i in rows.indices) {
        val row = rows[i]
        out.add(row)

        // Check if any inline surface belongs to a tool call inside this row.
        val rowCallIds = collectCallIds(row)
        if (rowCallIds.isNotEmpty()) {
            for (inline in inlinePayloads) {
                if (inline.callId in rowCallIds && placedInline.add(inline.key)) {
                    out.add(TranscriptRow.A2ui(inline, autoExpand = false))
                }
            }
        }

        // Check if this is the last row of its turn -> attach the turn's Answer surface right after it.
        val thisTurn = turnBucketOf(row.seq, turnStarts)
        val nextTurn = if (i + 1 < rows.size) turnBucketOf(rows[i + 1].seq, turnStarts) else Int.MIN_VALUE
        if (thisTurn != nextTurn) {
            mergedAnswerByTurn[thisTurn]?.let { answer ->
                if (placedTurns.add(thisTurn)) {
                    out.add(TranscriptRow.A2ui(answer, autoExpand = false))
                }
            }
        }
    }

    // Fallback: if any inline or turn-answer surface couldn't match a visible row (e.g. tool-only turn), append in seq order.
    val unplaced = buildList {
        for (inline in inlinePayloads) {
            if (inline.key !in placedInline) add((callSeqById[inline.callId] ?: inline.seq) to inline)
        }
        for ((turnKey, answer) in mergedAnswerByTurn) {
            if (turnKey !in placedTurns) add(answer.seq to answer)
        }
    }.sortedBy { it.first }
    for ((_, payload) in unplaced) {
        out.add(TranscriptRow.A2ui(payload, autoExpand = false))
    }

    // 3. Auto-expand only the newest MAX_AUTO_EXPAND_A2UI cards to keep long transcripts smooth.
    val a2uiIndices = out.indices.filter { out[it] is TranscriptRow.A2ui }
    val autoExpandSet = a2uiIndices.takeLast(MAX_AUTO_EXPAND_A2UI).toHashSet()
    for (idx in autoExpandSet) {
        val existing = out[idx] as TranscriptRow.A2ui
        out[idx] = existing.copy(autoExpand = true)
    }
    return out
}

private const val MAX_AUTO_EXPAND_A2UI = 2

private fun turnBucketOf(seq: Long, turnStarts: List<Long>): Int {
    if (turnStarts.isEmpty()) return 0
    var low = 0
    var high = turnStarts.size - 1
    var found = -1
    while (low <= high) {
        val mid = (low + high) / 2
        if (turnStarts[mid] <= seq) {
            found = mid
            low = mid + 1
        } else {
            high = mid - 1
        }
    }
    return found
}

private fun collectCallIds(row: TranscriptRow): Set<String> = when (row) {
    is TranscriptRow.Tools -> row.calls.mapTo(HashSet()) { it.callId }
    is TranscriptRow.Process -> buildSet {
        for (inner in row.rows) addAll(collectCallIds(inner))
    }
    is TranscriptRow.WorkWindow -> buildSet {
        for (inner in row.rows) addAll(collectCallIds(inner))
    }
    else -> emptySet()
}

/** Renders a [TranscriptRow.A2ui] using [LocalA2uiRenderer], or a lightweight native fallback card. */
@Composable
internal fun A2uiRowContent(
    row: TranscriptRow.A2ui,
    modifier: Modifier = Modifier,
) {
    val renderer = LocalA2uiRenderer.current
    val onAction = LocalA2uiActionHandler.current ?: {}
    val fileOpener = com.labteto.dshmobile.ui.components.LocalFileOpener.current
    val onOpenFile: (String, Int?) -> Unit = { path, _ -> fileOpener(path) }

    if (renderer != null) {
        renderer(row.payload, row.autoExpand, onAction, onOpenFile, modifier)
    } else {
        A2uiFallbackCard(row.payload, modifier)
    }
}

@Composable
private fun A2uiFallbackCard(payload: A2uiSurfacePayload, modifier: Modifier = Modifier) {
    val colors = DsTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, colors.borderL2, DsShapes.block)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PrtsInvertedTag("A2UI")
            Text(
                text = payload.title ?: "A2UI 交互界面",
                style = DsType.small13Strong,
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.padding(0.dp))
            Text(
                text = "${payload.messages.size}",
                style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.sp),
                color = colors.labelDimmed,
            )
        }
    }
}

/** Checks whether a user prompt text is a serialized `[a2ui-action]` submission and extracts its action name. */
internal fun parseA2uiActionLabel(text: String): String? {
    val trimmed = text.trimStart()
    if (!trimmed.startsWith("[a2ui-action]")) return null
    val match = Regex("""action="([^"\r\n]*)"""").find(trimmed)
    return match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "交互提交"
}

/** Build the `/a2ui-answer <json>` command string matching `dsh-genui-a2ui` backend expectations. */
fun buildA2uiAskAnswerCommand(request: A2uiActionRequest): String {
    val obj = if (request.skipped) {
        JsonObject(
            mapOf(
                "callId" to JsonPrimitive(request.payload.callId),
                "skipped" to JsonPrimitive(true),
            ),
        )
    } else {
        val map = LinkedHashMap<String, JsonElement>()
        map["callId"] = JsonPrimitive(request.payload.callId)
        request.actionEvent?.get("name")?.let { map["action"] = it }
        request.actionEvent?.get("surfaceId")?.let { map["surfaceId"] = it }
        request.actionEvent?.get("sourceComponentId")?.let { map["sourceComponentId"] = it }
        request.actionEvent?.get("userMessage")?.let { map["userMessage"] = it }
        request.actionEvent?.get("context")?.let { map["context"] = it }
        request.dataModels?.let { map["dataModels"] = it }
        JsonObject(map)
    }
    return "/a2ui-answer ${a2uiJson.encodeToString(JsonObject.serializer(), obj)}"
}
