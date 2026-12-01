package com.hyper.podsrx.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Status colors belong to the native renderer, not the shared settings catalog. */
internal object MiuixStatusColors {
    val charging = Color(0xff55b94c)
    val lowBattery: Color
        @Composable get() = MiuixTheme.colorScheme.error

    /** Native day/night foregrounds with uniform opacity across unselected modes. */
    fun listeningIcon(mode: Int, selected: Boolean, dark: Boolean): Color {
        val foreground = if (selected || dark) Color.White else if (mode == 3) Color.Black else Color(0xff0a0a0a)
        return foreground.copy(alpha = if (selected) 1f else .6f)
    }
}

@Composable
internal fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp), content = content)
}

@Composable
internal fun ToggleRow(title: String, subtitle: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    SwitchPreference(title = title, summary = subtitle.takeIf(String::isNotBlank),
        checked = checked, enabled = enabled, onCheckedChange = onChange)
}

@Composable
internal fun RowItem(title: String, subtitle: String = "", enabled: Boolean = true, value: String = "", action: () -> Unit) {
    ArrowPreference(title = title, summary = subtitle.takeIf(String::isNotBlank), enabled = enabled,
        onClick = action, endActions = {
            if (value.isNotBlank()) Text(value, fontSize = MiuixTheme.textStyles.body2.fontSize,
                color = if (enabled) MiuixTheme.colorScheme.onSurfaceVariantActions
                    else MiuixTheme.colorScheme.disabledOnSecondaryVariant,
                textAlign = TextAlign.End, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 160.dp))
        })
}

@Composable
internal fun InfoRow(title: String, value: String) {
    BasicComponent(title = title, endActions = {
        Text(value, fontSize = MiuixTheme.textStyles.body2.fontSize,
            color = MiuixTheme.colorScheme.onSurfaceVariantActions, textAlign = TextAlign.End,
            modifier = Modifier.widthIn(max = 220.dp))
    })
}

@Composable
internal fun Action(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    TextButton(label, onClick, modifier, colors = ButtonDefaults.textButtonColorsPrimary())
}

@Composable
internal fun NavigationButton(label: String, back: Boolean, onClick: () -> Unit) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    GlassIconButton(onClick = onClick) {
        Icon(
            painter = rememberSymbolPainter(if (back) MiuixIcons.Symbol.ChevronBackward else MiuixIcons.Symbol.More),
            contentDescription = label,
            modifier = Modifier.size(28.dp).graphicsLayer { scaleX = if (back && rtl) -1f else 1f },
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

private val batterySymbols by lazy {
    with(MiuixIcons.Symbol) {
        listOf(
            BatteryNew10Normal to BatteryNew10Charging,
            BatteryNew20Normal to BatteryNew20Charging,
            BatteryNew30Normal to BatteryNew30Charging,
            BatteryNew40Normal to BatteryNew40Charging,
            BatteryNew50Normal to BatteryNew50Charging,
            BatteryNew60Normal to BatteryNew60Charging,
            BatteryNew70Normal to BatteryNew70Charging,
            BatteryNew80Normal to BatteryNew80Charging,
            BatteryNew90Normal to BatteryNew90Charging,
            BatteryNew100Normal to BatteryNew100Charging,
        )
    }
}

@Composable
internal fun BatteryGlyph(battery: BatteryPresentation) {
    val slot = Modifier.size(26.dp, 16.dp).clearAndSetSemantics {}
    val level = battery.level
    if (level == null) {
        Spacer(slot)
        return
    }
    val (normal, charging) = batterySymbols[(level.coerceIn(1, 100) - 1) / 10]
    val symbol = if (battery.charging) charging else normal
    val painter = rememberSymbolPainter(symbol)
    val tint = when {
        battery.charging -> MiuixStatusColors.charging
        level <= 20 -> MiuixStatusColors.lowBattery
        else -> MiuixTheme.colorScheme.onSurfaceSecondary
    }
    val filter = remember(tint) { ColorFilter.tint(tint) }
    Canvas(slot) {
        // HyperOS Symbols uses 1000 units per em. The battery contours span x=125..1894;
        // their vertical ink centers are 375 (normal) and 378 (charging) at Regular weight.
        val unit = 13.dp.toPx() / 1000f
        val inkCenterY = if (battery.charging) 378f else 375f
        val viewport = Size(symbol.advanceWidth * unit, symbol.emHeight * unit)
        translate(center.x - 1009.5f * unit, center.y - (symbol.ascent - inkCenterY) * unit) {
            with(painter) { draw(size = viewport, colorFilter = filter) }
        }
    }
}
