package com.labteto.dshmobile.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import kotlin.math.PI
import kotlin.math.sin

/**
 * Volumetric ambient light orbs behind frosted surfaces, plus the ultra-faint 28dp Rhine Lab
 * archival drafting grid in light mode. Drawn in a single lightweight Canvas pass.
 */
@Composable
fun AmbientOrbBackdrop(modifier: Modifier = Modifier) {
    val isDark = DsTheme.isDark
    val colors = DsTheme.colors
    val transition = rememberInfiniteTransition(label = "ambientOrbs")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 16000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "orbPhase",
    )
    Canvas(modifier = modifier) {
        drawRect(colors.bgBase)
        val dx = sin(phase) * 18.dp.toPx()
        val dy = sin(phase + 1.4f) * 14.dp.toPx()
        val orb1Center = Offset(size.width * 0.14f + dx, size.height * 0.05f + dy)
        val orb2Center = Offset(size.width * 0.92f - dx * 0.8f, size.height * 0.42f + dy * 1.1f)
        val orb3Center = Offset(size.width * 0.36f + dx * 0.6f, size.height * 0.94f - dy * 0.8f)

        val orb1Color = if (isDark) Color(0xFF22D3EE) else Color(0xFFE05A1E)
        val orb2Color = if (isDark) Color(0xFF60A5FA) else Color(0xFF0E8A8F)
        val orb3Color = if (isDark) Color(0xFF22D3EE) else Color(0xFFD99B43)
        val a1 = if (isDark) 0.16f else 0.13f
        val a2 = if (isDark) 0.11f else 0.10f
        val a3 = if (isDark) 0.12f else 0.11f

        val r1 = size.minDimension * 0.62f
        val r2 = size.minDimension * 0.56f
        val r3 = size.minDimension * 0.58f

        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(orb1Color.copy(alpha = a1), orb1Color.copy(alpha = a1 * 0.25f), Color.Transparent),
                center = orb1Center,
                radius = r1,
            ),
            radius = r1,
            center = orb1Center,
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(orb2Color.copy(alpha = a2), orb2Color.copy(alpha = a2 * 0.2f), Color.Transparent),
                center = orb2Center,
                radius = r2,
            ),
            radius = r2,
            center = orb2Center,
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(orb3Color.copy(alpha = a3), Color.Transparent),
                center = orb3Center,
                radius = r3,
            ),
            radius = r3,
            center = orb3Center,
        )

        if (!isDark) {
            val step = 28.dp.toPx()
            val gridColor = Color(0x09181A18)
            var x = step
            while (x < size.width) {
                drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                x += step
            }
            var y = step
            while (y < size.height) {
                drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                y += step
            }
        }
    }
}

/** Subtle masked PRTS halftone dot matrix for top chrome and sheet headers. */
fun Modifier.prtsHalftone(isDark: Boolean): Modifier = drawBehind {
    val step = 6.dp.toPx()
    val radius = 0.85.dp.toPx()
    val base = if (isDark) Color.White else Color(0xFF181A18)
    val maxAlpha = if (isDark) 0.085f else 0.105f
    val maxSpan = size.width * 0.72f
    var y = step * 0.5f
    while (y < size.height) {
        var x = step * 0.5f
        while (x < maxSpan) {
            val fade = (1f - (x / maxSpan) * 0.8f - (y / size.height.coerceAtLeast(1f)) * 0.25f).coerceIn(0f, 1f)
            if (fade > 0.05f) {
                drawCircle(base.copy(alpha = maxAlpha * fade), radius = radius, center = Offset(x, y))
            }
            x += step
        }
        y += step
    }
}

/** 3dp PRTS 45-degree tactical diagonal stripe ribbon. */
@Composable
fun PrtsStripeBand(
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    height: Dp = 3.dp,
) {
    val isDark = DsTheme.isDark
    val colors = DsTheme.colors
    val stripeColor = when {
        accent -> colors.accent.copy(alpha = if (isDark) 0.34f else 0.32f)
        isDark -> Color.White.copy(alpha = 0.10f)
        else -> Color(0xFF181A18).copy(alpha = 0.10f)
    }
    Canvas(modifier = modifier.fillMaxWidth().height(height)) {
        clipRect {
            val spacing = 7.dp.toPx()
            val stroke = 2.6.dp.toPx()
            var x = -size.height
            while (x < size.width + size.height) {
                drawLine(
                    color = stripeColor,
                    start = Offset(x, size.height),
                    end = Offset(x + size.height, 0f),
                    strokeWidth = stroke,
                )
                x += spacing
            }
        }
    }
}

/** 6dp PRTS top-right corner triangle accent. */
fun Modifier.prtsCornerTriangle(color: Color, size: Dp = 6.dp): Modifier = drawWithContent {
    drawContent()
    val s = size.toPx()
    val path = Path().apply {
        moveTo(this@drawWithContent.size.width - s, 0f)
        lineTo(this@drawWithContent.size.width, 0f)
        lineTo(this@drawWithContent.size.width, s)
        close()
    }
    drawPath(path, color = color)
}

/** 1dp luminous top specular accent beam for floating docks and sheets. */
fun Modifier.prtsTopSpecularBeam(color: Color): Modifier = drawWithContent {
    drawContent()
    val startX = size.width * 0.08f
    val endX = size.width * 0.56f
    drawRect(
        brush = Brush.horizontalGradient(
            colors = listOf(Color.Transparent, color.copy(alpha = 0.85f), Color.Transparent),
            startX = startX,
            endX = endX,
        ),
        topLeft = Offset(startX, 0f),
        size = Size(endX - startX, 1.dp.toPx()),
    )
}

/** 1dp subtle frosted glass specular catchlight along the top inner edge. */
fun Modifier.prtsTopCatchlight(isDark: Boolean): Modifier = drawWithContent {
    drawContent()
    val c = if (isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.82f)
    drawLine(c, Offset(0f, 0.5f), Offset(size.width, 0.5f), strokeWidth = 1.dp.toPx())
}

/** High-contrast monochrome inverted PRTS micro-tag (e.g. DSH, RL, REQ, TRACE, NODES, SYS). */
@Composable
fun PrtsInvertedTag(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    Box(
        modifier = modifier
            .background(colors.brandPrimary, DsShapes.chip)
            .padding(horizontal = 5.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 9.5.sp,
                lineHeight = 11.sp,
                letterSpacing = 0.8.sp,
            ),
            color = colors.onBrandPrimary,
            maxLines = 1,
        )
    }
}

/** High-contrast 45-degree chamfered amber warning badge (e.g. 待确认, WARN). */
@Composable
fun PrtsWarnTag(
    text: String,
    modifier: Modifier = Modifier,
) {
    val colors = DsTheme.colors
    Box(
        modifier = modifier
            .clip(DsShapes.tagChamfer)
            .background(colors.warn)
            .padding(horizontal = 6.dp, vertical = 2.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontFamily = FontFamily.SansSerif,
                fontWeight = FontWeight.Bold,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                letterSpacing = 0.3.sp,
            ),
            color = colors.onWarn,
            maxLines = 1,
        )
    }
}

/** Minimal geometric Rhine Lab infinity mark for Archive Light header. */
@Composable
fun RhineInfinityMark(
    color: Color = DsTheme.colors.accent,
    modifier: Modifier = Modifier.size(width = 18.dp, height = 10.dp),
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cy = h / 2f
        val stroke = 1.5.dp.toPx()
        val path = Path().apply {
            moveTo(w * 0.27f, h * 0.22f)
            cubicTo(w * 0.08f, h * 0.22f, w * 0.08f, h * 0.78f, w * 0.27f, h * 0.78f)
            cubicTo(w * 0.44f, h * 0.78f, w * 0.56f, h * 0.22f, w * 0.73f, h * 0.22f)
            cubicTo(w * 0.92f, h * 0.22f, w * 0.92f, h * 0.78f, w * 0.73f, h * 0.78f)
            cubicTo(w * 0.56f, h * 0.78f, w * 0.44f, h * 0.22f, w * 0.27f, h * 0.22f)
            close()
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = stroke, cap = StrokeCap.Square, join = StrokeJoin.Miter),
        )
    }
}

/** Traveling luminous laser progress bar for active streaming states. */
@Composable
fun PrtsLaserProgressBar(modifier: Modifier = Modifier) {
    val colors = DsTheme.colors
    val transition = rememberInfiniteTransition(label = "laserBar")
    val progress by transition.animateFloat(
        initialValue = -0.45f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1050, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "laserSweep",
    )
    Canvas(modifier = modifier.fillMaxWidth().height(2.dp)) {
        drawRect(colors.borderL1)
        val segW = size.width * 0.42f
        val left = progress * size.width
        clipRect {
            drawRect(
                brush = Brush.horizontalGradient(
                    colors = listOf(Color.Transparent, colors.accent, colors.accentHover, Color.Transparent),
                    startX = left,
                    endX = left + segW,
                ),
                topLeft = Offset(left, 0f),
                size = Size(segW, size.height),
            )
        }
    }
}

/** Crisp geometric QR-scan frame icon (avoids adding material-icons-extended to sharedUi). */
@Composable
fun QrScanIcon(
    tint: Color,
    modifier: Modifier = Modifier.size(16.dp),
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = 1.6.dp.toPx()
        val c = w * 0.28f
        val p = w * 0.12f
        val stroke = Stroke(width = s, cap = StrokeCap.Square, join = StrokeJoin.Miter)
        val corners = Path().apply {
            moveTo(p, p + c); lineTo(p, p); lineTo(p + c, p)
            moveTo(w - p - c, p); lineTo(w - p, p); lineTo(w - p, p + c)
            moveTo(p, h - p - c); lineTo(p, h - p); lineTo(p + c, h - p)
            moveTo(w - p - c, h - p); lineTo(w - p, h - p); lineTo(w - p, h - p - c)
        }
        drawPath(corners, color = tint, style = stroke)
        val m = w * 0.14f
        drawRect(tint, topLeft = Offset(w * 0.30f, h * 0.30f), size = Size(m, m))
        drawRect(tint, topLeft = Offset(w * 0.56f, h * 0.30f), size = Size(m, m))
        drawRect(tint, topLeft = Offset(w * 0.30f, h * 0.56f), size = Size(m, m))
        drawRect(tint, topLeft = Offset(w * 0.56f, h * 0.56f), size = Size(m * 0.65f, m * 0.65f))
    }
}

/** Crisp sidebar-panel icon matching Desktop DSH & V6.7 prototype. */
@Composable
fun SidebarPanelIcon(
    tint: Color,
    modifier: Modifier = Modifier.size(18.dp),
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = 1.5.dp.toPx()
        val p = w * 0.14f
        val stroke = Stroke(width = s, cap = StrokeCap.Square, join = StrokeJoin.Miter)
        drawRect(
            color = tint,
            topLeft = Offset(p, p + h * 0.04f),
            size = Size(w - p * 2f, h - (p + h * 0.04f) * 2f),
            style = stroke,
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.38f, p + h * 0.04f),
            end = Offset(w * 0.38f, h - p - h * 0.04f),
            strokeWidth = s,
        )
    }
}

/** Crisp circular restart icon for host cards. */
@Composable
fun RestartIcon(
    tint: Color,
    modifier: Modifier = Modifier.size(13.dp),
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = 1.5.dp.toPx()
        val pad = w * 0.18f
        drawArc(
            color = tint,
            startAngle = -35f,
            sweepAngle = 295f,
            useCenter = false,
            topLeft = Offset(pad, pad),
            size = Size(w - pad * 2f, h - pad * 2f),
            style = Stroke(width = s, cap = StrokeCap.Round),
        )
        val ax = w * 0.80f
        val ay = h * 0.34f
        val arrow = Path().apply {
            moveTo(ax, ay - h * 0.18f)
            lineTo(ax, ay)
            lineTo(ax - w * 0.18f, ay)
        }
        drawPath(arrow, color = tint, style = Stroke(width = s, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}
