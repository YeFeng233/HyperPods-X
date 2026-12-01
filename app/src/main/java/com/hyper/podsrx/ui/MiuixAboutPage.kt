// Copyright 2025, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0
// Adapted from the miuix example AboutPage for HyperPods-X.

@file:OptIn(top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi::class)

package com.hyper.podsrx.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hyper.podsrx.BuildConfig
import com.hyper.podsrx.R
import com.hyper.podsrx.device.PodsState
import com.hyper.podsrx.i18n.rememberStrings
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.*
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private const val ProjectUrl = "https://github.com/YeFeng233/HyperPods-X"

@Composable
internal fun MiuixAboutPage(
    state: PodsState,
    onBack: () -> Unit,
    onLicenses: () -> Unit,
    onLinkError: (String) -> Unit,
    overlay: @Composable () -> Unit,
) {
    val strings = rememberStrings()
    val uriHandler = LocalUriHandler.current
    val list = rememberLazyListState()
    val behavior = MiuixScrollBehavior(rememberTopAppBarState())
    val progress by remember(list) {
        derivedStateOf {
            if (list.firstVisibleItemIndex > 0) 1f else {
                val height = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "hero" }?.size ?: 0
                if (height == 0) 0f else (list.firstVisibleItemScrollOffset.toFloat() / height).coerceIn(0f, 1f)
            }
        }
    }
    val showTitle by remember { derivedStateOf { progress >= .45f } }
    val collapsed by remember { derivedStateOf { progress >= 1f } }
    val titleAlpha by animateFloatAsState(if (showTitle) 1f else 0f, tween(200), label = "aboutTitle")
    val surface = MiuixTheme.colorScheme.surface
    val shaderSupported = isRuntimeShaderSupported()
    val pageBackdrop = if (shaderSupported) rememberLayerBackdrop(backgroundColor = surface) else null
    val backgroundBackdrop = if (shaderSupported) rememberLayerBackdrop(backgroundColor = surface) else null
    val onOverscroll = remember(behavior) { { offset: Float -> behavior.state.overscrollOffset = offset } }

    CompositionLocalProvider(LocalMiuixPageBackdrop provides pageBackdrop) {
        Scaffold(
            topBar = {
                GlassTopAppBar(
                    title = strings(R.string.about),
                    isContentScrolled = list.canScrollBackward,
                    expandable = false,
                    backdrop = pageBackdrop,
                    progressiveBlur = collapsed,
                    scrollBehavior = behavior,
                    titleAlpha = { titleAlpha },
                    backgroundAlpha = { if (collapsed) 1f else 0f },
                    navigationIcon = { NavigationButton(strings(R.string.back), true, onBack) },
                )
            },
        ) { padding ->
            Box(Modifier.fillMaxSize()) {
                Box(if (pageBackdrop != null) Modifier.layerBackdrop(pageBackdrop) else Modifier) {
                    MiuixAboutBackground(
                        modifier = if (backgroundBackdrop != null) Modifier.fillMaxSize().layerBackdrop(backgroundBackdrop)
                            else Modifier.fillMaxSize(),
                        alpha = { 1f - progress },
                    )
                    LazyColumn(
                        state = list,
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.fillMaxSize().consumeWindowInsets(padding)
                            .scrollEndHaptic().overScrollVertical(onOffsetChanged = onOverscroll)
                            .nestedScroll(behavior.nestedScrollConnection),
                        contentPadding = padding,
                        overscrollEffect = null,
                    ) {
                        item("hero") {
                            // Keep the artwork fixed while the measured space beneath it scrolls away.
                            Column(Modifier.fillMaxWidth()) {
                                Box(Modifier.fillMaxWidth().graphicsLayer {
                                    translationY = list.firstVisibleItemScrollOffset.toFloat()
                                }) {
                                    AboutHero(backgroundBackdrop, { progress })
                                }
                                Spacer(Modifier.height(126.dp))
                            }
                        }
                        item("cards") {
                            Box(Modifier.widthIn(max = 800.dp).fillMaxWidth()) {
                                Spacer(Modifier.fillParentMaxHeight())
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    GlassCard(Modifier.fillMaxWidth()) {
                                        RowItem(strings(R.string.view_source), value = "GitHub") {
                                            try {
                                                uriHandler.openUri(ProjectUrl)
                                            } catch (_: IllegalArgumentException) {
                                                onLinkError(strings(R.string.no_app_to_open_link))
                                            }
                                        }
                                        RowItem(strings(R.string.open_source_licenses), value = "GPL-3.0-or-later", action = onLicenses)
                                    }
                                    GlassCard(Modifier.fillMaxWidth()) {
                                        InfoRow(strings(R.string.name), state.displayName)
                                        InfoRow(strings(R.string.model), state.model.ifBlank { "—" })
                                        InfoRow(strings(R.string.firmware_version), state.firmware.ifBlank { "—" })
                                    }
                                }
                            }
                        }
                    }
                    VerticalScrollBar(
                        adapter = rememberScrollBarAdapter(list),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        trackPadding = padding,
                        topAppBarScrollBehavior = behavior,
                    )
                }
                overlay()
            }
        }
    }
}

@Composable
private fun AboutHero(backdrop: LayerBackdrop?, progress: () -> Float) {
    val strings = rememberStrings()
    val name = strings(R.string.app_name)
    val version = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
    val isDark = MiuixTheme.colorScheme.background.luminance() < .5f
    val blend = remember(isDark) {
        if (isDark) listOf(
            BlendColorEntry(Color(0xe6a1a1a1), BlurBlendMode.ColorDodge),
            BlendColorEntry(Color(0x4de6e6e6), BlurBlendMode.LinearLight),
            BlendColorEntry(Color(0xff1af500), BlurBlendMode.Lab),
        ) else listOf(
            BlendColorEntry(Color(0xcc4a4a4a), BlurBlendMode.ColorBurn),
            BlendColorEntry(Color(0xff4f4f4f), BlurBlendMode.LinearLight),
            BlendColorEntry(Color(0xff1af200), BlurBlendMode.Lab),
        )
    }
    val visible by remember(progress) { derivedStateOf { progress() < .35f } }
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 92.dp).clearAndSetSemantics {
            if (visible) {
                heading()
                contentDescription = "$name, $version"
            }
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val colors = BlurDefaults.blurColors(blendColors = blend)
        Box(
            modifier = Modifier.fillMaxWidth().height(88.dp).aboutFade(progress, .35f)
                .aboutTexture(backdrop, colors, blurRadius = 200f),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.hyperpods_about_icon),
                contentDescription = null,
                colorFilter = if (backdrop == null) ColorFilter.tint(MiuixTheme.colorScheme.primary) else null,
                modifier = Modifier.size(88.dp),
            )
        }
        Text(
            text = name,
            color = MiuixTheme.colorScheme.onBackground,
            fontWeight = FontWeight.Bold,
            fontSize = 35.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 12.dp, bottom = 5.dp).aboutFade(progress, .20f)
                .aboutTexture(backdrop, colors, blurRadius = 100f),
        )
        Text(
            text = version,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.aboutFade(progress, .05f),
        )
    }
}

private fun Modifier.aboutTexture(backdrop: LayerBackdrop?, colors: BlurColors, blurRadius: Float): Modifier =
    if (backdrop == null) this else textureBlur(
        backdrop = backdrop,
        shape = RoundedCornerShape(16.dp),
        blurRadius = blurRadius,
        colors = colors,
        contentBlendMode = BlendMode.DstIn,
    )

private fun Modifier.aboutFade(progress: () -> Float, start: Float): Modifier = graphicsLayer {
    val fraction = ((progress() - start) / .15f).coerceIn(0f, 1f)
    alpha = 1f - fraction
    scaleX = 1f - .05f * fraction
    scaleY = scaleX
}
