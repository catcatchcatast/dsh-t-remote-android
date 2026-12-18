package com.labteto.dshmobile.ui.screens.main

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.PlatformBackHandler
import com.labteto.dshmobile.ui.components.PrtsInvertedTag
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.prtsCornerTriangle
import com.labteto.dshmobile.ui.components.prtsTopCatchlight
import com.labteto.dshmobile.ui.components.rememberDsHaptics
import com.labteto.dshmobile.ui.theme.DsColors
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

private const val A2UI_HOST_URL = "https://appassets.androidplatform.net/assets/a2ui/host.html"
private val bridgeJson = Json { ignoreUnknownKeys = true; isLenient = true }

/**
 * Inline PRTS/Rhine card hosting the official `dsh-genui-a2ui` `SurfaceGroupView` inside a
 * lightweight local WebView (`assets/a2ui/host.html`).
 *
 * Newest cards start expanded ([autoExpand] = true) so A2UI surfaces appear immediately below the
 * assistant reply just like Desktop. Older history cards start folded as zero-cost native headers
 * and mount their WebView on tap (or open directly in [A2uiFullscreenOverlay]).
 */
@Composable
internal fun A2uiWebViewCard(
    payload: A2uiSurfacePayload,
    autoExpand: Boolean,
    sessionId: String?,
    onAction: (A2uiActionRequest) -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    onExpandFullscreen: (A2uiSurfacePayload) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val haptics = rememberDsHaptics()
    var expanded by remember(payload.key) { mutableStateOf(autoExpand) }

    val statusText = when {
        payload.isAsk && !payload.readOnly -> "待确认"
        payload.askStatus == "answered" -> "已提交"
        payload.askStatus == "skipped" -> "已跳过"
        payload.askStatus == "timed_out" -> "已超时"
        !expanded -> "展开"
        else -> null
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, if (payload.isAsk && !payload.readOnly) colors.accentBorder else colors.borderL2, DsShapes.block)
            .prtsTopCatchlight(isDark)
            .prtsCornerTriangle(colors.accent.copy(alpha = 0.72f), size = 5.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .clickable(role = Role.Button) {
                    haptics.tap()
                    expanded = !expanded
                }
                .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(
                FeatherIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier
                    .size(13.dp)
                    .graphicsLayer { rotationZ = if (expanded) 90f else 0f },
                tint = colors.labelTertiary,
            )
            PrtsInvertedTag(if (payload.isAsk) "ASK" else "A2UI")
            Text(
                text = payload.title ?: if (payload.isAsk) "A2UI 交互提问" else "A2UI 交互界面",
                style = DsType.small13Strong,
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (statusText != null) {
                Text(
                    text = statusText,
                    style = DsType.caption11.copy(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp),
                    color = if (payload.isAsk && !payload.readOnly) colors.accent else colors.labelDimmed,
                    maxLines = 1,
                )
            }
            if (payload.isAsk && !payload.readOnly) {
                Text(
                    text = "跳过",
                    style = DsType.caption11,
                    color = colors.labelSecondary,
                    modifier = Modifier
                        .clip(DsShapes.chip)
                        .background(colors.bgLayer2)
                        .border(1.dp, colors.borderL2, DsShapes.chip)
                        .clickable(role = Role.Button) {
                            haptics.tap()
                            onAction(A2uiActionRequest(payload = payload, promptText = "", skipped = true))
                        }
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
            }
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(DsShapes.chip)
                    .clickable(role = Role.Button) {
                        haptics.tap()
                        onExpandFullscreen(payload)
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    DsIcons.OpenInFull,
                    contentDescription = "全屏查看",
                    tint = colors.labelTertiary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }

        if (expanded) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(colors.borderL1),
            )
            A2uiWebViewSurface(
                payload = payload,
                sessionId = sessionId,
                fullscreen = false,
                onAction = onAction,
                onOpenFile = onOpenFile,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Full-screen viewer for inspecting wide tables, dense ECharts dashboards, or Mermaid diagrams
 * with pinch-to-zoom and unconstrained horizontal/vertical scrolling.
 */
@Composable
internal fun A2uiFullscreenOverlay(
    payload: A2uiSurfacePayload,
    sessionId: String?,
    onAction: (A2uiActionRequest) -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    onDismiss: () -> Unit,
) {
    PlatformBackHandler(enabled = true) { onDismiss() }
    val colors = DsTheme.colors
    val haptics = rememberDsHaptics()
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = colors.bgBase,
    ) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(colors.bgLayer1)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrtsInvertedTag("A2UI")
                Text(
                    text = payload.title ?: "A2UI 交互界面",
                    style = DsType.title17,
                    color = colors.labelPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                DsIconButton(
                    icon = DsIcons.Close,
                    contentDescription = "关闭全屏",
                    onClick = {
                        haptics.tap()
                        onDismiss()
                    },
                    iconSize = 18.dp,
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderL2))
            A2uiWebViewSurface(
                payload = payload,
                sessionId = sessionId,
                fullscreen = true,
                onAction = onAction,
                onOpenFile = onOpenFile,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun A2uiWebViewSurface(
    payload: A2uiSurfacePayload,
    sessionId: String?,
    fullscreen: Boolean,
    onAction: (A2uiActionRequest) -> Unit,
    onOpenFile: (path: String, line: Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val isDock = !fullscreen && payload.placement == A2uiPlacement.Dock
    val maxDockBodyDp = (screenHeightDp * 0.48f).roundToInt().coerceIn(220, 440)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    var ready by remember(payload.key, fullscreen, isDock) { mutableStateOf(false) }
    var measuredHeightDp by remember(payload.key, fullscreen, isDock) { mutableIntStateOf(if (fullscreen) 0 else 120) }

    val latestPayload = remember { mutableStateOf(payload) }
    latestPayload.value = payload
    val latestOnAction = remember { mutableStateOf(onAction) }
    latestOnAction.value = onAction
    val latestOnOpenFile = remember { mutableStateOf(onOpenFile) }
    latestOnOpenFile.value = onOpenFile

    val assetLoader = remember(context) {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context))
            .build()
    }

    val webView = remember(context, payload.key, fullscreen, isDock) {
        A2uiTouchWebView(context, allowVerticalParentScroll = !fullscreen && !isDock).apply {
            setBackgroundColor(AndroidColor.TRANSPARENT)
            isVerticalScrollBarEnabled = fullscreen || isDock
            isHorizontalScrollBarEnabled = true
            overScrollMode = if (fullscreen || isDock) WebView.OVER_SCROLL_IF_CONTENT_SCROLLS else WebView.OVER_SCROLL_NEVER
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                setSupportZoom(fullscreen)
                builtInZoomControls = fullscreen
                displayZoomControls = false
                useWideViewPort = false
                loadWithOverviewMode = false
            }
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
                    val lvl = consoleMessage.messageLevel()
                    if (lvl == ConsoleMessage.MessageLevel.ERROR || lvl == ConsoleMessage.MessageLevel.WARNING) {
                        Log.w("A2uiWebView", "${lvl}: ${consoleMessage.message()} (${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})")
                    }
                    return false
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest,
                ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    Log.w("A2uiWebView", "WebResourceError ${error.errorCode} ${error.description} url=${request.url}")
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val url = request.url ?: return true
                    if (url.host == "appassets.androidplatform.net") return false
                    if (url.scheme == "http" || url.scheme == "https") {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(url.toString()))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }
                    return true
                }
            }
            addJavascriptInterface(
                object {
                    @JavascriptInterface
                    fun onReady() {
                        mainHandler.post { ready = true }
                    }

                    @JavascriptInterface
                    fun onResize(heightCssPx: Int) {
                        if (!fullscreen && heightCssPx > 0) {
                            val clamped = heightCssPx.coerceIn(64, 2400)
                            mainHandler.post {
                                if (abs(clamped - measuredHeightDp) >= 2) {
                                    measuredHeightDp = clamped
                                }
                            }
                        }
                    }

                    @JavascriptInterface
                    fun onAction(rawJson: String) {
                        mainHandler.post {
                            val parsed = runCatching { bridgeJson.parseToJsonElement(rawJson) as? JsonObject }.getOrNull()
                            val prompt = parsed?.get("promptText")?.jsonPrimitive?.contentOrNull.orEmpty()
                            val event = parsed?.get("actionEvent") as? JsonObject
                            val models = parsed?.get("dataModels") as? JsonObject
                            latestOnAction.value(
                                A2uiActionRequest(
                                    payload = latestPayload.value,
                                    promptText = prompt,
                                    actionEvent = event,
                                    dataModels = models,
                                ),
                            )
                        }
                    }

                    @JavascriptInterface
                    fun onOpenFile(path: String, line: Int) {
                        mainHandler.post {
                            if (path.isNotBlank()) {
                                latestOnOpenFile.value(path, line.takeIf { it > 0 })
                            }
                        }
                    }
                },
                "A2uiHost",
            )
            loadUrl(A2UI_HOST_URL)
        }
    }

    DisposableEffect(webView) {
        onDispose {
            webView.removeJavascriptInterface("A2uiHost")
            webView.stopLoading()
            webView.destroy()
        }
    }

    val themeTokensJson = remember(colors, isDark) { buildA2uiThemeTokensJson(colors, isDark) }
    val renderPayloadJson = remember(payload, sessionId, fullscreen) {
        buildA2uiRenderPayloadJson(payload, sessionId, fullscreen)
    }

    val modeStr = when {
        fullscreen -> "fullscreen"
        isDock -> "dock"
        else -> "inline"
    }
    LaunchedEffect(ready, isDark, themeTokensJson, modeStr) {
        if (!ready) return@LaunchedEffect
        webView.evaluateJavascript("window.setA2uiMode('$modeStr');", null)
        webView.evaluateJavascript("window.setA2uiTheme($isDark, $themeTokensJson, 'zh');", null)
    }

    LaunchedEffect(ready, renderPayloadJson) {
        if (!ready) return@LaunchedEffect
        webView.evaluateJavascript("window.renderA2ui($renderPayloadJson);", null)
    }

    val effectiveHeightDp = if (isDock) measuredHeightDp.coerceAtMost(maxDockBodyDp) else measuredHeightDp
    Box(
        modifier = if (fullscreen) {
            modifier
        } else {
            modifier.height(effectiveHeightDp.dp)
        },
    ) {
        key(webView) {
            AndroidView(
                factory = { webView },
                update = { view ->
                    if (view.measuredHeight != 0) view.invalidate()
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (!ready) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp)
                    .align(Alignment.TopCenter),
                color = colors.accent,
                trackColor = colors.borderL1,
            )
        }
    }
}

/**
 * Custom WebView that yields vertical scrolls to the enclosing Compose `LazyColumn` while allowing
 * horizontal pans (wide ProTables, charts, code blocks) inside the A2UI card to scroll smoothly.
 */
private class A2uiTouchWebView(
    context: Context,
    private val allowVerticalParentScroll: Boolean,
) : WebView(context) {
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var decided = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (allowVerticalParentScroll) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    decided = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!decided) {
                        val dx = abs(event.x - downX)
                        val dy = abs(event.y - downY)
                        if (dx > touchSlop || dy > touchSlop) {
                            decided = true
                            // Claim horizontal drags for tables/sliders; let vertical drags scroll the transcript.
                            parent?.requestDisallowInterceptTouchEvent(dx > dy * 1.15f)
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    decided = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        } else {
            // Dock & fullscreen WebViews scroll internally in both axes; keep parent containers
            // (drawer swipe / outer boxes) from stealing drags or taps inside the card.
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
        }
        return super.onTouchEvent(event)
    }
}

private fun Color.toCssColor(): String {
    val argb = toArgb()
    val a = (argb ushr 24) and 0xFF
    val r = (argb ushr 16) and 0xFF
    val g = (argb ushr 8) and 0xFF
    val b = argb and 0xFF
    return if (a >= 254) {
        String.format("#%02x%02x%02x", r, g, b)
    } else {
        val alpha = "%.3f".format(java.util.Locale.US, a / 255f)
        "rgba($r,$g,$b,$alpha)"
    }
}

private fun buildA2uiThemeTokensJson(colors: DsColors, isDark: Boolean): String {
    val tokens = JSONObject().apply {
        put("--dsw-alias-bg-base", colors.bgBase.toCssColor())
        put("--dsw-alias-bg-layer-1", colors.bgLayer1.toCssColor())
        put("--dsw-alias-bg-layer-2", colors.bgLayer2.toCssColor())
        put("--dsw-alias-bg-layer-3", colors.bgLayer3.toCssColor())
        put("--dsw-alias-bg-mask-1", if (isDark) "rgba(0,0,0,0.62)" else "rgba(20,18,16,0.42)")
        put("--dsw-alias-border-l1", colors.borderL1.toCssColor())
        put("--dsw-alias-border-l2", colors.borderL2.toCssColor())
        put("--dsw-alias-border-l3", colors.borderL3.toCssColor())
        put("--dsw-alias-brand-primary", colors.accent.toCssColor())
        put("--dsw-alias-button-primary-fill", colors.accent.toCssColor())
        put("--dsw-alias-interactive-bg-hover", if (isDark) "rgba(255,255,255,0.06)" else "rgba(26,28,32,0.06)")
        put("--dsw-alias-label-primary", colors.labelPrimary.toCssColor())
        put("--dsw-alias-label-primary-inverted", if (isDark) "#0b0f14" else "#ffffff")
        put("--dsw-alias-label-secondary", colors.labelSecondary.toCssColor())
        put("--dsw-alias-label-tertiary", colors.labelTertiary.toCssColor())
        put("--dsw-alias-link", colors.accentHover.toCssColor())
        put("--dsw-alias-state-business-primary", colors.accent.toCssColor())
        put("--dsw-alias-state-success-primary", colors.success.toCssColor())
        put("--dsw-alias-state-warn-primary", colors.warn.toCssColor())
        put("--dsw-alias-state-warn-label", colors.warn.toCssColor())
        put("--dsw-alias-state-error-primary", colors.error.toCssColor())
        put("--dsw-alias-label-error", colors.error.toCssColor())
        put("--dsw-alias-switch-thumb", "#ffffff")
        put("--dsw-specific-menu", colors.bgLayer2.toCssColor())
    }
    return tokens.toString()
}

private fun buildA2uiRenderPayloadJson(
    payload: A2uiSurfacePayload,
    sessionId: String?,
    fullscreen: Boolean,
): String {
    val obj = buildJsonObject {
        put("key", JsonPrimitive(payload.key))
        put("sessionId", JsonPrimitive(sessionId ?: "mobile"))
        payload.title?.let { put("title", JsonPrimitive(it)) }
        put("variant", JsonPrimitive(if (fullscreen) "card" else "bare"))
        put("readOnly", JsonPrimitive(payload.readOnly))
        if (payload.readOnly) {
            put("readOnlyLabel", JsonPrimitive(when (payload.askStatus) {
                "answered" -> "已提交"
                "skipped" -> "已跳过"
                "timed_out" -> "已超时"
                else -> "历史快照（只读）"
            }))
        }
        put("streaming", JsonPrimitive(false))
        put("surfaceIds", kotlinx.serialization.json.JsonArray(payload.surfaceIds.map(::JsonPrimitive)))
        put("messages", payload.messages)
        payload.expressUi?.let { put("expressUi", JsonPrimitive(it)) }
    }
    return bridgeJson.encodeToString(JsonObject.serializer(), obj)
}
