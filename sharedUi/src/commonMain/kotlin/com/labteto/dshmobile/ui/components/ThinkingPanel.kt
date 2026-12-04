package com.labteto.dshmobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import com.labteto.dshmobile.ui.components.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chat_thinking
import com.labteto.dshmobile.shared.resources.chat_thought_process
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource

/** Reasoning stays quiet and compact, independently of how many lines it contains. */
@Composable
fun ThinkingPanel(
    text: String,
    streaming: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: (@Composable () -> Unit)? = null,
    /** First line of the thought, shown beside the title while the row is closed; null shows none. */
    preview: String? = null,
) {
    if (text.isBlank() && !streaming) return
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val haptics = rememberDsHaptics()
    Column(
        Modifier
            .fillMaxWidth()
            .clip(DsShapes.block)
            .background(colors.bgLayer1)
            .border(1.dp, if (streaming) colors.accentBorder else colors.borderL1, DsShapes.block),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 32.dp)
                .clickable(role = Role.Button) {
                    haptics.tap()
                    onToggle()
                }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                FeatherIcons.ChevronRight,
                null,
                Modifier
                    .size(12.dp)
                    .graphicsLayer { rotationZ = if (expanded) 90f else 0f },
                tint = if (streaming) colors.accent else colors.labelTertiary,
            )
            if (streaming) {
                StateDot(StateDotState.Running, size = 5.dp)
            } else {
                Icon(
                    FeatherIcons.Cpu,
                    null,
                    Modifier.size(13.dp),
                    tint = colors.labelTertiary,
                )
            }
            Text(
                stringResource(if (streaming) Res.string.chat_thinking else Res.string.chat_thought_process),
                style = DsType.caption11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                color = colors.labelSecondary,
                maxLines = if (preview == null) Int.MAX_VALUE else 1,
                modifier = if (preview == null) Modifier.weight(1f) else Modifier,
            )
            if (preview != null) {
                Text(
                    preview,
                    style = DsType.caption11,
                    color = colors.labelTertiary,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        if (streaming) {
            PrtsLaserProgressBar()
        }
        if (expanded) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                if (content != null) content() else androidx.compose.foundation.text.selection.SelectionContainer {
                    Text(text.trimEnd(), style = DsType.small13, color = colors.labelTertiary, softWrap = true)
                }
            }
        }
    }
}
