package com.labteto.dshmobile.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType

/**
 * Sharp PRTS / Rhine frosted rectangular switch (HTML `.g-tog` / `.g-tog-knob`):
 * 40×22dp sharp 1dp-radius track with translucent accent fill + border and a 16×16dp sliding square knob.
 */
@Composable
fun DsSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val haptics = rememberDsHaptics()
    val interaction = androidx.compose.runtime.remember { MutableInteractionSource() }
    val track by animateColorAsState(
        targetValue = when {
            !enabled -> colors.bgLayer2
            checked -> colors.accent.copy(alpha = if (isDark) 0.18f else 0.12f)
            else -> colors.bgLayer2
        },
        animationSpec = DsAnimationsToggle.color,
        label = "switchTrack",
    )
    val trackBorder by animateColorAsState(
        targetValue = when {
            !enabled -> colors.borderL1
            checked -> colors.accentBorder
            else -> colors.borderL2
        },
        animationSpec = DsAnimationsToggle.color,
        label = "switchBorder",
    )
    val knob by animateColorAsState(
        targetValue = when {
            !enabled -> colors.labelDimmed
            checked -> colors.accent
            else -> colors.labelTertiary
        },
        animationSpec = DsAnimationsToggle.color,
        label = "switchKnob",
    )
    val offset by animateDpAsState(
        targetValue = if (checked) 18.dp else 0.dp,
        animationSpec = DsAnimationsToggle.thumb,
        label = "switchOffset",
    )
    Box(
        modifier = modifier
            .width(40.dp)
            .height(22.dp)
            .clip(DsShapes.chip)
            .background(track)
            .border(1.dp, trackBorder, DsShapes.chip)
            .then(
                if (onCheckedChange != null) {
                    Modifier.handCursor(enabled).toggleable(
                        value = checked,
                        enabled = enabled,
                        role = Role.Switch,
                        interactionSource = interaction,
                        indication = null,
                        onValueChange = {
                            haptics.toggle(it)
                            onCheckedChange(it)
                        },
                    )
                } else {
                    Modifier
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .padding(3.dp)
                .offset(x = offset)
                .size(16.dp)
                .clip(DsShapes.chip)
                .background(knob),
        )
    }
}

private object DsAnimationsToggle {
    /** Knob travel — the kit's `cubic-bezier(.3,1.4,.5,1)` overshoot, expressed as a spring. */
    val thumb = spring<androidx.compose.ui.unit.Dp>(
        dampingRatio = 0.72f,
        stiffness = 900f,
    )
    val color = androidx.compose.animation.core.tween<androidx.compose.ui.graphics.Color>(200)
}

/**
 * A labelled on/off row: name (with optional [hint]) on the left, [DsSwitch] on the right.
 *
 * The whole row is the tap target, not just the switch — a thumb at the far edge of a phone is a
 * poor thing to have to hit, and the label is what people aim at anyway.
 */
@Composable
fun ToggleRow(
    label: String,
    checked: Boolean,
    hint: String? = null,
    enabled: Boolean = true,
    onChange: () -> Unit,
) {
    val colors = DsTheme.colors
    val haptics = rememberDsHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DsShapes.row)
            .heightIn(min = 56.dp)
            .handCursor(enabled)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = {
                    haptics.toggle(!checked)
                    onChange()
                },
            )
            .padding(vertical = DsSpacing.medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = DsType.rowTitle,
                color = if (enabled) colors.labelPrimary else colors.labelTertiary,
            )
            if (hint != null) {
                Text(hint, style = DsType.small13, color = colors.labelTertiary)
            }
        }
        DsSwitch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}
