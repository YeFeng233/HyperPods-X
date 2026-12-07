package com.hyper.podsrx.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hyper.podsrx.R
import com.hyper.podsrx.device.*
import com.hyper.podsrx.hook.HubWire
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.rememberStrings
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Clear
import top.yukonga.miuix.kmp.symbol.rememberSymbolPainter
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.nav.core.NavBackStack
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.navBackStackOf
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.gesture.PredictiveBackHandler

private data class MiuixSettingsRoute(val page: String) : NavKey

@Composable
internal fun MiuixSettingsScreen(
    externalSettings: Boolean,
    initialPage: String? = null,
    onConnect: () -> Unit,
    onOverlay: () -> Unit,
    onSystemBluetooth: () -> Unit,
    onFinish: () -> Unit,
) {
    val strings = rememberStrings()
    val state by DeviceRepository.state.collectAsStateWithLifecycle()
    var confirmedControls by remember(state.address, state.running) { mutableStateOf<Map<Int, List<Int>>>(emptyMap()) }
    var confirmedEqualizer by remember(state.address, state.running) { mutableStateOf<List<Int>?>(null) }
    SideEffect {
        if (state.running) {
            if (state.controls.isNotEmpty()) confirmedControls = confirmedControls + state.controls
            state.equalizer?.let { confirmedEqualizer = it }
        }
    }
    val retainingReadback = state.running && state.pending.isNotEmpty()
    val visibleControls = if (retainingReadback) confirmedControls + state.controls else state.controls
    val cachedEqualizer = retainingReadback && state.equalizer == null && confirmedEqualizer != null
    val displayState = if (retainingReadback) state.copy(
        controls = visibleControls,
        equalizer = state.equalizer ?: confirmedEqualizer,
        pending = state.pending + (visibleControls.keys - state.controls.keys) +
            if (cachedEqualizer) setOf(DeviceRepository.EQ_COMMAND) else emptySet(),
    ) else state
    val currentDisplayState = rememberUpdatedState(displayState)
    val context = LocalContext.current
    val volumeController = remember(context) { MediaVolumeController(context) }
    val volume by volumeController.state.collectAsStateWithLifecycle()
    DisposableEffect(volumeController) { onDispose { volumeController.close() } }
    val view = LocalView.current
    DisposableEffect(view, state.spatial.calibrationMode) {
        val previous = view.keepScreenOn
        view.keepScreenOn = state.spatial.calibrationMode
        onDispose { view.keepScreenOn = previous }
    }
    val backStack = rememberSaveable(
        saver = listSaver<NavBackStack, String>(
            save = { stack -> stack.map { (it as MiuixSettingsRoute).page } },
            restore = { routes -> navBackStackOf(*routes.map(::MiuixSettingsRoute).toTypedArray()) },
        ),
    ) {
        navBackStackOf(MiuixSettingsRoute(SettingsPage.DEVICE.route)).apply {
            SettingsCatalog.initialPage(initialPage)?.takeIf { it != SettingsPage.DEVICE }?.let { add(MiuixSettingsRoute(it.route)) }
        }
    }
    val nameValue = rememberSaveable(state.address, saver = TextFieldState.Saver) {
        TextFieldState(initialText = state.displayName, initialSelection = TextRange(state.displayName.length))
    }
    var nameError by rememberSaveable(state.address) { mutableStateOf<Int?>(null) }
    LaunchedEffect(nameValue) {
        snapshotFlow { nameValue.text.toString() }.drop(1).collect { nameError = null }
    }
    var savingName by remember { mutableStateOf(false) }
    val nameScope = rememberCoroutineScope()
    var actionError by remember { mutableStateOf<String?>(null) }
    var observedMessage by remember { mutableLongStateOf(state.messageRevision) }
    LaunchedEffect(state.messageRevision, strings) {
        if (state.messageRevision != observedMessage) {
            observedMessage = state.messageRevision
            SettingsCatalog.actionFailureMessage(state, strings)?.let { actionError = it }
        }
    }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val navigate: (String) -> Unit = { destination ->
        val route = MiuixSettingsRoute(destination)
        if (backStack.lastOrNull() != route) {
            if (destination == SettingsPage.NAME.route) {
                nameValue.setTextAndPlaceCursorAtEnd(state.displayName)
                nameError = null
            }
            backStack.add(route)
        }
    }
    val leavePage: () -> Unit = {
        focusManager.clearFocus()
        keyboard?.hide()
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex) else onFinish()
    }
    fun saveName(fromBack: Boolean) {
        if (savingName) return
        val cleaned = nameValue.text.toString().trim()
        when {
            cleaned.isEmpty() -> if (fromBack) leavePage() else nameError = R.string.enter_name
            cleaned.length > HubWire.MAX_ALIAS_LENGTH -> if (fromBack) leavePage() else nameError = R.string.name_length_limit
            cleaned == state.displayName -> leavePage()
            else -> {
                savingName = true
                nameScope.launch {
                    try {
                        if (DeviceRepository.rename(cleaned)) leavePage()
                        else nameError = R.string.rename_failed_retry
                    } finally {
                        savingName = false
                    }
                }
            }
        }
    }
    val back: () -> Unit = {
        if (backStack.lastOrNull() == MiuixSettingsRoute(SettingsPage.NAME.route) && nameError == null) saveName(true)
        else if (!savingName) leavePage()
    }
    val finishName: () -> Unit = { saveName(false) }
    BackHandler(enabled = backStack.size == 1, onBack = back)
    val cornerRadius = rememberNavSystemCornerRadius()
    val pageSurface = MiuixTheme.colorScheme.surface
    val effects = remember(cornerRadius, pageSurface) {
        NavDisplayEffects(cornerClipRadius = cornerRadius, dimAmount = 0.5f, backdropColor = pageSurface)
    }
    MiuixListeningIntentHost(displayState) {
        NavDisplay(
            backStack = backStack,
            modifier = Modifier.fillMaxSize(),
            onBack = back,
            effects = effects,
        ) {
            entry<MiuixSettingsRoute>(contentKey = { it.page }) { route ->
                val page = route.page
                val entryState = currentDisplayState.value
                if (page == SettingsPage.NAME.route) {
                    // NavDisplay commits its preview by popping synchronously. A device rename can
                    // fail, so keep the editor in place until the command has succeeded.
                    val draftChanged = nameValue.text.toString().trim() != entryState.displayName
                    PredictiveBackHandler(
                        enabled = backStack.lastOrNull() == route && (savingName || (draftChanged && nameError == null)),
                        onProgress = { events -> events.collect {} },
                        onCommit = back,
                        onCancel = {},
                    )
                }
                LaunchedEffect(page) {
                    if (page == SettingsPage.SPATIAL.route) DeviceRepository.spatialRefresh()
                }
                DisposableEffect(page) {
                    onDispose { if (page == SettingsPage.SPATIAL.route) DeviceRepository.spatialCancelCalibration() }
                }
                val overlay: @Composable () -> Unit = {
                    if (backStack.lastOrNull() == route) {
                        GlassDialog(
                            show = actionError != null,
                            backdrop = LocalMiuixPageBackdrop.current,
                            title = strings(R.string.action_failed),
                            summary = actionError,
                            onDismissRequest = { actionError = null },
                        ) {
                            GlassDialogButton(
                                onClick = { actionError = null }, role = GlassDialogButtonRole.Primary,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(strings(R.string.ok), style = MiuixTheme.textStyles.button) }
                        }
                    }
                }
                if (page == SettingsPage.ABOUT.route) {
                    MiuixAboutPage(
                        state = entryState,
                        onBack = back,
                        onLicenses = { navigate(SettingsPage.LICENSES.route) },
                        onLinkError = { actionError = it },
                        overlay = overlay,
                    )
                    return@entry
                }
                MiuixPageScaffold(
                    title = SettingsCatalog.title(page, entryState, strings),
                    onBack = back,
                    onMore = if (page == SettingsPage.DEVICE.route) ({ navigate(SettingsPage.MODULE.route) }) else null,
                    overlay = overlay,
                    startsWithHeading = when (page) {
                        "controls" -> SettingsCatalog.gesturePresenceIds.any { it in entryState.controls }
                        "accessibility" -> SettingsCatalog.accessibilityPresenceIds.any { it in entryState.controls }
                        else -> page in setOf("spatial", "equalizer", "battery", "module", "diagnostics", "licenses")
                    },
                ) {
                    when (page) {
                        SettingsPage.DEVICE.route -> miuixDevicePage(entryState, volume,
                            volumeController::setFraction, volumeController::refresh, onConnect, navigate, strings)
                        SettingsPage.NAME.route -> miuixItem("name.editor") {
                            Column {
                                MiuixNameEditor(nameValue, nameError?.let { strings(it) }, savingName, finishName)
                                if (nameError == R.string.rename_failed_retry && !savingName) {
                                    TextButton(strings(R.string.system_bluetooth_settings), { onSystemBluetooth(); leavePage() },
                                        Modifier.fillMaxWidth())
                                }
                            }
                        }
                        else -> miuixSettingsPageContent(page, entryState, onConnect, onOverlay, onSystemBluetooth, navigate, strings)
                    }
                    if (page in setOf("module", "connection", "diagnostics")) {
                        miuixFootnote("page.message", entryState.message)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.miuixDevicePage(
    state: PodsState,
    volume: MediaVolumeState,
    onVolumeChange: (Float) -> Unit,
    onVolumeFinished: () -> Unit,
    onConnect: () -> Unit,
    navigate: (String) -> Unit,
    strings: Strings,
) {
    miuixItem("device.product") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.miuix_airpods_open_case), state.headset.name, contentScale = ContentScale.Fit,
                modifier = Modifier.size(266.dp))
        }
    }
    miuixItem("device.batteries") { MiuixBatteryCard(state) }
    miuixGroupedItems("device.name", listOf(Unit)) {
        RowItem(strings(R.string.name), value = state.displayName,
            enabled = state.address.isNotBlank() && DeviceRepository.permissionsGranted()) { navigate(SettingsPage.NAME.route) }
    }
    miuixHeader("device.listening.title", "聆听模式")
    miuixItem("device.listening") { ListeningControls(state) }
    miuixHeader("device.volume.title", "音量")
    miuixItem("device.volume") {
        SettingsCard {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                Slider(
                    value = volume.fraction, onValueChange = onVolumeChange, enabled = volume.maximum > 0,
                    onValueChangeFinished = onVolumeFinished,
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "音量" },
                )
            }
        }
    }
    miuixGroupedItems("device.features", SettingsCatalog.rootFeatureLinks, itemKey = { it.page.route }) { link ->
        RowItem(SettingsCatalog.title(link.page.route, state, strings)) { navigate(link.page.route) }
    }
    miuixGroupedItems("device.battery", listOf(SettingsCatalog.batteryLink), itemKey = { it.page.route }) { link ->
        RowItem(SettingsCatalog.title(link.page.route, state, strings)) { navigate(link.page.route) }
    }
    if (!state.running) miuixGroupedItems("device.connection", listOf(Unit)) {
        RowItem("连接 AirPods") { navigate(SettingsPage.CONNECTION.route); onConnect() }
    }
    miuixGroupedItems("device.information", listOf("model", "number", "firmware"), title = "关于") { row ->
        when (row) {
            "model" -> InfoRow("型号名称", state.headset.name)
            "number" -> InfoRow("型号号码", state.model.ifBlank { "—" })
            else -> InfoRow("版本", state.firmware.ifBlank { "—" })
        }
    }
    miuixGroupedItems("device.settings", SettingsCatalog.rootSettingsLinks, itemKey = { it.page.route }) { link ->
        val title = if (link.page == SettingsPage.ABOUT) strings(R.string.about_hyperpods)
            else SettingsCatalog.title(link.page.route, state, strings)
        RowItem(title) { navigate(link.page.route) }
    }
}

@Composable
private fun MiuixBatteryCard(state: PodsState) {
    val strings = rememberStrings()
    val cellHeight = with(LocalDensity.current) { 20.sp.toDp() }.coerceAtLeast(21.dp)
    SettingsCard {
        Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(4 to "左", 2 to "右", 8 to "充电盒").forEachIndexed { index, (id, label) ->
                if (index > 0) Box(Modifier.width(.5.dp).height(cellHeight * 3).background(MiuixTheme.colorScheme.dividerLine))
                val battery = batteryPresentation(state.batteries[id], strings)
                Column(Modifier.weight(1f).clearAndSetSemantics {
                    contentDescription = label + "，" + battery.label + if (battery.note.isBlank()) "" else "，" + battery.note
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.fillMaxWidth().height(cellHeight), contentAlignment = Alignment.Center) {
                        Text(label, fontSize = 15.sp, lineHeight = 20.sp, maxLines = 1)
                    }
                    Box(Modifier.fillMaxWidth().height(cellHeight), contentAlignment = Alignment.Center) {
                        Text(battery.label, fontSize = 12.sp, lineHeight = 20.sp, maxLines = 1,
                            color = MiuixTheme.colorScheme.onSurfaceSecondary)
                    }
                    Box(Modifier.fillMaxWidth().height(cellHeight), contentAlignment = Alignment.Center) {
                        BatteryGlyph(battery)
                    }
                }
            }
        }
    }
}

@Composable
private fun MiuixNameEditor(
    value: TextFieldState,
    error: String?,
    saving: Boolean,
    onDone: () -> Unit,
) {
    val strings = rememberStrings()
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    Column {
        GlassTextField(state = value, modifier = Modifier.fillMaxWidth().focusRequester(focus),
            label = strings(R.string.name), lineLimits = TextFieldLineLimits.SingleLine, enabled = !saving,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            onKeyboardAction = { onDone() },
            trailingIcon = {
                if (!saving && value.text.isNotEmpty()) IconButton(onClick = {
                    value.clearText()
                    focus.requestFocus()
                }) { Icon(rememberSymbolPainter(MiuixIcons.Symbol.Clear), "清除文本", Modifier.size(24.dp)) }
            })
        error?.let {
            Text(it, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceSecondary,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        }
    }
    LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
}
