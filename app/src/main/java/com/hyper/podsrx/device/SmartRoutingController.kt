/* SPDX-License-Identifier: GPL-3.0-or-later
 * Smart Routing coordination derived from LibrePods, Copyright (C) 2025 LibrePods contributors.
 * Adapted for HyperPods-X using SpatialHost privileged audio routing and pure-Kotlin SmartRoutingPolicy.
 */
package com.hyper.podsrx.device

import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import com.hyper.podsrx.R
import com.hyper.podsrx.i18n.stringResolver
import com.hyper.podsrx.protocol.Event
import com.hyper.podsrx.protocol.SmartRoutingAction
import com.hyper.podsrx.protocol.SmartRoutingCodec
import com.hyper.podsrx.protocol.SmartRoutingPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coordinates AirPods multipoint / Smart Routing over AACP when Apple VendorID spoofing is active.
 * Uses SpatialHost (com.android.bluetooth) to obtain the local Bluetooth MAC and switch A2DP/HFP routes.
 */
class SmartRoutingController(
    context: Context,
    private val scope: CoroutineScope,
    private val write: (ByteArray) -> Boolean,
    private val setAudioRoute: suspend (Boolean) -> Boolean,
    private val isAudioConnected: () -> Boolean = { true },
) {
    private val strings = context.stringResolver()
    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val policy = SmartRoutingPolicy()

    private var closed = false
    private var playbackRegistered = false
    private var modeRegistered = false
    private var lastMusicActive = false
    private var lastAudioMode = AudioManager.MODE_NORMAL
    private var yieldCooldownUntil = 0L
    private var mutedForTakeOver = false

    private val unmuteTimeout = Runnable { unmuteAfterTakeOver() }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            onAudioActivityChanged()
        }
    }

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        handler.post {
            val enteringCall = mode != AudioManager.MODE_NORMAL && lastAudioMode == AudioManager.MODE_NORMAL
            lastAudioMode = mode
            if (enteringCall && isActive() && isReadyForAutoTakeOver()) {
                takeOver(manual = false)
            }
        }
    }

    init {
        lastMusicActive = audio.isMusicActive
        lastAudioMode = audio.mode
        runCatching {
            audio.registerAudioPlaybackCallback(playbackCallback, handler)
            playbackRegistered = true
        }
        runCatching {
            audio.addOnModeChangedListener(context.mainExecutor, modeListener)
            modeRegistered = true
        }
    }

    fun onConnectedDevices(event: Event.ConnectedDevices) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onConnectedDevices(selfMac, event)
        val snap = publishSnapshot(selfMac)
        DeviceRepository.log("SmartRouting 0x2E: peers=${event.devices.size} remote=${snap.remotePeerCount} owns=${snap.ownsConnection} validMac=${SmartRoutingCodec.isValidMac(selfMac)}")
        dispatch(actions)
    }

    fun onControl(event: Event.Control) = onMain {
        if (event.id != SmartRoutingCodec.OWNS_CONNECTION_ID) return@onMain
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onControl(event)
        publishSnapshot(selfMac)
        DeviceRepository.log("SmartRouting 0x06: owns=${event.value.firstOrNull()}")
        dispatch(actions)
    }

    fun onAudioSource(event: Event.AudioSource) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onAudioSource(selfMac, event)
        val snap = publishSnapshot(selfMac)
        DeviceRepository.log("SmartRouting 0x0E: state=${event.state} remote=${snap.audioSourceIsRemote} validMac=${SmartRoutingCodec.isValidMac(selfMac)}")
        dispatch(actions)
    }

    fun onSmartRouting(event: Event.SmartRouting) = onMain {
        if (!isActive()) return@onMain
        val selfMac = localMac()
        val actions = policy.onSmartRouting(event)
        publishSnapshot(selfMac)
        DeviceRepository.log("SmartRouting 0x11: $event")
        dispatch(actions)
    }

    fun takeOver(manual: Boolean, reverse: Boolean = false) = onMain {
        if (!isActive()) {
            if (manual) DeviceRepository.message(R.string.smart_routing_requires_vendor_spoof)
            return@onMain
        }
        val selfMac = localMac()
        if (!SmartRoutingCodec.isValidMac(selfMac)) {
            if (manual) DeviceRepository.message(R.string.smart_routing_local_mac_unavailable)
            return@onMain
        }
        val localAudio = isAudioConnected()
        val actions = policy.requestTakeOver(selfMac, manual = manual, reverse = reverse, localAudioConnected = localAudio)
        publishSnapshot(selfMac)
        if (actions.isEmpty()) {
            val snap = policy.snapshot(selfMac)
            DeviceRepository.log("SmartRouting takeover skipped: manual=$manual audio=$localAudio owns=${snap.ownsConnection} remote=${snap.audioSourceIsRemote} yielded=${snap.yieldedToPeer} blocked=${snap.blockedByReverse}")
        } else if (!localAudio && actions.any { it is SmartRoutingAction.ConnectAudio }) {
            muteDuringTakeOver()
        }
        dispatch(actions)
    }

    fun onAudioRouteActive() = onMain {
        if (!mutedForTakeOver) return@onMain
        handler.removeCallbacks(unmuteTimeout)
        handler.postDelayed(unmuteTimeout, UNMUTE_SETTLE_MS)
    }

    fun disconnected() = onMain {
        unmuteAfterTakeOver()
        policy.reset()
        yieldCooldownUntil = 0L
        DeviceRepository.update { it.copy(smartRoutingState = policy.snapshot(localMac())) }
    }

    fun close() {
        closed = true
        unmuteAfterTakeOver()
        handler.removeCallbacksAndMessages(null)
        if (playbackRegistered) {
            runCatching { audio.unregisterAudioPlaybackCallback(playbackCallback) }
            playbackRegistered = false
        }
        if (modeRegistered) {
            runCatching { audio.removeOnModeChangedListener(modeListener) }
            modeRegistered = false
        }
    }

    private fun onAudioActivityChanged() {
        val nowActive = audio.isMusicActive
        val started = nowActive && !lastMusicActive
        lastMusicActive = nowActive
        if (!started) return
        val active = isActive()
        val cooling = SystemClock.elapsedRealtime() < yieldCooldownUntil
        val ready = isReadyForAutoTakeOver()
        DeviceRepository.log("SmartRouting playback started: active=$active cooling=$cooling ready=$ready")
        if (!active || cooling || !ready) return
        takeOver(manual = false)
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
                    yieldCooldownUntil = SystemClock.elapsedRealtime() + YIELD_COOLDOWN_MS
                    pauseLocalMedia()
                }
                SmartRoutingAction.DisconnectAudio -> {
                    unmuteAfterTakeOver()
                    yieldCooldownUntil = SystemClock.elapsedRealtime() + YIELD_COOLDOWN_MS
                    asyncActions += action
                }
                SmartRoutingAction.ConnectAudio -> asyncActions += action
                is SmartRoutingAction.YieldedToPeer -> {
                    val peer = action.peerHint ?: strings(R.string.smart_routing_other_device)
                    DeviceRepository.log(strings(R.string.smart_routing_yielded_log, peer))
                }
                SmartRoutingAction.ClaimedAudio -> {
                    DeviceRepository.log(strings(R.string.smart_routing_claimed_log))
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
                        val ok = setAudioRoute(true)
                        DeviceRepository.log("SmartRouting audio route connect ok=$ok")
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun pauseLocalMedia() {
        if (!audio.isMusicActive) return
        val now = SystemClock.uptimeMillis()
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        }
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

    private fun onMain(block: () -> Unit) {
        if (closed) return
        if (Looper.myLooper() == Looper.getMainLooper()) block() else handler.post { if (!closed) block() }
    }

    companion object {
        private const val YIELD_COOLDOWN_MS = 3_000L
        private const val CONNECT_AFTER_HIJACK_MS = 30L
        private const val UNMUTE_SETTLE_MS = 120L
        private const val TAKEOVER_MUTE_TIMEOUT_MS = 2_500L
    }
}
