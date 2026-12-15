package com.labteto.dshmobile.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import com.labteto.dshmobile.ui.components.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.labteto.dshmobile.R
import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.core.wire.RpcResult
import com.labteto.dshmobile.core.wire.dto.ImageAttachmentRef
import com.labteto.dshmobile.ui.media.AttachmentImageState
import com.labteto.dshmobile.ui.media.LocalAttachmentScope
import com.labteto.dshmobile.ui.media.aspectRatioOf
import com.labteto.dshmobile.ui.media.rememberAttachmentCache
import com.labteto.dshmobile.ui.media.rememberAttachmentImage
import com.labteto.dshmobile.ui.LocalSessionStore
import com.labteto.dshmobile.ui.screens.main.preview.DecodedImage
import com.labteto.dshmobile.ui.screens.main.preview.decodeImage
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** [AttachmentImage] as the shared tool cards ask for it ([LocalAttachmentImage]); AppRoot provides it. */
val TranscriptAttachmentImage: @Composable (ImageAttachmentRef, String?) -> Unit =
    { ref, contentDescription -> AttachmentImage(ref = ref, contentDescription = contentDescription) }

/** [WorkspaceInlineImage] as the shared Markdown renderer asks for it ([LocalWorkspaceImage]); AppRoot provides it. */
val TranscriptWorkspaceImage: @Composable (String, String, () -> Unit) -> Unit =
    { path, alt, onOpenFile -> WorkspaceInlineImage(path = path, alt = alt, onOpenFile = onOpenFile) }

/**
 * One raster attachment in the transcript: a placeholder holding the reference's own aspect ratio
 * while it loads, then the decoded image, tappable for a full-screen view.
 *
 * Reserving the right box up front matters more here than usual — the transcript auto-scrolls to
 * the bottom, and an image that grows after layout would drag the view out from under the reader.
 */
@Composable
fun AttachmentImage(
    ref: ImageAttachmentRef,
    modifier: Modifier = Modifier,
    maxHeight: Int = 240,
    contentDescription: String? = null,
) {
    val colors = DsTheme.colors
    val store = LocalSessionStore.current
    val cache = rememberAttachmentCache()
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    // Decode for the widest the transcript can ever show it, not for the source resolution.
    val targetWidthPx = remember(screenWidthDp) { with(density) { screenWidthDp.dp.roundToPx() } }
    val state by rememberAttachmentImage(
        ref = ref,
        targetWidthPx = targetWidthPx,
        store = store,
        cache = cache,
    )
    var zoomed by remember(ref.attachmentId) { mutableStateOf(false) }
    val ratio = remember(ref.width, ref.height) {
        aspectRatioOf(ref.width, ref.height)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight.dp)
            .clip(DsShapes.block)
            .background(colors.bgModulePlatform),
        contentAlignment = Alignment.Center,
    ) {
        when (val current = state) {
            AttachmentImageState.Loading -> Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(ratio)
                    .skeleton(base = colors.bgModulePlatform, highlight = colors.hover),
            )
            AttachmentImageState.Failed -> Text(
                stringResource(R.string.chat_image_failed),
                style = DsType.caption11,
                color = colors.labelTertiary,
                modifier = Modifier.padding(16.dp),
            )
            is AttachmentImageState.Ready -> Image(
                bitmap = current.image,
                contentDescription = contentDescription ?: stringResource(R.string.chat_image_open),
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { zoomed = true },
            )
        }
    }

    val ready = state as? AttachmentImageState.Ready
    if (zoomed && ready != null) ImageViewer(ready.image, contentDescription) { zoomed = false }
}

private const val MAX_INLINE_WORKSPACE_IMAGE_BYTES = 16L * 1024L * 1024L

/**
 * Renders a Markdown image referencing a host/workspace file (`![alt](D:/.../pic.png)` or `file:///...`)
 * directly inside the chat transcript using `workspaceFiles/readBytes` and the shared [AttachmentCache].
 * Tapping opens a pinch-zoom full-screen viewer; if the file cannot be read or decoded, falls back
 * to a tappable image chip that opens the workspace Preview tab.
 */
@Composable
fun WorkspaceInlineImage(
    path: String,
    alt: String,
    onOpenFile: () -> Unit,
    modifier: Modifier = Modifier,
    maxHeight: Int = 260,
) {
    val colors = DsTheme.colors
    val store = LocalSessionStore.current
    val cache = rememberAttachmentCache()
    val density = LocalDensity.current
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val targetWidthPx = remember(screenWidthDp) { with(density) { screenWidthDp.dp.roundToPx() }.coerceAtLeast(360) }
    val sessionId by store.currentSessionId.collectAsStateWithLifecycle()
    val connection by store.connectionState.collectAsStateWithLifecycle()
    val owner = LocalAttachmentScope.current ?: (store.activeHostKey.orEmpty() to sessionId.orEmpty())
    val cacheKey = remember(owner, path, targetWidthPx) { "wsimg|${owner.first}|${owner.second}|$path@$targetWidthPx" }

    var state by remember(cacheKey) {
        mutableStateOf<AttachmentImageState>(
            cache.get(cacheKey)?.let(AttachmentImageState::Ready) ?: AttachmentImageState.Loading,
        )
    }
    var zoomed by remember(cacheKey) { mutableStateOf(false) }

    LaunchedEffect(cacheKey, connection.phase) {
        if (state is AttachmentImageState.Ready) return@LaunchedEffect
        cache.get(cacheKey)?.let {
            state = AttachmentImageState.Ready(it)
            return@LaunchedEffect
        }
        val sid = owner.second
        val host = owner.first
        if (sid.isBlank() || host.isBlank()) return@LaunchedEffect
        val api = store.apiForHost(host)
        if (api == null) {
            if (state !is AttachmentImageState.Loading) state = AttachmentImageState.Loading
            return@LaunchedEffect
        }
        if (state !is AttachmentImageState.Loading) state = AttachmentImageState.Loading
        var bytes: ByteArray? = null
        var permanentFailure = false
        for (attempt in 0..1) {
            val stat = api.workspaceFileStat(sid, path)
            if (stat is RpcResult.Ok && (stat.value.bytes ?: 0L) > MAX_INLINE_WORKSPACE_IMAGE_BYTES) {
                permanentFailure = true
                break
            }
            if (stat is RpcResult.Err && stat.error.code == "workspace-file/not-found") {
                permanentFailure = true
                break
            }
            when (val r = api.workspaceFileReadBytes(sid, path)) {
                is RpcResult.Ok -> {
                    bytes = r.value.data
                    break
                }
                is RpcResult.Err -> {
                    if (r.error.code == "workspace-file/not-found") {
                        permanentFailure = true
                        break
                    }
                    if (attempt == 0) delay(1_200L)
                }
            }
        }
        if (bytes == null || bytes.isEmpty()) {
            if (permanentFailure || connection.phase == ConnectionPhase.CONNECTED) {
                state = AttachmentImageState.Failed
            }
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.Default) {
            when (val img = decodeImage(bytes, maxEdge = targetWidthPx * 2)) {
                is DecodedImage.Still -> img.bitmap
                else -> null
            }
        }
        if (decoded == null) {
            state = AttachmentImageState.Failed
            return@LaunchedEffect
        }
        cache.put(cacheKey, decoded)
        state = AttachmentImageState.Ready(decoded)
    }

    when (val current = state) {
        AttachmentImageState.Loading -> Box(
            modifier = modifier
                .fillMaxWidth()
                .height(140.dp)
                .clip(DsShapes.block)
                .background(colors.bgModulePlatform)
                .skeleton(base = colors.bgModulePlatform, highlight = colors.hover),
        )
        AttachmentImageState.Failed -> Row(
            modifier = modifier
                .clip(DsShapes.chip)
                .background(colors.inlineCode)
                .border(1.dp, colors.borderL1, DsShapes.chip)
                .clickable(role = Role.Button) { onOpenFile() }
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(FeatherIcons.Image, null, Modifier.size(14.dp), tint = colors.accent)
            Text(
                text = alt.ifBlank { path.substringAfterLast('/').substringAfterLast('\\') },
                style = DsType.caption11,
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        is AttachmentImageState.Ready -> Column(
            modifier = modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = maxHeight.dp)
                    .clip(DsShapes.block)
                    .background(colors.bgModulePlatform)
                    .border(1.dp, colors.borderL1, DsShapes.block)
                    .clickable(role = Role.Image) { zoomed = true },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = current.image,
                    contentDescription = alt.ifBlank { stringResource(R.string.chat_image_open) },
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    val ready = state as? AttachmentImageState.Ready
    if (zoomed && ready != null) {
        ImageViewer(
            bitmap = ready.image,
            title = alt.ifBlank { path },
            onOpenInPreview = {
                zoomed = false
                onOpenFile()
            },
            onClose = { zoomed = false },
        )
    }
}

/** Full-screen image: a fixed close bar above it, bounded pinch zoom and drag pan. */
@Composable
private fun ImageViewer(
    bitmap: ImageBitmap,
    title: String?,
    onOpenInPreview: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    val colors = DsTheme.colors
    DsFullScreenDialog(onDismissRequest = onClose) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title.orEmpty(),
                Modifier.weight(1f).padding(8.dp),
                style = DsType.caption11,
                color = colors.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (onOpenInPreview != null) {
                DsIconButton(FeatherIcons.ExternalLink, stringResource(R.string.chat_image_open), onOpenInPreview)
            }
            DsIconButton(Icons.Filled.Close, stringResource(R.string.common_close), onClose)
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clip(DsShapes.block), contentAlignment = Alignment.Center) {
            val width = with(LocalDensity.current) { maxWidth.toPx() }
            val height = with(LocalDensity.current) { maxHeight.toPx() }
            Image(
                bitmap = bitmap,
                contentDescription = title,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().pointerInput(bitmap, width, height) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        // Pan only as far as the scaled image overhangs the viewport.
                        val x = width * (scale - 1) / 2
                        val y = height * (scale - 1) / 2
                        offset = if (scale == 1f) Offset.Zero else Offset(
                            (offset.x + pan.x).coerceIn(-x, x), (offset.y + pan.y).coerceIn(-y, y),
                        )
                    }
                }.graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
            )
        }
    }
}
