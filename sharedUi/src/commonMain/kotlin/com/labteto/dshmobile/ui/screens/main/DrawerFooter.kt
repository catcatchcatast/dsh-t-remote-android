package com.labteto.dshmobile.ui.screens.main

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.labteto.dshmobile.shared.resources.Res
import com.labteto.dshmobile.shared.resources.chatlist_new_session
import com.labteto.dshmobile.ui.components.DsIcons
import com.labteto.dshmobile.ui.components.QrScanIcon
import com.labteto.dshmobile.ui.components.clickable
import com.labteto.dshmobile.ui.components.prtsTopCatchlight
import com.labteto.dshmobile.ui.components.prtsTopSpecularBeam
import com.labteto.dshmobile.ui.theme.DsShapes
import com.labteto.dshmobile.ui.theme.DsTheme
import com.labteto.dshmobile.ui.theme.DsType
import org.jetbrains.compose.resources.stringResource

/**
 * Floating frosted PRTS / Rhine bottom dock: sharp glass "+ 新会话" bar + 45° chamfered "扫码" CTA.
 */
@Composable
internal fun StartTaskBar(
    hostName: String,
    onClick: () -> Unit,
    compact: Boolean = false,
    onQrScan: (() -> Unit)? = null,
) {
    val colors = DsTheme.colors
    val isDark = DsTheme.isDark
    val barHeight = if (compact) 36.dp else 38.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.sidebar)
            .drawBehind {
                drawLine(colors.borderL1, Offset(0f, 0.5f), Offset(size.width, 0.5f), strokeWidth = 1.dp.toPx())
            }
            .prtsTopSpecularBeam(colors.accent)
            .padding(horizontal = 12.dp, vertical = if (compact) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Glass "+ 新会话" button showing the target host on the right
        Row(
            modifier = Modifier
                .weight(1f)
                .height(barHeight)
                .clip(DsShapes.row)
                .background(colors.bgLayer2)
                .border(1.dp, colors.borderL2, DsShapes.row)
                .prtsTopCatchlight(isDark)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                DsIcons.Add,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(16.dp),
            )
            Text(
                text = stringResource(Res.string.chatlist_new_session),
                style = DsType.small13Strong.copy(fontSize = 12.5.sp),
                color = colors.labelPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.weight(1f))
            Text(
                text = hostName,
                style = DsType.mono12.copy(fontSize = 11.sp),
                color = colors.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        // 45°-chamfered primary QR Scan CTA (HTML .g-cta: translucent cyan glass in Dark, vivid orange in Light)
        if (onQrScan != null) {
            val ctaFill = if (isDark) colors.accent.copy(alpha = 0.20f) else colors.accent
            val ctaInk = if (isDark) colors.accentHover else colors.onAccent
            Row(
                modifier = Modifier
                    .height(barHeight)
                    .clip(DsShapes.ctaChamfer)
                    .background(ctaFill)
                    .then(if (isDark) Modifier.border(1.dp, colors.accentBorder, DsShapes.ctaChamfer) else Modifier)
                    .clickable(role = Role.Button, onClick = onQrScan)
                    .padding(horizontal = 13.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                QrScanIcon(tint = ctaInk, modifier = Modifier.size(15.dp))
                Text(
                    text = "扫码",
                    style = DsType.caption11.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                    color = ctaInk,
                    maxLines = 1,
                )
            }
        }
    }
}
