package com.hyper.podsrx.device

import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.i18n.text
import com.hyper.podsrx.protocol.Aacp
import com.hyper.podsrx.protocol.AacpFramer
import com.hyper.podsrx.protocol.AudioGateMode
import com.hyper.podsrx.protocol.ControlCommands
import com.hyper.podsrx.protocol.ControlCommands.Command
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.OnDemandRoutingPolicy
import com.hyper.podsrx.protocol.WakeIntent
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Consumes the ROM's AACP reports when its socket is available. The direct transport is used
 * for devices the ROM declines. Setting writes use the transport that supplied the current state.
 */
@SuppressLint("MissingPermission")
class ControlSession(
    private val context: Context,
    private val scope: CoroutineScope,
    private val hub: Host,
    private val listener: Listener,
    private val wakePolicy: OnDemandRoutingPolicy = OnDemandRoutingPolicy(),
    private val setAudioGate: suspend (AudioGateMode) -> Boolean = { false },
    private val onPageFailed: () -> Unit = {},
) {
    private val strings = context.stringResolver()
    interface Host {
        val nativeAacp: StateFlow<HubClient.NativeAacp?>
        fun canOpenDirect(address: String, allowOnDemand: Boolean = false): Boolean
        fun writeAacp(link: HubClient.NativeAacp, packet: ByteArray): Boolean
        fun restartNativeAacp(link: HubClient.NativeAacp): Boolean
        suspend fun prepareNativeHandoff(): Boolean
        suspend fun retireStandby(): Boolean = false
    }

    interface Listener {
        fun onOpened(wasReadback:Boolean)
        fun onEvent(event:Event,session:Long)
        fun onSpatialPacket(packet:ByteArray)
        fun onLost(forReadback: Boolean)
        fun onAccepted(command:Command)
    }

    private sealed interface Transport {
        val sequence: Long
        class Native(override val sequence: Long, val link: HubClient.NativeAacp) : Transport {
            val reopening = AtomicBoolean(false)
        }
        class Direct(override val sequence: Long, val socket: BluetoothSocket) : Transport
    }

    @Volatile private var transport: Transport? = null
    private val sessionSequence=AtomicLong()
    private val nativeHandoffRequested=AtomicBoolean(false)
    private val outbox=Channel<Command>(Channel.UNLIMITED)
    private val reconnect=Channel<Unit>(Channel.CONFLATED)
    @Volatile private var deferredControl: Triple<Int, List<Int>, Long>? = null
    @Volatile private var activePageAttempt = false
    private val commands=ControlCommands(Controls::allowed,object:ControlCommands.Effects {
        override fun accepted(command:Command) {
            traceControl(command.id,"accepted",command.token) { "target=${command.values} actual=${DeviceRepository.state.value.controls[command.id]}" }
            DeviceRepository.update{it.copy(pending=it.pending+command.id,
                adaptiveTarget=if(command.id==ControlCommands.ADAPTIVE)command.values.first()else it.adaptiveTarget)}
            listener.onAccepted(command)
        }
        override fun completed(command:Command) {
            DeviceRepository.update{it.copy(pending=it.pending-command.id,
                adaptiveTarget=if(command.id==ControlCommands.ADAPTIVE)null else it.adaptiveTarget)}
        }
        override fun adaptiveSent() {
            DeviceRepository.update{it.copy(pending=it.pending-ControlCommands.ADAPTIVE)}
        }
        override fun adaptiveRevoked() {
            DeviceRepository.update{it.copy(adaptiveTarget=null,pending=it.pending-ControlCommands.ADAPTIVE)}
        }
    })

    val usesNativeSocket: Boolean get() = transport is Transport.Native
    /** Follows the ACL broadcasts; used where the stack cannot be asked. */
    @Volatile private var linked=false

    /** Whether HFP or A2DP is up on the current link; null until a link is seen coming up. */
    @Volatile private var audio:Boolean?=null
    @Volatile private var linkedAt=0L
    @Volatile private var directSettingsRequestedSession: Long = 0L

    /** The bound headset's ACL came up or went down. */
    fun linkChanged(up:Boolean) {
        linked=up
        audio=false
        if(!up)return
        linkedAt=SystemClock.elapsedRealtime()
        reconnect.trySend(Unit)
        scope.launch{delay(AUDIO_WAIT_MS);reconnect.trySend(Unit)}
    }

    /** HFP or A2DP connected to the bound headset. */
    fun audioConnected() { audio=true;reconnect.trySend(Unit) }

    /** HFP and A2DP both went away while the ACL may still be alive. */
    fun audioDisconnected() {
        audio = false
        reconnect.trySend(Unit)
    }

    /**
     * Opening the control channel without an ACL makes the phone page the headset. On a lid opening
     * that page held up the headset's own connection and the audio profiles by about 10 s, and with
     * the lid shut it paged for nothing; so the channel opens only on a link the headset made.
     */
    private fun linkUp(device:BluetoothDevice):Boolean =
        runCatching{HiddenApiBypass.invoke(BluetoothDevice::class.java,device,"isConnected") as Boolean}.getOrDefault(linked)

    fun start() {
        scope.launch {
            hub.nativeAacp.collect { native ->
                if (native != null && hub.nativeAacp.value === native) closeSocket()
                requestReconnect()
            }
        }
        scope.launch{sendLoop()}
        scope.launch{connectLoop()}
    }

    fun close() {
        outbox.close()
        closeSocket()
        transport = null
    }

    internal fun enqueue(
        id: Int, values: List<Int>, state: PodsState = DeviceRepository.state.value, reportRejection: Boolean = true
    ): ControlCommands.Admission {
        touchStealthActivity()
        val settingsReady = when (val current = transport) {
            is Transport.Native -> true
            is Transport.Direct -> directSettingsRequestedSession == current.sequence
            null -> false
        }
        val allowDirectModeWrite = state.connected && id == ControlCommands.MODE && id !in state.controls &&
            state.address.isNotBlank() && state.vendorSpoof && state.smartRouting && settingsReady
        val awaitWakeOrReadback = !state.connected || (id !in state.controls && !allowDirectModeWrite)
        if (awaitWakeOrReadback && state.address.isNotBlank() && state.vendorSpoof && state.smartRouting &&
            (id == ControlCommands.MODE || id == ControlCommands.ADAPTIVE)) {
            val now = SystemClock.elapsedRealtime()
            deferredControl = Triple(id, values, now + DEFERRED_CONTROL_TTL_MS)
            if (!state.connected) wakeFor(WakeIntent.STEALTH_CONTROL, manual = true)
            DeviceRepository.log("Queued control 0x${id.toString(16)} for stealth wake/readback")
            if (reportRejection && !state.connected) DeviceRepository.message(R.string.opening_control_channel)
            return ControlCommands.Admission.Rejected(ControlCommands.Rejection.NOT_CONNECTED)
        }
        val effectiveControls = if (allowDirectModeWrite) {
            state.controls + (id to listOf(0))
        } else {
            state.controls
        }
        val view = ControlCommands.View(state.connected, state.controlRefreshUntil != 0L, effectiveControls, state.pending, state.equalizer)
        val admission = commands.enqueue(id, values, view)
        if (admission is ControlCommands.Admission.Rejected && reportRejection) {
            DeviceRepository.message(when (admission.reason) {
                ControlCommands.Rejection.NOT_CONNECTED -> R.string.control_not_connected
                ControlCommands.Rejection.READING_BACK -> R.string.reading_settings_wait
                ControlCommands.Rejection.ADAPTIVE_NOT_READY -> R.string.wait_adaptive_readback
                ControlCommands.Rejection.MODE_WHILE_ADAPTIVE -> R.string.wait_noise_command
                ControlCommands.Rejection.NOT_ALLOWED -> R.string.setting_not_writable
            })
        }
        if (admission is ControlCommands.Admission.Accepted && outbox.trySend(admission.command).isFailure) {
            commands.complete(admission.command)
            return ControlCommands.Admission.Rejected(ControlCommands.Rejection.NOT_CONNECTED)
        }
        return admission
    }

    fun wakeFor(intent: WakeIntent, manual: Boolean = false, reverse: Boolean = false): Boolean {
        val now = SystemClock.elapsedRealtime()
        val accepted = synchronized(wakePolicy) { wakePolicy.requestWake(intent, now, manual, reverse) }
        if (accepted) {
            DeviceRepository.log("OnDemand wake requested: intent=$intent manual=$manual reverse=$reverse")
            reconnect.trySend(Unit)
        }
        return accepted
    }

    fun touchStealthActivity() {
        synchronized(wakePolicy) { wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime()) }
    }

    fun hasPendingWork(): Boolean = deferredControl != null || DeviceRepository.state.value.pending.isNotEmpty()

    suspend fun retireStandby() {
        val current = transport
        synchronized(wakePolicy) { wakePolicy.onStandbyRetired() }
        deferredControl = null
        if (current is Transport.Native) {
            hub.retireStandby()
        }
        closeSocket()
        DeviceRepository.log("Retired standby AACP L2CAP channel to dormant BLE-only")
    }

    /** Read alongside observable state.pending; the wish survives a readback reconnect. */
    fun pendingValue(id:Int):Int? = commands.desiredValue(id)

    fun requestReconnect() { reconnect.trySend(Unit) }
    fun reconnectIfClosed() { if (transport == null) requestReconnect() }
    fun closeSocket() { (transport as? Transport.Direct)?.let { runCatching { it.socket.close() } } }

    fun reconnectNow() {
        val current = transport
        if (current is Transport.Native) scope.launch { restartNativeSettings(current) }
        else { closeSocket(); requestReconnect() }
    }

    /** Reopen the active control channel and retain outstanding settings until the new reports arrive. */
    fun restartForReadback() {
        val current = transport
        if (current is Transport.Direct) prepareReadback(current)
        reconnectNow()
    }

    fun write(packet:ByteArray):Boolean {
        val current = transport ?: return false
        return runCatching { write(current, packet) }.isSuccess
    }

    fun onControl(event:Event.Control,session:Long) {
        DeviceRepository.update{it.copy(controls=it.controls+(event.id to event.value),
            controlRefreshUntil=if(commands.endsReadback(event.id,session))0 else it.controlRefreshUntil)}
        val report=commands.onControl(event.id,event.value)
        traceControl(event.id,"readback",report.expected?.token,session) {
            "actual=${event.value} target=${report.expected?.values} matched=${if(report.expected==null)"n/a" else report.matched.toString()}"
        }
        val deferred = deferredControl
        if (deferred != null && deferred.first == event.id) {
            deferredControl = null
            if (SystemClock.elapsedRealtime() <= deferred.third) {
                val snap = DeviceRepository.state.value
                if (snap.connected && snap.controlRefreshUntil == 0L) {
                    scope.launch {
                        enqueue(deferred.first, deferred.second, DeviceRepository.state.value, reportRejection = false)
                    }
                }
            }
        }
    }

    fun onEqualizer(event: Event.Equalizer) {
        val values = listOf(event.state, event.low, event.mid, event.high)
        DeviceRepository.update { it.copy(equalizer = values) }
        commands.onEqualizer(values)
    }

    private suspend fun sendLoop() {
        for(command in outbox) {
            val id=command.id
            when(commands.beforeSend(command,DeviceRepository.state.value.controls)) {
                ControlCommands.Send.STALE -> continue
                ControlCommands.Send.NOT_ADAPTIVE -> {DeviceRepository.message(R.string.select_adaptive_before_adjusting);continue}
                ControlCommands.Send.SEND -> Unit
            }
            try {
                val current = transport ?: throw IOException(strings(R.string.control_channel_disconnected))
                DeviceRepository.update{it.copy(message="",messageCode=0,messageControl=null,messageText=text(""))}
                DeviceRepository.saveDiagnostics()
                val packet=if(id==ControlCommands.EQUALIZER)Aacp.equalizer(command.values)else Aacp.control(id,command.values)
                write(current, packet)
                traceControl(id,"write",command.token,current.sequence) {
                    "packet=${packet.joinToString(" "){(it.toInt() and 255).toString(16).padStart(2,'0')}}"
                }
                if(!commands.sent(command)){DeviceRepository.saveDiagnostics();continue}
                scope.launch {
                    if (current is Transport.Native) {
                        delay(if (id == ControlCommands.MODE) ControlCommands.READBACK_AFTER_MS else NATIVE_SETTING_READBACK_MS)
                        if (commands.isCurrent(command)) restartNativeSettings(current)
                    } else if (current is Transport.Direct) {
                        delay(ControlCommands.READBACK_AFTER_MS)
                        if (transport !== current || !commands.isCurrent(command)) return@launch
                        val currentState = DeviceRepository.state.value
                        val smartRoutingStandby = currentState.vendorSpoof && currentState.smartRouting &&
                            (audio == false || currentState.smartRoutingState.yieldedToPeer || currentState.smartRoutingState.audioSourceIsRemote)
                        if (smartRoutingStandby) {
                            runCatching {
                                write(current, Aacp.notifications())
                                val retryPacket = if (id == ControlCommands.EQUALIZER) Aacp.equalizer(command.values)
                                    else Aacp.control(id, command.values)
                                write(current, retryPacket)
                            }
                            DeviceRepository.log("Retried AACP 0x${id.toString(16)} readback in place during Smart Routing standby")
                            return@launch
                        }
                        if (!commands.claimReadback(command)) return@launch
                        try {
                            prepareReadback(current)
                            DeviceRepository.log(strings(R.string.reconnecting_for_readback))
                            runCatching { current.socket.close() }
                            requestReconnect()
                            delay(1000)
                        } finally { commands.releaseReadback() }
                    }
                }
                scope.launch {
                    delay(ControlCommands.CONFIRM_TIMEOUT_MS)
                    if(commands.complete(command)) {
                        traceControl(id,"timeout",command.token) {
                            "target=${command.values} actual=${DeviceRepository.state.value.controls[id]}"
                        }
                        val title = Controls.all.find { it.id == id }?.titleRes
                            ?: if (id == ControlCommands.EQUALIZER) R.string.equalizer else R.string.settings
                        DeviceRepository.message(R.string.setting_unconfirmed, text(title), control = id)
                    }
                }
            } catch(e:Exception) {
                commands.complete(command)
                DeviceRepository.message(R.string.setting_send_failed, e.message ?: e.javaClass.simpleName, control = id)
            }
        }
    }

    private fun write(current: Transport, packet: ByteArray) {
        if (transport !== current) throw IOException(strings(R.string.control_channel_disconnected))
        when (current) {
            is Transport.Native -> {
                if (!hub.writeAacp(current.link, packet)) throw IOException(strings(R.string.control_channel_disconnected))
            }
            is Transport.Direct -> synchronized(current.socket) {
                if (hub.nativeAacp.value != null) throw IOException(strings(R.string.control_channel_disconnected))
                val output = current.socket.outputStream
                output.write(packet)
                output.flush()
            }
        }
    }

    private fun flushDeferredControlIfReady() {
        val deferred = deferredControl ?: return
        if (SystemClock.elapsedRealtime() > deferred.third) {
            deferredControl = null
            return
        }
        val snap = DeviceRepository.state.value
        if (!snap.connected || snap.controlRefreshUntil != 0L) return
        if (deferred.first != ControlCommands.MODE && deferred.first !in snap.controls) return
        deferredControl = null
        enqueue(deferred.first, deferred.second, snap, reportRejection = false)
    }

    private suspend fun requestSettings(current: Transport.Direct) {
        for ((index, packet) in Aacp.settingsRequest().withIndex()) {
            if (index > 0) delay(HANDSHAKE_INTERVAL_MS)
            write(current, packet)
        }
    }

    private fun restartNativeSettings(current: Transport.Native) {
        if (transport !== current || hub.nativeAacp.value !== current.link) return
        val state = DeviceRepository.state.value
        val smartRoutingStandby = state.vendorSpoof && state.smartRouting &&
            (audio == false || state.smartRoutingState.yieldedToPeer || state.smartRoutingState.audioSourceIsRemote)
        if (smartRoutingStandby) {
            DeviceRepository.log("Skipped native AACP readback restart during Smart Routing standby")
            return
        }
        if (!current.reopening.compareAndSet(false, true)) return
        val deadline = prepareReadback(current)
        if (!hub.restartNativeAacp(current.link)) {
            commands.cancelReadback(current.sequence)
            DeviceRepository.update { if (it.controlRefreshUntil == deadline) it.copy(controlRefreshUntil = 0) else it }
            current.reopening.set(false)
        }
    }

    private fun initializeNativeReports(current: Transport.Native) {
        runCatching {
            write(current, Aacp.features())
            write(current, Aacp.notifications())
            for (type in listOf(1, 4)) {
                if (DeviceRepository.keys.get(current.link.address, type) == null) write(current, Aacp.keyRequest(type))
            }
        }
    }

    // Only these setting values are logged; never include a device address or other AACP payloads.
    private fun traceControl(id:Int,stage:String,token:Long?=null,
        session:Long=sessionSequence.get(),elapsedMs:Long=SystemClock.elapsedRealtime(),details:()->String) {
        if(id!=0x0d&&id!=0x1f&&id!=0x23&&id!=0x25&&id!=0x2e)return
        DeviceRepository.log(strings(R.string.setting_diagnostic, id.toString(16), stage, elapsedMs, session, token ?: "none", details()))
    }

    private fun prepareReadback(current: Transport): Long {
        commands.prepareReadback(current.sequence)
        val until=SystemClock.elapsedRealtime()+ControlCommands.READBACK_WINDOW_MS
        DeviceRepository.update { it.copy(controlRefreshUntil=until) }
        scope.launch {
            delay(ControlCommands.READBACK_WINDOW_MS)
            if (DeviceRepository.state.value.controlRefreshUntil != until) return@launch
            commands.cancelReadback(current.sequence)
            DeviceRepository.update {
                if (it.controlRefreshUntil != until) it else it.copy(controlRefreshUntil = 0,
                    controls = if (it.connected) it.controls else emptyMap(), equalizer = if (it.connected) it.equalizer else null)
            }
            if (current is Transport.Native) current.reopening.set(false)
        }
        return until
    }

    private suspend fun connectLoop() {
        var attempts=0
        var silentRetries=0
        while(scope.isActive) {
            var current: Transport? = null
            var watchdog:Job?=null
            val silent=AtomicBoolean(false)
            try {
                val native = hub.nativeAacp.value
                if (native != null) {
                    val shared = Transport.Native(sessionSequence.incrementAndGet(), native)
                    current = shared
                    DeviceRepository.update { it.copy(status = text(R.string.waiting_native_aacp)) }
                    val first = native.packets.receive()
                    if (hub.nativeAacp.value !== native) throw IOException(strings(R.string.control_channel_closed))
                    transport = shared
                    val wasReadback = markOpened(R.string.native_aacp_connected)
                    // The first AACP report confirms AirCore has sent the handshake.
                    initializeNativeReports(shared)
                    if (!wasReadback) watchdog = scope.launch {
                        delay(ControlCommands.READBACK_AFTER_MS)
                        val reported = DeviceRepository.state.value.controls
                        if (Controls.all.none { it.id != ControlCommands.MODE && it.id in reported }) restartNativeSettings(shared)
                    }
                    onPacket(first, shared.sequence)
                    for (packet in native.packets) {
                        if (hub.nativeAacp.value !== native) break
                        onPacket(packet, shared.sequence)
                    }
                    throw IOException(strings(R.string.control_channel_closed))
                }
                val adapter=context.getSystemService(BluetoothManager::class.java).adapter ?: throw IOException(strings(R.string.bluetooth_unavailable))
                if(!adapter.isEnabled)throw IOException(strings(R.string.bluetooth_disabled))
                val target=adapter.getRemoteDevice(DeviceRepository.state.value.address)
                val nowMs = SystemClock.elapsedRealtime()
                val currentlyLinked = linkUp(target)
                val allowPage = synchronized(wakePolicy) { wakePolicy.shouldAllowPage(currentlyLinked, nowMs) }
                val currentIntent = synchronized(wakePolicy) { wakePolicy.intent }
                if(!allowPage){
                    activePageAttempt = false
                    DeviceRepository.update{it.copy(status=text(R.string.waiting_earbuds))}
                    reconnect.receive()
                    continue
                }
                val isOnDemandPage = !currentlyLinked && currentIntent != WakeIntent.PASSIVE
                if (currentlyLinked) {
                    // A channel opened before the audio profiles heard no settings for 5-20 s. Give the
                    // profiles a short head start, then only open a control-only link while the phone
                    // is in use.
                    val audioWait=linkedAt+AUDIO_WAIT_MS-nowMs
                    if(audio==false&&audioWait>0){
                        DeviceRepository.update{it.copy(status=text(R.string.waiting_audio_connection))}
                        withTimeoutOrNull(audioWait){reconnect.receive()}
                        continue
                    }
                    // A control-only ACL can remain while the earbuds are serving another phone. Do
                    // not page that link from the background unless Smart Routing is enabled.
                    val smartRoutingActive = DeviceRepository.state.value.let { it.vendorSpoof && it.smartRouting }
                    if(audio==false&&!smartRoutingActive&&!phoneInUse()){
                        DeviceRepository.update{it.copy(status=text(R.string.waiting_audio_connection))}
                        withTimeoutOrNull(PHONE_RECHECK_MS){reconnect.receive()}
                        continue
                    }
                    // A direct socket can page the headset away from the device it is playing on.
                    if(!smartRoutingActive&&!phoneInUse()){
                        DeviceRepository.update{it.copy(status=text(R.string.waiting_audio_connection))}
                        withTimeoutOrNull(PHONE_RECHECK_MS){reconnect.receive()}
                        continue
                    }
                    if(BluetoothRouteGuard.hasCompetingOutput(context, target.address)){
                        DeviceRepository.update{it.copy(status=text(R.string.waiting_audio_connection))}
                        withTimeoutOrNull(PHONE_RECHECK_MS){reconnect.receive()}
                        continue
                    }
                }
                if (!hub.canOpenDirect(target.address, allowOnDemand = isOnDemandPage)) {
                    DeviceRepository.update { it.copy(status = text(R.string.waiting_native_aacp)) }
                    withTimeoutOrNull(PHONE_RECHECK_MS) { reconnect.receive() }
                    continue
                }
                activePageAttempt = isOnDemandPage
                if (isOnDemandPage) {
                    // Enforce AACP-First: lock A2DP/HFP before paging PSM 0x1001 so the OS never steals audio first.
                    setAudioGate(AudioGateMode.BLOCK_STEALTH_CONTROL)
                }
                // Needs BLUETOOTH_SCAN, which the app no longer asks for.
                runCatching{if(adapter.isDiscovering)adapter.cancelDiscovery()}
                DeviceRepository.update{
                    val refresh=it.controlRefreshUntil>SystemClock.elapsedRealtime()
                    it.copy(status=text(R.string.opening_control_channel),connected=false,
                        controls=if(refresh)it.controls else emptyMap(),equalizer=if(refresh)it.equalizer else null,
                        controlRefreshUntil=if(refresh)it.controlRefreshUntil else 0)
                }
                val opened=ClassicTransport.create(adapter,target)
                val direct = Transport.Direct(sessionSequence.incrementAndGet(), opened)
                current = direct
                transport = direct
                if (!hub.canOpenDirect(target.address, allowOnDemand = isOnDemandPage)) continue
                val pageTimeoutMs = if (isOnDemandPage) ON_DEMAND_PAGE_TIMEOUT_MS else 12000L
                val timeout=scope.launch{delay(pageTimeoutMs);if(!opened.isConnected)runCatching{opened.close()}}
                try{opened.connect()}finally{timeout.cancel()}
                if (hub.nativeAacp.value != null) continue
                synchronized(wakePolicy) { wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime()) }
                activePageAttempt = false
                markOpened(R.string.l2cap_connected)
                requestSettings(direct)
                directSettingsRequestedSession = direct.sequence
                delay(HANDSHAKE_INTERVAL_MS)
                write(direct, Aacp.keyRequest(1))
                write(direct, Aacp.keyRequest(4))
                scope.launch {
                    delay(350L)
                    if (transport === direct) flushDeferredControlIfReady()
                }
                // An accepted channel can stay silent after the handshake. A blocking read never
                // returns then, so closing the socket is what lets the loop reconnect.
                val received=AtomicBoolean(false)
                val settled=AtomicBoolean(false)
                watchdog=scope.launch{
                    delay(2_200L)
                    if (!settled.get() && opened.isConnected) {
                        runCatching {
                            requestSettings(direct)
                            write(direct, Aacp.keyRequest(1))
                        }
                    }
                    delay(SILENT_HANDSHAKE_MS - 2_200L)
                    val heard=received.get()
                    if (!heard) {
                        silent.set(true)
                        DeviceRepository.log(strings(R.string.handshake_retry, SILENT_HANDSHAKE_MS/1000, strings(R.string.no_response)))
                        runCatching{opened.close()}
                        return@launch
                    }
                    if (!settled.get()) {
                        delay(HEARD_SETTLE_GRACE_MS)
                        if (!settled.get() && silentRetries < SILENT_RETRIES) {
                            silent.set(true)
                            DeviceRepository.log(strings(R.string.handshake_retry, (SILENT_HANDSHAKE_MS + HEARD_SETTLE_GRACE_MS) / 1000, strings(R.string.settings_not_received)))
                            runCatching{opened.close()}
                        }
                    }
                }
                val framer=AacpFramer(); val buffer=ByteArray(65536)
                while(scope.isActive) {
                    val count=opened.inputStream.read(buffer)
                    if(count<=0)throw IOException(strings(R.string.control_channel_closed))
                    if (!received.getAndSet(true)) {
                        val preview = (0 until minOf(count, 6)).joinToString(" ") { "%02x".format(buffer[it].toInt() and 0xFF) }
                        DeviceRepository.log("L2CAP first RX len=$count head=$preview")
                    }
                    for(packet in framer.feed(buffer.copyOf(count))){
                        if (!settled.get() && packet.size >= 6) {
                            val hdr = "%02x%02x".format(packet[0].toInt() and 0xFF, packet[4].toInt() and 0xFF)
                            DeviceRepository.log("AACP RX frame len=${packet.size} hdr_op=$hdr")
                        }
                        if (onPacket(packet, direct.sequence) && !settled.getAndSet(true)) {
                            watchdog.cancel()
                            silentRetries = 0
                        }
                    }
                }
            } catch(e:Exception) {
                if(!scope.isActive)break
                if (activePageAttempt) {
                    activePageAttempt = false
                    val backoffMs = synchronized(wakePolicy) { wakePolicy.onPageFailed(SystemClock.elapsedRealtime()) }
                    DeviceRepository.log("OnDemand L2CAP page failed (${e.message ?: e.javaClass.simpleName}); backoff=${backoffMs}ms")
                    scope.launch {
                        val yielded = DeviceRepository.state.value.smartRoutingState.yieldedToPeer
                        setAudioGate(if (yielded) AudioGateMode.BLOCK_YIELDED else AudioGateMode.ALLOW)
                    }
                    onPageFailed()
                }
                val forReadback = commands.disconnected { preserve ->
                    DeviceRepository.update{
                        val refresh=preserve&&it.controlRefreshUntil>SystemClock.elapsedRealtime()
                        it.copy(connected=false,status=if(preserve)text(R.string.reading_settings)else text(R.string.waiting_reconnect, e.message ?: text(R.string.connection_failed)),
                            controls=if(refresh)it.controls else emptyMap(),equalizer=if(refresh)it.equalizer else null,
                            controlRefreshUntil=if(refresh)it.controlRefreshUntil else 0,
                            pending=if(preserve)it.pending-ControlCommands.ADAPTIVE else emptySet(),adaptiveTarget=null)
                    }
                }
                listener.onLost(forReadback)
                if (!forReadback) DeviceRepository.log(strings(R.string.control_connection_log, e.message ?: e.javaClass.simpleName))
                FrameworkBridge.publish(); DeviceRepository.saveDiagnostics()
            } finally {
                watchdog?.cancel()
                if (current is Transport.Direct && directSettingsRequestedSession == current.sequence) {
                    directSettingsRequestedSession = 0L
                }
                if (transport === current) transport = null
                if (current is Transport.Direct) runCatching { current.socket.close() }
            }
            if ((current is Transport.Native && hub.nativeAacp.value !== current.link) ||
                (current !is Transport.Native && hub.nativeAacp.value != null)) {
                attempts = 0
                continue
            }
            if(silent.get()&&silentRetries<SILENT_RETRIES){
                // 2, 4 and 8 seconds; a lid open or an ACL connection retries at once.
                withTimeoutOrNull(2000L shl silentRetries++){reconnect.receive()}
                continue
            }
            attempts++
            val requested=if(attempts<2)withTimeoutOrNull(2000){reconnect.receive()} else {
                DeviceRepository.update{it.copy(status=text(R.string.waiting_lid_or_bluetooth))}
                DeviceRepository.saveDiagnostics()
                reconnect.receive()
            }
            if(requested!=null)attempts=0
        }
    }

    private fun markOpened(log: Int): Boolean {
        synchronized(wakePolicy) { wakePolicy.onPageSucceeded(SystemClock.elapsedRealtime()) }
        val wasReadback = commands.opened()
        DeviceRepository.log(strings(log))
        DeviceRepository.update { it.copy(status = text(R.string.reading_earbud_state), connected = true) }
        listener.onOpened(wasReadback)
        return wasReadback
    }

    /** True once the headset has reported its settings or identity. */
    private fun onPacket(packet: ByteArray, session: Long): Boolean {
        if (packet[4].toInt() == 0x17) {
            listener.onSpatialPacket(packet)
            return false
        }
        if (packet.size >= 8 && packet[4].toInt() == 0x4b && packet[5].toInt() == 0) {
            DeviceRepository.update { it.copy(conversation = it.conversation.copy(wirePackets = it.conversation.wirePackets + 1)) }
            val length = (packet[6].toInt() and 255) or ((packet[7].toInt() and 255) shl 8)
            DeviceRepository.log(strings(R.string.conversation_raw_packet, packet.size, length))
        }
        val event = Aacp.decode(packet) ?: return false
        listener.onEvent(event, session)
        val allowAutoNativeHandoff = synchronized(wakePolicy) { wakePolicy.intent == WakeIntent.PASSIVE } && deferredControl == null
        if (allowAutoNativeHandoff && event is Event.Information && transport is Transport.Direct && nativeHandoffRequested.compareAndSet(false, true)) {
            scope.launch {
                if (hub.prepareNativeHandoff()) {
                    delay(250)
                    reconnectNow()
                } else {
                    nativeHandoffRequested.set(false)
                }
            }
        }
        return event is Event.Information || event is Event.Control ||
            event is Event.Batteries || event is Event.ConnectedDevices ||
            event is Event.AudioSource || event is Event.SmartRouting
    }

    private companion object {
        const val HANDSHAKE_INTERVAL_MS = 200L
        const val NATIVE_SETTING_READBACK_MS = 500L
        const val SILENT_HANDSHAKE_MS=5000L
        const val HEARD_SETTLE_GRACE_MS = 5000L
        const val SILENT_RETRIES=3
        const val AUDIO_WAIT_MS=3000L
        const val PHONE_RECHECK_MS=5000L
        const val ON_DEMAND_PAGE_TIMEOUT_MS = 8_000L
        const val DEFERRED_CONTROL_TTL_MS = 30_000L
    }

    private fun phoneInUse():Boolean {
        if(DeviceRepository.pagesVisible.value <= 0) return false
        val power=context.getSystemService(PowerManager::class.java)
        val keyguard=context.getSystemService(KeyguardManager::class.java)
        return power?.isInteractive==true && keyguard?.isKeyguardLocked!=true
    }
}
