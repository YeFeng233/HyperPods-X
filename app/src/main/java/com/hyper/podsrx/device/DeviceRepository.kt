package com.hyper.podsrx.device

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.hyper.podsrx.R
import com.hyper.podsrx.hook.DiagnosticLog
import com.hyper.podsrx.hook.HeadsetModels
import com.hyper.podsrx.hook.HubBundles
import com.hyper.podsrx.hook.HubWire
import com.hyper.podsrx.hook.LogRedactor
import com.hyper.podsrx.hook.SpatialWire
import com.hyper.podsrx.i18n.Strings
import com.hyper.podsrx.i18n.UiText
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text
import com.hyper.podsrx.protocol.Battery
import com.hyper.podsrx.protocol.BatteryLedger
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.Reading
import com.hyper.podsrx.protocol.SmartRoutingSnapshot
import com.hyper.podsrx.protocol.WearState
import com.hyper.podsrx.protocol.content
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

data class ConversationState(
    val description: UiText = text(R.string.conversation_experimental_wait),
    val mode: String = "tracks",
    val active: Boolean = false,
    val ducking: Boolean = false,
    val events: Long = 0,
    val wirePackets: Long = 0,
    val audioSource: Int = -1,
    val starts: Long = 0,
    val ends: Long = 0,
    val subtype: Int = -1,
    val rawStatus: Int = -1,
    val eventTime: Long = 0,
    val session: Long = 0,
    val mediaRequests: Long = 0,
    val mediaReleases: Long = 0,
    val players: Int = 0,
    val mediaPhase: String = "idle",
    val mediaStatus: String = "",
    val mediaSession: Long = 0,
    val playbackStopsWhileHeld: Long = 0,
    val eventReceivedAt: Long = 0,
    val eventQueueLatencyMs: Long = -1,
    val startSubmitLatencyMs: Long = -1,
    val startAckLatencyMs: Long = -1,
    val stopSubmitLatencyMs: Long = -1,
    val stopAckLatencyMs: Long = -1,
    val stopTimingSource: String = ""
) {
    fun diagnostic(strings: Strings) = JSONObject().put("description", description.resolve(strings)).put("mode", mode)
        .put("active", active).put("ducking", ducking).put("events", events)
        .put("wirePackets", wirePackets).put("audioSource", audioSource)
        .put("starts", starts).put("ends", ends).put("subtype", subtype).put("rawStatus", rawStatus)
        .put("eventTime", eventTime).put("session", session)
        .put("mediaRequests", mediaRequests).put("mediaReleases", mediaReleases).put("players", players)
        .put("mediaPhase", mediaPhase).put("mediaStatus", mediaStatus).put("mediaSession", mediaSession)
        .put("playbackStopsWhileHeld", playbackStopsWhileHeld)
        .put("eventReceivedAt", eventReceivedAt).put("eventQueueLatencyMs", eventQueueLatencyMs)
        .put("startSubmitLatencyMs", startSubmitLatencyMs).put("startAckLatencyMs", startAckLatencyMs)
        .put("stopSubmitLatencyMs", stopSubmitLatencyMs).put("stopAckLatencyMs", stopAckLatencyMs)
        .put("stopTimingSource", stopTimingSource)
}

data class PodsState(
    val name: String = "AirPods", val address: String = "", val model: String = "", val firmware: String = "",
    val status: UiText = text(R.string.ready_to_connect), val connected: Boolean = false, val running: Boolean = false,
    val framework: UiText = text(R.string.waiting_module_service), val frameworkApi: Int = 0,
    val batteries: Map<Int, Reading> = emptyMap(), val controls: Map<Int, List<Int>> = emptyMap(),
    val pending: Set<Int> = emptySet(), val message: String = "", val identityReady: Boolean = false,
    @param:StringRes val messageCode: Int = 0, val messageControl: Int? = null,
    val messageText: UiText = text(""), val messageRevision: Long = 0,
    val broadcasts: Int = 0, val trustedBroadcasts: Int = 0, val popupEnabled: Boolean = true,
    val earAutomation: Boolean = false, val lastPacket: Long = 0, val log: List<String> = emptyList()
    ,val equalizer: List<Int>? = null, val proximityCandidates: Int = 0, val identityMatches: Int = 0
    ,val cardStatus: List<Int> = emptyList()
    ,val connectionPopup: Boolean = true
    ,val autoConnect: Boolean = true
    ,val lidOpen:Boolean?=null
    ,val nativePopup:Boolean=true
    ,val nativePopupStatus:UiText=text(R.string.waiting_native_popup)
    ,val batteryAlerts:Boolean=true
    ,val spatial:SpatialState=SpatialState()
    ,val localName:String=""
    ,val wearing:Event.Wearing?=null
    ,val earDetectionStatus: UiText = text(R.string.waiting_wearing_report)
    ,val conversation:ConversationState=ConversationState()
    ,val adaptiveTarget:Int?=null
    ,val controlRefreshUntil:Long=0L
    ,val product:Int=-1
    ,val hub:HubBundles.State?=null
    ,val hubStatus: UiText = text(R.string.hub_disconnected)
    /** Process to component to "" when its hook installed, or the failure's class name. */
    ,val hostCapabilities:Map<String,Map<String,String>> = emptyMap()
    ,val externalBridgeEnabled: Boolean = false
    ,val statusBarBattery: Boolean = true
    ,val vendorSpoof: Boolean = false
    ,val smartRouting: Boolean = false
    ,val vendorSpoofInstalled: Boolean = false
    ,val localBluetoothMac: String = ""
    ,val smartRoutingState: SmartRoutingSnapshot = SmartRoutingSnapshot()
    ,val lastHeardElapsedMs: Long = 0L
    ,val cachedControls: Map<Int, List<Int>> = emptyMap()
) {
    val displayName:String get()=localName.ifBlank{name}
    val headset:HeadsetModels.Model get()=HeadsetModels.of(model,product)
    val canWakeControl: Boolean get() = running && vendorSpoof && smartRouting && address.isNotBlank()
    /** The hub's link and the scan it runs, for the diagnostics page. */
    fun hubSummary(strings: Strings):String = hub?.let{h->"${hubStatus.resolve(strings)} · "+when(h.scanMode){
        HubBundles.SCAN_LIVE->strings(R.string.scan_live);HubBundles.SCAN_IDLE->strings(R.string.scan_power_saving);else->strings(R.string.scan_stopped)}}?:hubStatus.resolve(strings)
}
object DeviceRepository {
    const val EQ_COMMAND = ControlCommands.EQUALIZER
    private const val EXTERNAL_BRIDGE_ENABLED = "externalBridgeEnabled"
    private val strings get() = app.stringResolver()
    lateinit var app: Application
        private set
    lateinit var keys: SecureKeys
        private set
    @Volatile private var hubClient: HubClient? = null
    @Volatile private var spatialPlayer: SpatialAudio? = null
    private val mutable = MutableStateFlow(PodsState())
    val state = mutable.asStateFlow()
    /** App pages on screen; the spatial bridge follows the host only while one is. */
    val pagesVisible = MutableStateFlow(0)
    private val foregroundHandler = Handler(Looper.getMainLooper())
    private val foregroundHeartbeat = object : Runnable {
        override fun run() {
            if (pagesVisible.value <= 0) return
            FrameworkBridge.publish()
            foregroundHandler.postDelayed(this, 5_000)
        }
    }
    fun pageVisible(visible:Boolean) {
        pagesVisible.update{(it+if(visible)1 else -1).coerceAtLeast(0)}
        FrameworkBridge.publish()
        foregroundHandler.removeCallbacks(foregroundHeartbeat)
        if (pagesVisible.value > 0) foregroundHandler.postDelayed(foregroundHeartbeat, 5_000)
        if(visible){
            ensureHubClient()
            hubClient?.spatialRefresh()
            hubClient?.refreshDiagnostics()
            hubClient?.stealthWake()
        }
    }
    fun initialize(application: Application) {
        app = application
        keys = SecureKeys(app)
        spatialPlayer = SpatialAudio(app)
        val p = app.getSharedPreferences("app", Context.MODE_PRIVATE)
        val addr = p.getString("address", "")!!
        val savedModel = p.getString("model", "").orEmpty()
        val cached = buildMap {
            val anc = p.getInt("cached_anc_$addr", 0)
            if (anc in 1..4) put(0x0d, listOf(anc))
            val off = p.getInt("cached_off_$addr", 0)
            if (off in 1..2) put(0x34, listOf(off))
        }
        update { it.copy(address = addr, name = p.getString("name", "AirPods")!!, model = savedModel,
            popupEnabled = p.getBoolean("popup",true), earAutomation = p.getBoolean("earAutomation",false),connectionPopup=p.getBoolean("connectionPopup",true),autoConnect=p.getBoolean("autoConnect",true),nativePopup=p.getBoolean("nativePopup",true),batteryAlerts=p.getBoolean("batteryAlerts",true),product=p.getInt("product",-1),
            externalBridgeEnabled = p.getBoolean(EXTERNAL_BRIDGE_ENABLED, false),
            statusBarBattery = p.getBoolean("statusBarBattery", true),
            vendorSpoof = p.getBoolean("vendorSpoof", false),
            smartRouting = p.getBoolean("smartRouting", false),
            cachedControls = cached) }
        // The case advertises its status even with the lid closed, so readings are never restored from disk.
        app.deleteSharedPreferences("battery_history")
    }
    fun update(block: (PodsState) -> PodsState) { mutable.update(block) }
    fun message(value: String) = message(text(value))
    fun message(value: UiText) {
        val rendered = value.resolve(strings)
        update { it.copy(message = rendered, messageCode = value.resource, messageControl = null,
            messageText = value, messageRevision = it.messageRevision + 1) }
        log(rendered)
        saveDiagnostics()
    }
    fun message(@StringRes code: Int, vararg arguments: Any?, control: Int? = null) {
        val rendered = text(code, *arguments).resolve(strings)
        update { it.copy(message = rendered, messageCode = code, messageControl = control,
            messageText = text(code, *arguments), messageRevision = it.messageRevision + 1) }
        log(rendered)
        saveDiagnostics()
    }
    fun log(text: String) {
        DiagnosticLog.i("HyperPods-X", text)
        val clean = LogRedactor.limitUtf8(LogRedactor.redact(text), 7500)
        update { it.copy(log = (it.log + clean).takeLast(30)) }
    }
    // The Bluetooth host scans for the app, so only the control channel needs a permission.
    fun permissionsGranted() = ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    @Suppress("MissingPermission")
    fun refreshLocalName() {
        val address=state.value.address
        if(address.isBlank()||ContextCompat.checkSelfPermission(app,Manifest.permission.BLUETOOTH_CONNECT)!=PackageManager.PERMISSION_GRANTED)return
        val name=runCatching{app.getSystemService(BluetoothManager::class.java).adapter?.getRemoteDevice(address)?.alias.orEmpty()}.getOrNull()?:return
        update{if(it.address==address)it.copy(localName=name)else it}
    }
    suspend fun rename(name: String): Boolean {
        val cleaned = name.trim()
        val address = state.value.address
        if (cleaned.isEmpty() || cleaned.length > HubWire.MAX_ALIAS_LENGTH || address.isBlank() || !permissionsGranted()) return false
        if (!setAlias(address, cleaned)) {
            message(R.string.rename_failed)
            return false
        }
        update { if (it.address == address) it.copy(localName = cleaned) else it }
        FrameworkBridge.publish()
        return true
    }
    @Suppress("MissingPermission")
    fun candidates(): List<BluetoothDevice> {
        if (!permissionsGranted()) return emptyList()
        return app.getSystemService(BluetoothManager::class.java).adapter?.bondedDevices.orEmpty().filter { d ->
            d.uuids.orEmpty().any { it.uuid.toString().equals("74ec2172-0bad-4d01-8f77-997b2be0722a",true) }
        }
    }
    @Suppress("MissingPermission")
    fun bind(device: BluetoothDevice) {
        if (state.value.running) stop()
        app.getSharedPreferences("app",Context.MODE_PRIVATE).edit().putString("address",device.address).putString("name",device.name ?: "AirPods").remove("product").apply()
        update { PodsState(name=device.name ?: "AirPods", address=device.address,framework=it.framework,frameworkApi=it.frameworkApi,popupEnabled=it.popupEnabled,earAutomation=it.earAutomation,connectionPopup=it.connectionPopup,autoConnect=it.autoConnect,nativePopup=it.nativePopup,batteryAlerts=it.batteryAlerts,
            externalBridgeEnabled = it.externalBridgeEnabled, statusBarBattery = it.statusBarBattery,
            vendorSpoof = it.vendorSpoof, smartRouting = it.smartRouting,
            vendorSpoofInstalled = it.vendorSpoofInstalled, localBluetoothMac = it.localBluetoothMac) }
        refreshLocalName()
        FrameworkBridge.publish()
        start()
    }
    @Synchronized fun ensureHubClient(): HubClient {
        hubClient?.let { return it }
        return HubClient(app).also { hubClient = it }
    }

    fun start() {
        if (!permissionsGranted()) { message(R.string.grant_nearby_permission); return }
        if (state.value.address.isEmpty()) {
            val devices = candidates()
            if (devices.size == 1) { bind(devices.single()); return }
            message(if (devices.isEmpty()) R.string.pair_airpods_first else R.string.choose_airpods_to_manage); return
        }
        ensureHubClient()
        FrameworkBridge.publish()
        syncConfig()
        update { it.copy(running = true) }
    }

    @Synchronized fun stop() {
        hubClient?.close()
        hubClient = null
        spatialPlayer?.stopPlayback()
        update { it.copy(running = false) }
    }

    // Thin remote-control forwards to HubHost via HubWire v2

    fun setControl(id: Int, value: Int) {
        val s = state.value
        val current = s.controls[id] ?: s.cachedControls[id].orEmpty()
        val values = Controls.valuesForWrite(id, value, current).toIntArray()
        (hubClient ?: ensureHubClient()).setControl(id, values)
    }

    fun pendingControlValue(id: Int): Int? = null

    fun setEqualizer(values: List<Int>) {
        (hubClient ?: ensureHubClient()).setEqualizer(values.toIntArray())
    }

    fun setCallControl(flipped: Boolean) {
        val current = state.value.controls[0x24] ?: return
        if (current.size < 2) return
        (hubClient ?: ensureHubClient()).setCallControl(current.toMutableList().also { it[1] = if (flipped) 2 else 3 }.toIntArray())
    }

    fun reconnect() {
        (hubClient ?: ensureHubClient()).reconnect()
    }

    fun syncConfig() {
        hubClient?.syncConfig()
    }

    fun wakeForStealth() {
        hubClient?.stealthWake()
    }

    fun smartRoutingTakeOver(reverse: Boolean = false) {
        (hubClient ?: ensureHubClient()).smartRoutingTakeOver(reverse)
    }

    fun spatialRefresh() {
        hubClient?.spatialRefresh()
    }

    fun spatialMode(mode: SpatialMode) {
        val wire = when (mode) {
            SpatialMode.OFF -> SpatialWire.MODE_OFF
            SpatialMode.FIXED -> SpatialWire.MODE_FIXED
            SpatialMode.HEAD_TRACKING -> SpatialWire.MODE_HEAD_TRACKING
        }
        (hubClient ?: ensureHubClient()).spatialSelectMode(wire)
    }

    fun spatialBeginCalibration() {
        (hubClient ?: ensureHubClient()).spatialCalibrationCmd(HubWire.CAL_START)
    }

    fun spatialCalibrate() {
        (hubClient ?: ensureHubClient()).spatialCalibrationCmd(HubWire.CAL_SAMPLE)
    }

    fun spatialCancelCalibration() {
        hubClient?.spatialCalibrationCmd(HubWire.CAL_CANCEL)
    }

    fun spatialRecenter() {
        (hubClient ?: ensureHubClient()).spatialCalibrationCmd(HubWire.CAL_RECENTER)
    }

    fun spatialSelfTest() {
        hubClient?.spatialCalibrationCmd(HubWire.CAL_SELF_CHECK)
    }

    fun playSpatialTest(anchor: Boolean = false) {
        spatialPlayer?.playTest(anchor)
    }

    fun stopSpatialTest() {
        spatialPlayer?.stopPlayback()
    }

    fun refreshHubDiagnostics() {
        hubClient?.refreshDiagnostics()
    }

    suspend fun setAlias(address: String, name: String): Boolean =
        (hubClient ?: ensureHubClient()).setAlias(address, name)

    fun previewPopup() {
        (hubClient ?: ensureHubClient()).requestPopup(preview = true, island = false) { shown ->
            if (!shown) message(R.string.waiting_native_popup)
        }
    }

    fun previewIsland() {
        (hubClient ?: ensureHubClient()).requestPopup(preview = true, island = true) { shown ->
            if (!shown) message(R.string.waiting_native_popup)
        }
    }

    fun previewSmartRoutingIsland(peerName: String? = "iPhone", dismiss: Boolean = false) {
        val client = hubClient ?: ensureHubClient()
        if (dismiss) client.dismissSmartRoutingIsland() else client.showSmartRoutingIsland(peerName)
    }

    suspend fun sendBridgeControlSync(id: Int, values: IntArray): Boolean =
        (hubClient ?: ensureHubClient()).sendControlSync(id, values)
    fun setPopup(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("popup",enabled).apply(); update{it.copy(popupEnabled=enabled)}; FrameworkBridge.publish()
    }
    fun setConnectionPopup(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("connectionPopup",enabled).apply();update{it.copy(connectionPopup=enabled)}
    }
    fun setAutoConnect(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("autoConnect",enabled).apply();update{it.copy(autoConnect=enabled)};FrameworkBridge.publish()
    }
    fun setNativePopup(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("nativePopup",enabled).apply();update{it.copy(nativePopup=enabled)};FrameworkBridge.publish()
    }
    fun setBatteryAlerts(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("batteryAlerts",enabled).apply();update{it.copy(batteryAlerts=enabled)};FrameworkBridge.publish()
    }
    fun setStatusBarBattery(enabled: Boolean) {
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putBoolean("statusBarBattery", enabled).apply()
        update { it.copy(statusBarBattery = enabled) }
        FrameworkBridge.publish()
    }
    fun setVendorSpoof(enabled: Boolean) {
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putBoolean("vendorSpoof", enabled).apply()
        update { it.copy(vendorSpoof = enabled) }
        FrameworkBridge.publish()
        message(R.string.vendor_spoof_restart_bluetooth_hint)
    }
    fun setSmartRouting(enabled: Boolean) {
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putBoolean("smartRouting", enabled).apply()
        update { it.copy(smartRouting = enabled) }
        FrameworkBridge.publish()
        syncConfig()
    }
    // The provider may receive its first call before Application.onCreate has loaded PodsState.
    internal fun externalBridgeEnabled(context: Context): Boolean =
        context.getSharedPreferences("app", Context.MODE_PRIVATE).getBoolean(EXTERNAL_BRIDGE_ENABLED, false)

    internal fun savedAddress(context: Context): String =
        context.getSharedPreferences("app", Context.MODE_PRIVATE).getString("address", "").orEmpty()

    fun setExternalBridgeEnabled(enabled: Boolean) {
        app.getSharedPreferences("app", Context.MODE_PRIVATE).edit().putBoolean(EXTERNAL_BRIDGE_ENABLED, enabled).apply()
        update { it.copy(externalBridgeEnabled = enabled) }
    }
    /** The verified advertisement names the product before the first AACP session of this run. */
    fun product(id:Int) {
        if(state.value.product==id)return
        app.getSharedPreferences("app",0).edit().putInt("product",id).apply();update{it.copy(product=id)};FrameworkBridge.publish()
    }
    fun rememberInformation(name: String, model: String, firmware: String) {
        val editor = app.getSharedPreferences("app", Context.MODE_PRIVATE).edit()
        if (model.isNotBlank()) editor.putString("model", model)
        if (firmware.isNotBlank()) editor.putString("firmware", firmware)
        editor.apply()
        update { it.copy(name = name, model = model.ifBlank { it.model }, firmware = firmware.ifBlank { it.firmware }) }
        FrameworkBridge.publish()
    }
    fun rememberControl(id: Int, values: List<Int>) {
        if (values.isEmpty()) return
        val addr = state.value.address
        if (addr.isNotBlank()) {
            val editor = app.getSharedPreferences("app", Context.MODE_PRIVATE).edit()
            if (id == 0x0d && values[0] in 1..4) editor.putInt("cached_anc_$addr", values[0]).apply()
            else if (id == 0x34 && values[0] in 1..2) editor.putInt("cached_off_$addr", values[0]).apply()
        }
        update { it.copy(cachedControls = it.cachedControls + (id to values)) }
    }
    fun setEarAutomation(enabled:Boolean) {
        app.getSharedPreferences("app",0).edit().putBoolean("earAutomation",enabled).apply(); update{it.copy(earAutomation=enabled)}
        FrameworkBridge.publish()
        syncConfig()
    }
    /** Merges by the rules shared with the Bluetooth host; see [BatteryLedger.merged]. */
    fun batteries(values:List<Battery>, precise:Boolean, control:Boolean=false) {
        val now=System.currentTimeMillis()
        var changed=false
        update { s ->
            val result=BatteryLedger.merged(s.batteries,values,precise,control,now)
            changed=result.content()!=s.batteries.content()
            s.copy(batteries=result)
        }
        // A repeat only refreshes the times.
        if(changed)saveDiagnostics()
    }
    /**
     * Takes the hub's merged readings, lid and counters; the hub hears the advertisements and ages
     * the readings. Its times are on the host's elapsed clock and become wall times here.
     */
    fun hub(h:HubBundles.State) {
        val offset=System.currentTimeMillis()-android.os.SystemClock.elapsedRealtime()
        val readings=h.readings.mapValues{it.value.copy(updated=it.value.updated+offset)}
        update{ s ->
            val bound = h.address.equals(s.address, true)
            val nextControls = if (bound) h.control.controls.mapValues { (_, v) -> v.toList() } else s.controls
            val nextEq = if (bound) h.control.equalizer?.toList() else s.equalizer
            val nextPending = if (bound) h.control.pendingIds.toSet() else s.pending
            val nextConnected = if (bound) h.control.connected else s.connected
            val nextStatus = when {
                !bound -> s.status
                h.control.refreshUntil > android.os.SystemClock.elapsedRealtime() -> text(R.string.reading_settings)
                h.control.connected && nextControls.isNotEmpty() -> text(R.string.connected)
                h.control.connected -> text(R.string.reading_earbud_state)
                else -> text(R.string.waiting_earbuds)
            }
            val nextEarStatus = when (h.earStatusCode) {
                0 -> text(R.string.ear_detection_disabled)
                1 -> text(R.string.waiting_control_connection)
                2 -> text(R.string.waiting_wearing_report)
                3 -> text(R.string.no_media_control_during_calls)
                4 -> text(R.string.switch_media_to_airpods)
                5 -> text(R.string.ear_detection_ready)
                else -> s.earDetectionStatus
            }
            val nextConv = when (h.conversationCode) {
                0 -> s.conversation.copy(description = text(R.string.waiting_control_connection), active = false, ducking = false)
                1 -> s.conversation.copy(description = text(R.string.conversation_disabled), active = false, ducking = false)
                2 -> s.conversation.copy(description = text(R.string.conversation_wait_real_event), active = false, ducking = false)
                3 -> s.conversation.copy(description = text(R.string.speaking), active = true, ducking = true)
                4 -> s.conversation.copy(description = text(R.string.waiting_media_playback), active = false, ducking = false)
                5 -> s.conversation.copy(description = text(R.string.media_restore_unconfirmed), active = false, ducking = false)
                else -> s.conversation
            }
            val nextSmartRouting = if (!bound) s.smartRoutingState else s.smartRoutingState.copy(
                ownsConnection = when (h.smartRoutingCode) {
                    1 -> true
                    2 -> false
                    else -> null
                },
                yieldedToPeer = h.smartRoutingCode == 2,
            )
            val nextSpatial = if (!bound) s.spatial else s.spatial.copy(
                available = h.control.spatialAvailable,
                capable = h.control.spatialAvailable,
                route = h.control.audioRoute,
                bridge = h.control.spatialMode != SpatialWire.MODE_UNKNOWN,
                compatible = h.control.spatialMode == SpatialWire.MODE_FIXED || h.control.spatialMode == SpatialWire.MODE_HEAD_TRACKING,
                enabled = h.control.spatialMode == SpatialWire.MODE_FIXED || h.control.spatialMode == SpatialWire.MODE_HEAD_TRACKING,
                nativeActive = h.spatialTrackingActive || h.control.spatialMode == SpatialWire.MODE_HEAD_TRACKING,
                calibrated = h.control.spatialCalibrated,
                calibrationStep = h.spatialCalibrationProgress,
                calibrationMode = h.spatialStatusCode == 2,
                calibrationPreparing = h.spatialCalibrationPreparing,
                collecting = h.spatialCollecting,
                modeChanging = h.control.spatialPending,
                headAvailable = h.control.spatialCalibrated,
            )
            val nextWearing = when (h.control.wearCount) {
                2 -> Event.Wearing(WearState.IN_EAR, WearState.IN_EAR)
                1 -> Event.Wearing(WearState.IN_EAR, WearState.OUT_OF_EAR)
                0 -> Event.Wearing(WearState.OUT_OF_EAR, WearState.OUT_OF_EAR)
                else -> s.wearing
            }
            s.copy(
                hub=h,
                running=true,
                batteries=if(bound)readings else s.batteries,
                lidOpen=when(h.lid){HubBundles.LID_OPEN->true;HubBundles.LID_CLOSED->false;else->null},
                broadcasts=h.broadcasts,trustedBroadcasts=h.trusted,proximityCandidates=h.candidates,identityMatches=h.matches,
                lastHeardElapsedMs=if(bound && h.lastHeardAt > 0L) h.lastHeardAt else s.lastHeardElapsedMs,
                connected=nextConnected,
                model=if (bound && h.control.model.isNotBlank()) h.control.model else s.model,
                name=if (bound && h.control.name.isNotBlank()) h.control.name else s.name,
                firmware=if (bound && h.control.firmware.isNotBlank()) h.control.firmware else s.firmware,
                controls=nextControls,
                equalizer=nextEq,
                pending=nextPending,
                controlRefreshUntil=if (bound) h.control.refreshUntil else s.controlRefreshUntil,
                status=nextStatus,
                earDetectionStatus=if (bound) nextEarStatus else s.earDetectionStatus,
                conversation=if (bound) nextConv else s.conversation,
                localBluetoothMac=if (h.localBluetoothMac.isNotBlank()) h.localBluetoothMac else s.localBluetoothMac,
                vendorSpoofInstalled=h.vendorSpoofInstalled,
                smartRoutingState=nextSmartRouting,
                spatial=nextSpatial,
                wearing=if (bound) nextWearing else s.wearing,
            )
        }
        if(h.product>=0)product(h.product)
        saveDiagnostics()
    }
    fun batterySummary():String = listOf(4 to strings(R.string.left),2 to strings(R.string.right),8 to strings(R.string.case_short)).joinToString(" · ") { (id,label) ->
        val b=state.value.batteries[id]
        "${label} ${b?.level?.let { "${if(b.precise) "" else strings(R.string.approximately)}${it}%" } ?: "—"}"
    }
    fun diagnosticSnapshot(): JSONObject {
        val s=state.value
        return JSONObject().put("name",s.name).put("model",s.model).put("firmware",s.firmware)
                .put("status",s.status.resolve(strings)).put("connected",s.connected).put("framework",s.framework.resolve(strings)).put("frameworkApi",s.frameworkApi)
                .put("identityReady",s.identityReady).put("broadcasts",s.broadcasts).put("trustedBroadcasts",s.trustedBroadcasts)
                .put("proximityCandidates",s.proximityCandidates).put("identityMatches",s.identityMatches).put("cardStatus",s.cardStatus.joinToString(","))
                .put("lidOpen",s.lidOpen)
                .put("nativePopup",s.nativePopup).put("nativePopupStatus",s.nativePopupStatus.resolve(strings)).put("batteryAlerts",s.batteryAlerts).put("autoConnect",s.autoConnect)
                .put("earAutomation",s.earAutomation).put("earDetectionStatus",s.earDetectionStatus.resolve(strings))
                .put("wearingPrimary",s.wearing?.primary?.name).put("wearingSecondary",s.wearing?.secondary?.name)
                .put("spatial",s.spatial.diagnostic(strings))
                .put("conversation",s.conversation.diagnostic(strings))
                .put("equalizer",s.equalizer?.joinToString(","))
                .put("battery",batterySummary()).put("controls",JSONObject(s.controls.mapKeys{it.key.toString()}.mapValues{it.value.joinToString(",")}))
                .put("pending",s.pending.joinToString(",")).put("message",s.message).put("log",s.log.joinToString("\n"))
                .put("adaptiveTarget",s.adaptiveTarget)
                .put("controlRefreshUntil",s.controlRefreshUntil)
                .put("vendorSpoof",s.vendorSpoof).put("vendorSpoofInstalled",s.vendorSpoofInstalled)
                .put("smartRouting",s.smartRouting)
                .put("smartRoutingState",JSONObject()
                    .put("ownsConnection",s.smartRoutingState.ownsConnection)
                    .put("remotePeerCount",s.smartRoutingState.remotePeerCount)
                    .put("audioSourceState",s.smartRoutingState.audioSourceState)
                    .put("yieldedToPeer",s.smartRoutingState.yieldedToPeer))
                .put("lastHeardElapsedMs",s.lastHeardElapsedMs)
                .put("hubStatus",s.hubStatus.resolve(strings)).put("hub",s.hub?.let{hubDiagnostic(it)})
                .put("hostCapabilities",JSONObject(s.hostCapabilities.mapValues{JSONObject(it.value)}))
    }
    /** What the hub holds, side by side with the app's own readings while both paths run. */
    private fun hubDiagnostic(h:HubBundles.State):JSONObject = JSONObject()
        .put("appAlive",h.appAlive).put("controlConnected",h.control.connected).put("replaceSystemPopup",h.replaceSystemPopup)
        .put("lid",h.lid).put("product",h.product).put("scanMode",h.scanMode)
        .put("batteries",h.readings.entries.joinToString(" "){(id,r)->"${id}:${r.level}${if(r.charging)"+" else ""}${if(r.control)"c" else ""}"})
        .put("broadcasts",h.broadcasts).put("trusted",h.trusted).put("candidates",h.candidates).put("matches",h.matches)
    // A burst of events, such as a reconnect's readback, writes the snapshot once.
    private const val DIAGNOSTICS_DELAY_MS=1500L
    private val diagnosticsWriter=Executors.newSingleThreadScheduledExecutor{Thread(it,"diagnostics").apply{isDaemon=true}}
    private var pendingDiagnostics:ScheduledFuture<*>?=null
    /** Writes the snapshot within [DIAGNOSTICS_DELAY_MS], off the caller's thread. */
    fun saveDiagnostics() = synchronized(diagnosticsWriter) {
        if(pendingDiagnostics?.isDone==false)return@synchronized
        pendingDiagnostics=diagnosticsWriter.schedule({writeDiagnostics()},DIAGNOSTICS_DELAY_MS,TimeUnit.MILLISECONDS)
    }
    /** Writes now on this thread: the service stopping, an export, or a crash. */
    fun flushDiagnostics() {
        synchronized(diagnosticsWriter){pendingDiagnostics?.cancel(false);pendingDiagnostics=null}
        writeDiagnostics()
    }
    @Synchronized private fun writeDiagnostics() {
        runCatching {
            val json=diagnosticSnapshot()
            val file=android.util.AtomicFile(File(app.filesDir,"diagnostics.json"))
            val output=file.startWrite()
            try {output.write(json.toString(2).toByteArray());file.finishWrite(output)}
            catch(error:Exception){file.failWrite(output);throw error}
        }
    }
}
