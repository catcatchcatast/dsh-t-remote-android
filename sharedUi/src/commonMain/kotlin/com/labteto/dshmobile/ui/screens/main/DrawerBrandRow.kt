package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.labteto.dshmobile.connection.ConnectionPhase
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.common_offline
import com.labteto.dshmobile.shared.resources.common_search
import com.labteto.dshmobile.shared.resources.settings_title
import com.labteto.dshmobile.ui.components.DsIconButton
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.FeatherIcons
import com.labteto.dshmobile.ui.components.MascotMark
import com.labteto.dshmobile.ui.components.MascotState
import com.labteto.dshmobile.ui.components.PrtsInvertedTag
import com.labteto.dshmobile.ui.components.QrScanIcon
import com.labteto.dshmobile.ui.components.RhineInfinityMark
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsSizes
import com.labteto.dshmobile.ui.theme.DsSpacing
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource

/** How wide the harness pill may grow. */
internal val HarnessPillMaxWidth = 168.dp

/** What the pill draws around its label: 12dp of padding a side, a 7dp dot and the 6dp gaps (and the caret's 14dp when it opens Settings). */
internal val HarnessPillPadding = 12.dp
internal val HarnessPillDot = 7.dp
internal val HarnessPillGap = 6.dp
internal val HarnessPillCaret = 14.dp

/** The mascot beside the wordmark. */
internal val BrandMark = 30.dp

/**
 * How wide the harness pill wants to be for a label that measures [label] wide: the label plus
 * everything drawn around it, never more than [HarnessPillMaxWidth] and never less than a touch target.
 */
internal fun harnessPillNaturalWidth(label: Dp, hasCaret: Boolean): Dp {
    val caret = if (hasCaret) HarnessPillGap + HarnessPillCaret else 0.dp
    val wanted = HarnessPillPadding * 2 + HarnessPillDot + HarnessPillGap + label + caret
    return wanted.coerceIn(DsSizes.touchTarget, HarnessPillMaxWidth)
}

/**
 * Whether the "DSH" wordmark has room on the brand row beside the mascot, the harness pill (at
 * [pill]) and the Settings action ([actionWidth], 0 when there is none), with [gap] between them.
 *
 * The wordmark is the first thing to give way. The mascot already names the app; the pill carries
 * the host's name and its state; and the gear is the only way into Settings from here, so it is
 * never traded for anything. Only when the wordmark would squeeze the pill is it dropped, so a
 * pane that fits everything today (a phone's drawer, the docked list at the normal text size) looks
 * exactly as it did.
 */
internal fun brandShowsWordmark(rowWidth: Dp, wordmark: Dp, pill: Dp, gap: Dp, actionWidth: Dp): Boolean {
    val action = if (actionWidth > 0.dp) gap + actionWidth else 0.dp
    return BrandMark + gap + wordmark + gap + pill + action <= rowWidth
}

/** The harness pill's words: the host's name, or "Offline" when it is not connected. */
@Composable
internal fun harnessPillLabel(name: String, phase: ConnectionPhase): String =
    if (phase == ConnectionPhase.DISCONNECTED) stringResource(Res.string.common_offline) else name

/**
 * The top row of the drawer: the mascot and "DSH", the connected harness, and the Settings gear.
 *
 * The gear is laid out before anything else, so it keeps its 48dp target at the row's end whatever the
 * pane's width and the text size are. It used to be the last child of a plain row, which only gave it
 * what the wordmark and the pill left over: in the docked list of a landscape phone (about 225 to
 * 270dp of content) at a larger text size the pill and the wordmark ate the row and the gear was
 * pushed past the pane's edge. Now the pill takes whatever is left and shortens its label with an
 * ellipsis, and the wordmark drops out first when it would squeeze the pill ([brandShowsWordmark]).
 *
 * [onPill] and [onSettings] are null where the platform has no Settings to open: the pill then only
 * reports, and there is no gear.
 *
 * [pinControl], where the host has a pinnable list, is drawn between the pill and the gear: the
 * pane's own action for keeping the list docked. Its touch target is counted before the wordmark
 * decision, so a pane that fit everything without it drops the wordmark rather than the pin.
 */
@Composable
fun DrawerBrandRow(
    hostName: String,
    phase: ConnectionPhase,
    onPill: (() -> Unit)?,
    onSettings: (() -> Unit)?,
    modifier: Modifier = Modifier,
    pinControl: (@Composable () -> Unit)? = null,
    onlineHostCount: Int? = null,
    totalHostCount: Int? = null,
    onSearch: (() -> Unit)? = null,
    searchOpen: Boolean = false,
    onQrScan: (() -> Unit)? = null,
    moreControl: (@Composable () -> Unit)? = null,
) {
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val pillDisplayLabel = if (totalHostCount != null && totalHostCount > 0 && onlineHostCount != null) {
        "$onlineHostCount/$totalHostCount 在线"
    } else {
        harnessPillLabel(hostName, phase)
    }
    val hasExtraActions = onSearch != null || onQrScan != null || moreControl != null
    val wordmarkStart = 2.dp
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val showWordmark = remember(
            maxWidth,
            pillDisplayLabel,
            onPill != null,
            onSettings != null,
            pinControl != null,
            hasExtraActions,
            density.density,
            density.fontScale,
            measurer,
        ) {
            fun widthOf(text: String, style: TextStyle): Dp = with(density) {
                measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp()
            }
            val pinnedAction = if (pinControl != null) DsSpacing.xsmall + DsSizes.touchTarget else 0.dp
            val extraWidth = (if (onSearch != null) 30.dp else 0.dp) +
                (if (onQrScan != null) 30.dp else 0.dp) +
                (if (moreControl != null) 30.dp else 0.dp)
            val tagWidth = if (hasExtraActions) 32.dp else widthOf("DSH", DsType.large20) + wordmarkStart
            brandShowsWordmark(
                rowWidth = maxWidth,
                wordmark = tagWidth,
                pill = harnessPillNaturalWidth(widthOf(pillDisplayLabel, DsType.small13Strong), hasCaret = onPill != null),
                gap = DsSpacing.xsmall,
                actionWidth = pinnedAction + extraWidth + (if (onSettings != null) DsSizes.touchTarget else 0.dp),
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MascotMark(state = MascotState.Idle, size = if (hasExtraActions) 22.dp else BrandMark)
                HarnessPill(
                    name = hostName,
                    phase = phase,
                    onClick = onPill,
                    labelOverride = if (totalHostCount != null && totalHostCount > 0 && onlineHostCount != null) {
                        pillDisplayLabel
                    } else {
                        null
                    },
                    compact = hasExtraActions,
                )
                if (showWordmark) {
                    if (isDark) {
                        PrtsInvertedTag("DSH")
                    } else {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            RhineInfinityMark(color = colors.accent)
                            PrtsInvertedTag("RL")
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
            }
            if (onSearch != null) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(DsShapes.chip)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(Res.string.common_search),
                            onClick = onSearch,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        FeatherIcons.Search,
                        contentDescription = stringResource(Res.string.common_search),
                        tint = if (searchOpen) colors.accent else colors.labelSecondary,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
            if (onQrScan != null) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(DsShapes.chip)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = "扫码添加主机",
                            onClick = onQrScan,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    QrScanIcon(tint = colors.accent, modifier = Modifier.size(16.dp))
                }
            }
            moreControl?.invoke()
            pinControl?.invoke()
            if (onSettings != null) {
                DsIconButton(
                    icon = DsIcons.SettingsOutlined,
                    contentDescription = stringResource(Res.string.settings_title),
                    onClick = onSettings,
                    tint = colors.labelSecondary,
                    iconSize = 18.dp,
                )
            }
        }
    }
}
