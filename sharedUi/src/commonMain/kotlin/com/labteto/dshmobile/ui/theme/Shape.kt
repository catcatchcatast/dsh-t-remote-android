package com.labteto.dshmobile.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Density-accurate PRTS / Rhine 45-degree top-right chamfered rectangle shape. */
fun chamferCutShape(cut: Dp = 8.dp): Shape = object : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val c = with(density) { cut.toPx() }.coerceAtMost(minOf(size.width, size.height) * 0.45f)
        val path = Path().apply {
            if (layoutDirection == LayoutDirection.Rtl) {
                moveTo(c, 0f)
                lineTo(size.width, 0f)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                lineTo(0f, c)
                close()
            } else {
                moveTo(0f, 0f)
                lineTo(size.width - c, 0f)
                lineTo(size.width, c)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
            }
        }
        return Outline.Generic(path)
    }
}

object DsShapes {
    /** Sharp PRTS architectural corner for interactive controls (2dp). */
    val control = RoundedCornerShape(2.dp)

    /** Design `.btn`. Same as [control]. */
    val buttonCapsule = control

    /** Primary CTA with PRTS 45-degree top-right chamfer. */
    val ctaChamfer: Shape = chamferCutShape(8.dp)

    /** Compact warning / status tag with 45-degree top-right chamfer. */
    val tagChamfer: Shape = chamferCutShape(4.dp)

    /** Design `.btn.lg`: sharp 2dp call-to-action. */
    val buttonLarge = RoundedCornerShape(2.dp)

    /** Legacy alias of [control]. */
    val buttonSmall = control

    /** The corner of one segment inside a segmented rail. */
    val SegmentRadius = 1.dp
    val segment = RoundedCornerShape(SegmentRadius)

    /** Chat containers: sharp 2dp architectural geometry. */
    val bubble = RoundedCornerShape(2.dp)
    val bubbleUser = RoundedCornerShape(2.dp)
    val bubbleAgent = RoundedCornerShape(2.dp)

    /** Composer card: sharp 2dp. */
    val composer = RoundedCornerShape(2.dp)

    /** Approval / question / plan cards: sharp 2dp. */
    val approvalCard = RoundedCornerShape(2.dp)

    /** Sheets: crisp architectural top edge (2dp). */
    val sheet = RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp, bottomStart = 0.dp, bottomEnd = 0.dp)

    val dialog = RoundedCornerShape(2.dp)
    val menu = RoundedCornerShape(2.dp)
    val toast = RoundedCornerShape(2.dp)
    val tooltip = RoundedCornerShape(2.dp)

    /** Cards and code blocks. */
    val block = RoundedCornerShape(2.dp)
    val code = RoundedCornerShape(2.dp)

    /** Non-interactive tags: 1dp. */
    val chip = RoundedCornerShape(1.dp)

    /** Compact labels and filters: 2dp architectural tabs. */
    val pill = RoundedCornerShape(2.dp)
    val pillFull = RoundedCornerShape(2.dp)

    /** A list row's hover, press and selection fill. */
    val row = RoundedCornerShape(2.dp)
    val cube = RoundedCornerShape(2.dp)
}

/**
 * Control heights and hit targets. See the role table on [DsShapes].
 *
 * These are the *drawn* heights. The touch target is separate and never smaller than
 * [touchTarget]; a control drawn shorter than that is wrapped, not enlarged.
 */
object DsSizes {
    /** Minimum touch target for anything tappable. */
    val touchTarget = 48.dp

    /** Text and search inputs, a segmented rail's outer height, and a bordered icon button beside them. */
    val field = 48.dp

    /** Ordinary button. */
    val button = 44.dp

    /** The full-width call-to-action. */
    val buttonLarge = 52.dp

    /** Inline button inside a row or card. */
    val buttonCompact = 36.dp

    /** Filter chip and tab button: drawn at 36dp, hit area 48dp. */
    val chip = 36.dp

    /** A tappable chip in a dense row (the chat title row's preset and subagent triggers): drawn 28dp, hit area 48dp. */
    val chipCompact = 28.dp

    /** Status tag or count badge. */
    val tag = 24.dp

    /** The top bar row. */
    val topBar = 52.dp
}

val DsMaterialShapes = Shapes(
    extraSmall = DsShapes.chip,
    small = DsShapes.menu,
    medium = DsShapes.code,
    large = DsShapes.composer,
    extraLarge = DsShapes.dialog,
)
