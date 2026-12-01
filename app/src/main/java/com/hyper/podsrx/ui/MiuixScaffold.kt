@file:OptIn(top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi::class)

package com.hyper.podsrx.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.rememberStrings
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassTopAppBar
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

internal val LocalMiuixPageBackdrop = staticCompositionLocalOf<LayerBackdrop?> { null }

/** Each retained page owns its title, scroll physics, insets and backdrop. */
@Composable
internal fun MiuixPageScaffold(
    title: String,
    onBack: () -> Unit,
    onMore: (() -> Unit)? = null,
    startsWithHeading: Boolean = false,
    overlay: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    val strings = rememberStrings()
    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    val window = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val windowWidth = with(density) { window.width.toDp() }
    val windowHeight = with(density) { window.height.toDp() }
    val compactAppBar = windowWidth >= 600.dp || windowHeight < 480.dp
    val centered = ((windowWidth - 800.dp) / 2).coerceAtLeast(0.dp)
    val backdrop = if (isRuntimeShaderSupported()) {
        rememberLayerBackdrop(backgroundColor = MiuixTheme.colorScheme.surface)
    } else null
    val onOverscroll = remember(scrollBehavior) { { offset: Float -> scrollBehavior.state.overscrollOffset = offset } }
    CompositionLocalProvider(LocalMiuixPageBackdrop provides backdrop) {
        Scaffold(
            topBar = {
                GlassTopAppBar(
                    title = title,
                    expandable = !compactAppBar,
                    backdrop = backdrop,
                    progressiveBlur = backdrop != null,
                    scrollBehavior = scrollBehavior,
                    navigationIcon = { NavigationButton(strings(R.string.back), true, onBack) },
                    actions = { onMore?.let { NavigationButton(strings(R.string.more_settings), false, it) } },
                )
            },
        ) { padding ->
            val listPadding = remember(centered, padding) {
                object : PaddingValues {
                    override fun calculateLeftPadding(layoutDirection: LayoutDirection) =
                        maxOf(centered, padding.calculateLeftPadding(layoutDirection))
                    override fun calculateRightPadding(layoutDirection: LayoutDirection) =
                        maxOf(centered, padding.calculateRightPadding(layoutDirection))
                    override fun calculateTopPadding() = padding.calculateTopPadding()
                    override fun calculateBottomPadding() = padding.calculateBottomPadding() + 12.dp
                }
            }
            Box(Modifier.fillMaxSize()) {
                Box(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().consumeWindowInsets(padding)
                            .scrollEndHaptic().overScrollVertical(onOffsetChanged = onOverscroll)
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        contentPadding = listPadding,
                    ) {
                        if (!startsWithHeading) item("page-top-spacing") { Spacer(Modifier.height(12.dp)) }
                        content()
                    }
                    VerticalScrollBar(
                        adapter = rememberScrollBarAdapter(listState),
                        modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                        trackPadding = padding,
                        topAppBarScrollBehavior = scrollBehavior,
                    )
                }
                overlay()
            }
        }
    }
}

internal fun LazyListScope.miuixHeader(key: String, title: String) {
    item(key, contentType = "heading") { SmallTitle(title, Modifier.animateItem().semantics { heading() }) }
}

/** Composite widgets keep their own native card; this helper owns only outer page spacing. */
internal fun LazyListScope.miuixItem(key: String, content: @Composable () -> Unit) {
    item(key) { Box(Modifier.animateItem().fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp)) { content() } }
}

internal fun LazyListScope.miuixFootnote(key: String, text: String) {
    if (text.isBlank()) return
    item(key, contentType = "footnote") {
        Text(text, style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceSecondary,
            modifier = Modifier.animateItem().padding(horizontal = 28.dp).padding(bottom = 12.dp))
    }
}

/** Dynamic preference groups remain independently lazy while sharing one squircle outline. */
internal fun <T> LazyListScope.miuixGroupedItems(
    keyPrefix: String,
    items: List<T>,
    title: String? = null,
    itemKey: (T) -> Any = { it.toString() },
    itemContent: @Composable (T) -> Unit,
) {
    if (items.isEmpty()) return
    title?.let { miuixHeader(keyPrefix + ".title", it) }
    itemsIndexed(items = items, key = { _, row -> keyPrefix + "." + itemKey(row) },
        contentType = { _, _ -> "preference" }) { index, row ->
        val first = index == 0
        val last = index == items.lastIndex
        val color = MiuixTheme.colorScheme.surfaceContainer
        val segment = if (first || last) Modifier.squircleSurface(
            color = color,
            topStart = if (first) 16.dp else 0.dp,
            topEnd = if (first) 16.dp else 0.dp,
            bottomStart = if (last) 16.dp else 0.dp,
            bottomEnd = if (last) 16.dp else 0.dp,
        ) else Modifier.background(color)
        val seam = if (!last && color.alpha == 1f) Modifier.drawBehind {
            // Cover the shared edge when navigation scales the page's render layer.
            drawRect(color, Offset(0f, (size.height - 2f).coerceAtLeast(0f)), Size(size.width, 4f))
        } else Modifier
        CompositionLocalProvider(LocalContentColor provides MiuixTheme.colorScheme.onSurfaceContainer) {
            Box(Modifier.animateItem().fillMaxWidth().padding(horizontal = 12.dp)
                .padding(bottom = if (last) 6.dp else 0.dp).then(seam).then(segment)) { itemContent(row) }
        }
    }
}
