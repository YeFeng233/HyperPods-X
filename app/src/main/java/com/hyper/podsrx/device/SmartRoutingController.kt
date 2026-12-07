/* SPDX-License-Identifier: GPL-3.0-or-later
 * Smart Routing coordination derived from LibrePods, Copyright (C) 2025 LibrePods contributors.
 * Adapted for HyperPods-X using SpatialHost privileged audio routing and pure-Kotlin SmartRoutingPolicy.
 */
package com.hyper.podsrx.device

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.protocol.AudioGateMode
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.HeadsetPresence
import com.hyper.podsrx.protocol.OnDemandRoutingPolicy
import com.hyper.podsrx.protocol.PlaybackWakeDecision
import com.hyper.podsrx.protocol.SmartRoutingAction
import com.hyper.podsrx.protocol.SmartRoutingBannerEffect
import com.hyper.podsrx.protocol.SmartRoutingCodec
import com.hyper.podsrx.protocol.SmartRoutingPolicy
import com.hyper.podsrx.protocol.SmartRoutingYieldBanner
import com.hyper.podsrx.protocol.WakeIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates AirPods multipoint / Smart Routing over AACP when Apple VendorID spoofing is active.
 * Supports dormant BLE-only standby, stealth AACP-first control wakes, and on-demand audio takeover.
 */
class SmartRoutingController(
    context: Context,
    private val scope: CoroutineScope,
    private val write: (ByteArray) -> Boolean,
    private val setAudioRoute: suspend (Boolean) -> Boolean,
    private val isAudioConnected: () -> Boolean = { true },
    private val showYieldIsland: (String?) -> Unit = {},
    private val dismissYieldIsland: () -> Unit = {},
    private val wakePolicy: OnDemandRoutingPolicy = OnDemandRoutingPolicy(),
    private val setAudioGate: suspend (AudioGateMode) -> Boolean = { true },
    private val requestWake: (WakeIntent, Boolean, Boolean) -> Boolean = { _, _, _ -> false },
    private val retireStandby: suspend () -> Unit = {},
    private val hasPendingControlWork: () -> Boolean = { false },
) {
    private data class PendingWake(val manual: Boolean, val reverse: Boolean, val requestedAtMs: Long)

    private val strings = context.stringResolver()
    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val policy = SmartRoutingPolicy()
    private val yieldBanner = SmartRoutingYieldBanner()

    private var closed = false
    private var yieldCooldownUntil = 0L
    private var takeOverGraceUntil = 0L
    private var disconnectPendingUntil = 0L
    private var mutedForTakeOver = false
    private var hostMusicActive = false
    private var pendingWake: PendingWake? = null
    private var ownsSeen = false
    private var peersSeen = false

    private val unmuteTimeout = Runnable { unmuteAfterTakeOver() }
    private val retryPlaybackAfterCooldown = Runnable { retryPendingPlayback() }
    private val playbackDebounceRunnable = Runnable { evaluateDebouncedPlayback() }
    private val settleWakeRunnable = Runnable { executePendingTakeOver() }
    private val expireWakeRunnable = Runnable { expirePendingWake() }
    private val standbyRetireRunnable = Runnable { maybeRetireStandby() }
    private val idleAudioReleaseRunnable = Runnable { releaseIdleAudio("media-idle") }

    fun onControlOpened() = onMain {
        ownsSeen = false
        peersSeen = false
        if (pendingWake != null) {
            handler.removeCallbacks(settleWakeRunnable)
            handler.postDelayed(settleWakeRunnable, WAKE_SETTLE_MS)
        }
        scheduleStandbyRetirementCheck()
    }

    fun onPageFailed() = onMain {
        if (pendingWake != null) {
            DeviceRepository.log("SmartRouting cleared pending takeover after page failure")
        }
        clearPendingWake()
    }

    fun onWakeRequest(takeOver: Boolean, command: String? = null, value: Int = 0) = onMain {
        if (!canOperate()) return@onMain
        if (takeOver) {
            takeOver(manual = true)
            return@onMain
        }
        if (command == "anc" && value in 1..4) {
            PodsService.setControl(com.hyper.podsrx.protocol.ControlCommands.MODE, value)
            scheduleStandbyRetirementCheck()
            return@onMain
        }
        if (DeviceRepository.state.value.connected) {
            synchronized(wakePolicy) { wakePolicy.touchStealthActivity(SystemClock.elapsedRealtime()) }
            scheduleStandbyRetirementCheck()
            return@onMain
        }
        DeviceRepository.log("SmartRouting waking stealth AACP-first session for remote control")
        scope.launch {
            setAudioGate(AudioGateMode.BLOCK_STEALTH_CONTROL)
            requestWake(WakeIntent.STEALTH_CONTROL, true, false)
        }
        scheduleStandbyRetirementCheck()
    }

    fun onConnectedDevices(event: Event.ConnectedDevices) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onConnectedDevices(selfMac, event)
        val snap = publishSnapshot(selfMac)
        peersSeen = true
        DeviceRepository.log("SmartRouting 0x2E: peers=${event.devices.size} remote=${snap.remotePeerCount} owns=${snap.ownsConnection} validMac=${SmartRoutingCodec.isValidMac(selfMac)}")
        dispatch(actions)
        if (pendingWake != null && (ownsSeen || snap.remotePeerCount > 0)) {
            handler.removeCallbacks(settleWakeRunnable)
            executePendingTakeOver()
        }
    }

    fun onControl(event: Event.Control) = onMain {
        if (event.id != SmartRoutingCodec.OWNS_CONNECTION_ID) return@onMain
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onControl(event)
        val snap = publishSnapshot(selfMac)
        ownsSeen = true
        val now = SystemClock.elapsedRealtime()
        if (snap.ownsConnection == true) {
            synchronized(wakePolicy) { wakePolicy.onReclaimedOrAudioConnected() }
            applyBanner(yieldBanner.onReclaimedOrDisconnected())
        } else if (snap.yieldedToPeer) {
            synchronized(wakePolicy) { wakePolicy.onYielded(now) }
        }
        DeviceRepository.log("SmartRouting 0x06: owns=${event.value.firstOrNull()}")
        dispatch(actions)
        if (pendingWake != null && peersSeen) {
            handler.removeCallbacks(settleWakeRunnable)
            executePendingTakeOver()
        }
        scheduleStandbyRetirementCheck()
    }

    fun onAudioSource(event: Event.AudioSource) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val remoteEvent = event.state != 0 && event.mac.isNotEmpty() &&
            selfMac.isNotEmpty() && !event.mac.equals(selfMac, ignoreCase = true)
        if (!remoteEvent) takeOverGraceUntil = 0L
        val suppressYield = remoteEvent && SystemClock.elapsedRealtime() < takeOverGraceUntil
        val localAudio = isAudioConnected() && SystemClock.elapsedRealtime() >= disconnectPendingUntil
        val actions = policy.onAudioSource(
            selfMac,
            event,
            localAudioConnected = localAudio,
            suppressYield = suppressYield,
        )
        val snap = publishSnapshot(selfMac)
        if (snap.yieldedToPeer) {
            synchronized(wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()) }
        }
        DeviceRepository.log("SmartRouting 0x0E: state=${event.state} remote=${snap.audioSourceIsRemote} audio=$localAudio grace=$suppressYield validMac=${SmartRoutingCodec.isValidMac(selfMac)}")
        dispatch(actions)
        scheduleStandbyRetirementCheck()
    }

    fun onSmartRouting(event: Event.SmartRouting) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onSmartRouting(event)
        val snap = publishSnapshot(selfMac)
        if (snap.yieldedToPeer) {
            synchronized(wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()) }
        }
        DeviceRepository.log("SmartRouting 0x11: $event")
        dispatch(actions)
        scheduleStandbyRetirementCheck()
    }

    fun takeOver(manual: Boolean, reverse: Boolean = false) = onMain {
        if (!canOperate()) {
            if (manual) DeviceRepository.message(R.string.smart_routing_requires_vendor_spoof)
            return@onMain
        }
        val selfMac = localMac()
        if (!SmartRoutingCodec.isValidMac(selfMac)) {
            if (manual) DeviceRepository.message(R.string.smart_routing_local_mac_unavailable)
            return@onMain
        }
        val connected = DeviceRepository.state.value.connected
        if (!connected) {
            beginOnDemandTakeOver(manual = manual, reverse = reverse)
            return@onMain
        }
        if (!manual && !reverse && !isReadyForAutoTakeOver()) {
            DeviceRepository.log("SmartRouting skipped automatic takeover while out of ear")
            return@onMain
        }
        val localAudio = isAudioConnected()
        val actions = policy.requestTakeOver(selfMac, manual = manual, reverse = reverse, localAudioConnected = localAudio)
        publishSnapshot(selfMac)
        if (actions.isEmpty()) {
            val snap = policy.snapshot(selfMac)
            DeviceRepository.log("SmartRouting takeover skipped: manual=$manual audio=$localAudio owns=${snap.ownsConnection} remote=${snap.audioSourceIsRemote} yielded=${snap.yieldedToPeer} blocked=${snap.blockedByReverse}")
        } else {
            handler.removeCallbacks(idleAudioReleaseRunnable)
            synchronized(wakePolicy) { wakePolicy.onReclaimedOrAudioConnected() }
            takeOverGraceUntil = SystemClock.elapsedRealtime() + TAKEOVER_AUDIO_SOURCE_GRACE_MS
            if (!localAudio && actions.any { it is SmartRoutingAction.ConnectAudio }) {
                muteDuringTakeOver()
            }
        }
        dispatch(actions)
        scheduleStandbyRetirementCheck()
    }

    fun onAudioRouteConnected() = onMain {
        disconnectPendingUntil = 0L
        synchronized(wakePolicy) { wakePolicy.onReclaimedOrAudioConnected() }
        scheduleStandbyRetirementCheck()
        scheduleIdleAudioReleaseIfSilent()
        if (!isActive()) return@onMain
        if (SystemClock.elapsedRealtime() < takeOverGraceUntil) return@onMain
        val selfMac = localMac()
        val actions = policy.onLocalAudioConnected(selfMac)
        if (actions.isEmpty()) return@onMain
        publishSnapshot(selfMac)
        DeviceRepository.log("SmartRouting yielding newly connected audio route to active remote source")
        dispatch(actions)
        scheduleStandbyRetirementCheck()
    }

    fun onAudioRouteDisconnected() = onMain {
        disconnectPendingUntil = 0L
        handler.removeCallbacks(idleAudioReleaseRunnable)
        if (policy.snapshot(localMac()).yieldedToPeer) {
            synchronized(wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()) }
        }
        scheduleStandbyRetirementCheck()
    }

    fun onScreenOff() = onMain {
        if (!canOperate()) return@onMain
        handler.removeCallbacks(playbackDebounceRunnable)
        handler.removeCallbacks(idleAudioReleaseRunnable)
        if (!hostMusicActive && audio.mode == AudioManager.MODE_NORMAL && isAudioConnected()) {
            releaseIdleAudio("screen-off")
        }
    }

    fun onScreenOn() = onMain {
        if (!canOperate()) return@onMain
        val s = DeviceRepository.state.value
        if (s.connected || isAudioConnected() || pendingWake != null) return@onMain
        val now = SystemClock.elapsedRealtime()
        val presence = currentPresence(now, s)
        if (!presence.nearby || presence.allInCase || !presence.inEarKnown || !presence.inEar) return@onMain
        if (!presence.allowsAutoAudioTakeOver(now, enteringCall = false)) return@onMain
        DeviceRepository.log("SmartRouting pre-warming stealth AACP link on screen-on while in-ear")
        scope.launch {
            setAudioGate(AudioGateMode.BLOCK_STEALTH_CONTROL)
            requestWake(WakeIntent.STEALTH_CONTROL, false, false)
        }
        scheduleStandbyRetirementCheck()
    }

    fun onAudioRouteActive() = onMain {
        if (!mutedForTakeOver) return@onMain
        handler.removeCallbacks(unmuteTimeout)
        handler.postDelayed(unmuteTimeout, UNMUTE_SETTLE_MS)
    }

    fun disconnected() = onMain {
        unmuteAfterTakeOver()
        handler.removeCallbacks(retryPlaybackAfterCooldown)
        handler.removeCallbacks(standbyRetireRunnable)
        handler.removeCallbacks(settleWakeRunnable)
        policy.reset()
        ownsSeen = false
        peersSeen = false
        applyBanner(yieldBanner.onReclaimedOrDisconnected())
        yieldCooldownUntil = 0L
        takeOverGraceUntil = 0L
        disconnectPendingUntil = 0L
        DeviceRepository.update { it.copy(smartRoutingState = policy.snapshot(localMac())) }
    }

    fun onHostAudioActivity(musicActive: Boolean, enteringCall: Boolean) = onMain {
        hostMusicActive = musicActive
        if (!canOperate()) return@onMain
        if (musicActive || enteringCall) {
            handler.removeCallbacks(idleAudioReleaseRunnable)
        } else {
            scheduleIdleAudioReleaseIfSilent()
        }
        val now = SystemClock.elapsedRealtime()
        val s = DeviceRepository.state.value
        val presence = currentPresence(now, s)
        val decision = synchronized(wakePolicy) {
            wakePolicy.evaluatePlaybackActivity(musicActive, enteringCall, presence, s.connected, now)
        }
        when (decision) {
            PlaybackWakeDecision.None -> {
                if (!musicActive) handler.removeCallbacks(playbackDebounceRunnable)
            }
            is PlaybackWakeDecision.DebounceWait -> {
                handler.removeCallbacks(playbackDebounceRunnable)
                handler.postDelayed(playbackDebounceRunnable, decision.delayMs)
            }
            PlaybackWakeDecision.WakeTakeOver -> {
                triggerAutoTakeOver(enteringCall = enteringCall)
            }
        }
    }

    fun close() {
        closed = true
        unmuteAfterTakeOver()
        clearPendingWake()
        yieldBanner.reset()
        dismissYieldIsland()
        handler.removeCallbacksAndMessages(null)
    }

    private fun evaluateDebouncedPlayback() {
        if (closed || !hostMusicActive || !canOperate()) return
        val now = SystemClock.elapsedRealtime()
        val s = DeviceRepository.state.value
        val presence = currentPresence(now, s)
        val decision = synchronized(wakePolicy) {
            wakePolicy.evaluatePlaybackActivity(true, false, presence, s.connected, now)
        }
        if (decision is PlaybackWakeDecision.WakeTakeOver) {
            triggerAutoTakeOver(enteringCall = false)
        }
    }

    private fun triggerAutoTakeOver(enteringCall: Boolean) {
        val s = DeviceRepository.state.value
        val remainingCooldown = yieldCooldownUntil - SystemClock.elapsedRealtime()
        val cooling = remainingCooldown > 0
        val ready = enteringCall || isReadyForAutoTakeOver()
        DeviceRepository.log(
            "SmartRouting host audio activity: connected=${s.connected} cooling=$cooling ready=$ready call=$enteringCall",
        )
        if (!ready) return
        if (!enteringCall && cooling) {
            handler.removeCallbacks(retryPlaybackAfterCooldown)
            handler.postDelayed(retryPlaybackAfterCooldown, remainingCooldown + COOLDOWN_RETRY_MARGIN_MS)
            return
        }
        takeOver(manual = false)
    }

    private fun retryPendingPlayback() {
        if (closed || !hostMusicActive) return
        if (!canOperate()) return
        if (SystemClock.elapsedRealtime() < yieldCooldownUntil) return
        val now = SystemClock.elapsedRealtime()
        val s = DeviceRepository.state.value
        val presence = currentPresence(now, s)
        val decision = synchronized(wakePolicy) {
            wakePolicy.evaluatePlaybackActivity(true, false, presence, s.connected, now)
        }
        if (decision is PlaybackWakeDecision.WakeTakeOver) {
            DeviceRepository.log("SmartRouting retrying playback takeover after cooldown")
            takeOver(manual = false)
        }
    }

    private fun scheduleIdleAudioReleaseIfSilent() {
        handler.removeCallbacks(idleAudioReleaseRunnable)
        if (closed || !canOperate() || hostMusicActive || audio.mode != AudioManager.MODE_NORMAL || !isAudioConnected()) return
        handler.postDelayed(idleAudioReleaseRunnable, IDLE_AUDIO_RELEASE_MS)
    }

    private fun releaseIdleAudio(reason: String) {
        handler.removeCallbacks(idleAudioReleaseRunnable)
        if (closed || !canOperate() || hostMusicActive || audio.mode != AudioManager.MODE_NORMAL || !isAudioConnected()) return
        DeviceRepository.log("SmartRouting releasing idle audio route ($reason) to prevent system sound hijack")
        unmuteAfterTakeOver()
        takeOverGraceUntil = 0L
        disconnectPendingUntil = SystemClock.elapsedRealtime() + DISCONNECT_PENDING_MS
        synchronized(wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()) }
        scope.launch {
            setAudioGate(AudioGateMode.BLOCK_YIELDED)
            val ok = setAudioRoute(false)
            DeviceRepository.log("SmartRouting idle audio release ($reason) ok=$ok")
        }
        scheduleStandbyRetirementCheck()
    }

    private fun beginOnDemandTakeOver(manual: Boolean, reverse: Boolean) {
        val now = SystemClock.elapsedRealtime()
        pendingWake = PendingWake(manual = manual, reverse = reverse, requestedAtMs = now)
        handler.removeCallbacks(expireWakeRunnable)
        handler.postDelayed(expireWakeRunnable, ON_DEMAND_WAKE_EXPIRE_MS)
        DeviceRepository.log("SmartRouting initiating on-demand AACP-first wake: manual=$manual reverse=$reverse")
        scope.launch {
            setAudioGate(AudioGateMode.BLOCK_STEALTH_CONTROL)
            if (!requestWake(WakeIntent.AUDIO_TAKEOVER, manual, reverse)) {
                DeviceRepository.log("SmartRouting on-demand wake suppressed by backoff")
                onMain { clearPendingWake() }
            }
        }
    }

    private fun executePendingTakeOver() {
        val pending = pendingWake ?: return
        clearPendingWake()
        if (!DeviceRepository.state.value.connected || !canOperate()) return
        val selfMac = localMac()
        if (!pending.manual && !pending.reverse && policy.isRemoteCallActive(selfMac)) {
            DeviceRepository.log("SmartRouting aborted auto takeover: remote call active on peer")
            synchronized(wakePolicy) { wakePolicy.onYielded(SystemClock.elapsedRealtime()) }
            scope.launch { setAudioGate(AudioGateMode.BLOCK_YIELDED) }
            scheduleStandbyRetirementCheck()
            return
        }
        takeOver(manual = pending.manual, reverse = pending.reverse)
    }

    private fun expirePendingWake() {
        val pending = pendingWake ?: return
        if (SystemClock.elapsedRealtime() - pending.requestedAtMs >= ON_DEMAND_WAKE_EXPIRE_MS) {
            DeviceRepository.log("SmartRouting on-demand wake timed out")
            clearPendingWake()
        }
    }

    private fun clearPendingWake() {
        pendingWake = null
        handler.removeCallbacks(settleWakeRunnable)
        handler.removeCallbacks(expireWakeRunnable)
    }

    private fun scheduleStandbyRetirementCheck() {
        handler.removeCallbacks(standbyRetireRunnable)
        val s = DeviceRepository.state.value
        val delayMs = synchronized(wakePolicy) {
            wakePolicy.standbyRetireDelayMs(
                controlConnected = s.connected,
                audioConnected = isAudioConnected(),
                hasPendingControls = pendingWake != null || hasPendingControlWork(),
                nowMs = SystemClock.elapsedRealtime(),
            )
        } ?: return
        handler.postDelayed(standbyRetireRunnable, delayMs)
    }

    private fun maybeRetireStandby() {
        if (closed || !canOperate()) return
        val s = DeviceRepository.state.value
        val delayMs = synchronized(wakePolicy) {
            wakePolicy.standbyRetireDelayMs(
                controlConnected = s.connected,
                audioConnected = isAudioConnected(),
                hasPendingControls = pendingWake != null || hasPendingControlWork(),
                nowMs = SystemClock.elapsedRealtime(),
            )
        } ?: return
        if (delayMs > 0L) {
            handler.postDelayed(standbyRetireRunnable, delayMs)
            return
        }
        scope.launch {
            setAudioGate(AudioGateMode.ALLOW)
            retireStandby()
        }
    }

    private fun currentPresence(nowMs: Long, s: PodsState): HeadsetPresence = HeadsetPresence.fromReadings(
        lidOpen = s.lidOpen,
        leftCharging = s.batteries[4]?.charging,
        rightCharging = s.batteries[2]?.charging,
        inEarCount = s.wearing?.inEarCount,
        lastHeardMs = if (s.connected) nowMs else s.lastHeardElapsedMs,
    )

    private fun canOperate(): Boolean {
        val s = DeviceRepository.state.value
        return !closed && s.vendorSpoof && s.smartRouting && s.address.isNotBlank()
    }

    private fun isActive(): Boolean {
        val s = DeviceRepository.state.value
        return !closed && s.connected && s.vendorSpoof && s.smartRouting
    }

    private fun isReadyForAutoTakeOver(): Boolean {
        val s = DeviceRepository.state.value
        val wearing = s.wearing
        // Require at least one bud in ear if wearing state is known; otherwise allow takeover.
        return wearing == null || wearing.inEarCount > 0
    }

    private fun localMac(): String = DeviceRepository.state.value.localBluetoothMac

    private fun publishSnapshot(selfMac: String): com.hyper.podsrx.protocol.SmartRoutingSnapshot {
        val snap = policy.snapshot(selfMac)
        DeviceRepository.update { it.copy(smartRoutingState = snap) }
        return snap
    }

    private fun dispatch(actions: List<SmartRoutingAction>) {
        if (actions.isEmpty()) return
        val asyncActions = mutableListOf<SmartRoutingAction>()
        for (action in actions) {
            when (action) {
                is SmartRoutingAction.Send -> asyncActions += action
                SmartRoutingAction.PauseLocalMedia -> {
                    handler.removeCallbacks(retryPlaybackAfterCooldown)
                    if (pauseLocalMedia()) {
                        yieldCooldownUntil = SystemClock.elapsedRealtime() + YIELD_COOLDOWN_MS
                    }
                }
                SmartRoutingAction.DisconnectAudio -> {
                    unmuteAfterTakeOver()
                    takeOverGraceUntil = 0L
                    disconnectPendingUntil = SystemClock.elapsedRealtime() + DISCONNECT_PENDING_MS
                    asyncActions += action
                }
                SmartRoutingAction.ConnectAudio -> {
                    disconnectPendingUntil = 0L
                    asyncActions += action
                }
                is SmartRoutingAction.YieldedToPeer -> {
                    val peer = action.peerHint ?: strings(R.string.smart_routing_other_device)
                    DeviceRepository.log(strings(R.string.smart_routing_yielded_log, peer))
                    applyBanner(yieldBanner.onYield(action.peerHint, action.reversed, SystemClock.elapsedRealtime()))
                }
                SmartRoutingAction.ClaimedAudio -> {
                    DeviceRepository.log(strings(R.string.smart_routing_claimed_log))
                    applyBanner(yieldBanner.onReclaimedOrDisconnected())
                }
            }
        }
        if (asyncActions.isEmpty()) return
        scope.launch {
            var sentPackets = false
            for (action in asyncActions) {
                when (action) {
                    is SmartRoutingAction.Send -> {
                        for (packet in action.packets) {
                            val ok = write(packet)
                            val opcode = if (packet.size > 4) (packet[4].toInt() and 0xFF).toString(16) else "?"
                            DeviceRepository.log("SmartRouting TX opcode=0x$opcode len=${packet.size} ok=$ok")
                        }
                        sentPackets = true
                    }
                    SmartRoutingAction.DisconnectAudio -> {
                        val ok = setAudioRoute(false)
                        DeviceRepository.log("SmartRouting audio route disconnect ok=$ok")
                    }
                    SmartRoutingAction.ConnectAudio -> {
                        if (sentPackets) delay(CONNECT_AFTER_HIJACK_MS)
                        setAudioGate(AudioGateMode.ALLOW)
                        val ok = setAudioRoute(true)
                        DeviceRepository.log("SmartRouting audio route connect ok=$ok")
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun pauseLocalMedia(): Boolean {
        if (!audio.isMusicActive) return false
        val now = SystemClock.uptimeMillis()
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        }
        return true
    }

    private fun muteDuringTakeOver() {
        if (mutedForTakeOver) return
        if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) return
        val ok = runCatching {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
        }.isSuccess
        if (!ok) return
        mutedForTakeOver = true
        handler.removeCallbacks(unmuteTimeout)
        handler.postDelayed(unmuteTimeout, TAKEOVER_MUTE_TIMEOUT_MS)
    }

    private fun unmuteAfterTakeOver() {
        handler.removeCallbacks(unmuteTimeout)
        if (!mutedForTakeOver) return
        mutedForTakeOver = false
        runCatching {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
        }
    }

    private fun applyBanner(effect: SmartRoutingBannerEffect) {
        when (effect) {
            is SmartRoutingBannerEffect.Show -> showYieldIsland(effect.peerHint)
            SmartRoutingBannerEffect.Dismiss -> dismissYieldIsland()
            SmartRoutingBannerEffect.None -> Unit
        }
    }

    private fun onMain(block: () -> Unit) {
        if (closed) return
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post { if (!closed) block() }
    }

    companion object {
        private const val YIELD_COOLDOWN_MS = 1_200L
        private const val COOLDOWN_RETRY_MARGIN_MS = 50L
        private const val DISCONNECT_PENDING_MS = 1_500L
        private const val TAKEOVER_AUDIO_SOURCE_GRACE_MS = 1_500L
        private const val CONNECT_AFTER_HIJACK_MS = 30L
        private const val UNMUTE_SETTLE_MS = 60L
        private const val TAKEOVER_MUTE_TIMEOUT_MS = 2_500L
        private const val WAKE_SETTLE_MS = 250L
        private const val IDLE_AUDIO_RELEASE_MS = 12_000L
        private const val ON_DEMAND_WAKE_EXPIRE_MS = 12_500L
    }
}
