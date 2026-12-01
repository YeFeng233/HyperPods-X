package com.hyper.podsrx.ui

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.hyper.podsrx.ui.ios.IosSettingsScreen
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

internal val LocalChangeUiStyle = staticCompositionLocalOf<(UiStyle) -> Unit> {
    error("Settings appearance host is required")
}

@Composable
fun HyperPodsScreen(
    externalSettings: Boolean,
    initialPage: String? = null,
    onConnect: () -> Unit,
    onOverlay: () -> Unit,
    onSystemBluetooth: () -> Unit,
    onFinish: () -> Unit,
) {
    val style by AppearancePreferences.style.collectAsState()
    var entryPage by rememberSaveable { mutableStateOf(initialPage) }
    val logExport = rememberLogExport()
    CompositionLocalProvider(LocalLogExport provides logExport, LocalChangeUiStyle provides { selected ->
        if (selected != style) {
            entryPage = "more"
            AppearancePreferences.setStyle(selected)
        }
    }) {
        key(style.name) {
            if (style == UiStyle.IOS) {
                IosSettingsScreen(externalSettings, entryPage, onConnect, onOverlay, onSystemBluetooth, onFinish)
            } else {
                val theme = remember { ThemeController(ColorSchemeMode.System) }
                MiuixTheme(controller = theme) {
                    MiuixSettingsScreen(externalSettings, entryPage, onConnect, onOverlay, onSystemBluetooth, onFinish)
                }
            }
        }
    }
}
