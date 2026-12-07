/* SPDX-License-Identifier: GPL-3.0-or-later
 * Smart Routing / TiPi AACP packets derived from LibrePods, Copyright (C) 2025 LibrePods contributors.
 * HyperPods-X: pure-Kotlin bounded codec and deterministic routing policy, 2026.
 * See THIRD_PARTY.md and LICENSE for attribution and license terms.
 */
package com.hyper.podsrx.protocol

import java.io.ByteArrayOutputStream

/** Encodes Apple AACP Smart Routing (opcode 0x10) and ownership (control 0x06) packets. */
object SmartRoutingCodec {
    const val OWNS_CONNECTION_ID = 0x06
    const val OPCODE_SMART_ROUTING: Byte = 0x10

    private val MAC_REGEX = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

    fun isValidMac(mac: String): Boolean = mac.length == 17 && MAC_REGEX.matches(mac)

    fun ownsConnection(owns: Boolean): ByteArray =
        Aacp.control(OWNS_CONNECTION_ID, listOf(if (owns) 1 else 0))

    fun addTiPiDevice(selfMac: String, targetMac: String, deviceName: String = "Android"): ByteArray {
        require(isValidMac(selfMac) && isValidMac(targetMac))
        val name = sanitizedName(deviceName)
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("idleTime")
            write(0x08)
            putOpackString("newTipi")
            write(0x01)
            putOpackString("btAddress")
            putOpackString(selfMac.uppercase())
            putOpackString("btName")
            putOpackString(name)
            putOpackString("nearbyAudioScore")
            write(0x0E)
        }
    }

    fun mediaInfoNewDevice(selfMac: String, targetMac: String, deviceName: String = "Android"): ByteArray {
        require(isValidMac(selfMac) && isValidMac(targetMac))
        val name = sanitizedName(deviceName)
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("playingApp")
            putOpackString("NA")
            putOpackString("hostStreamingState")
            putOpackString("NO")
            putOpackString("btAddress")
            putOpackString(selfMac.uppercase())
            putOpackString("btName")
            putOpackString(name)
            putOpackString("otherDeviceAudioCategory")
            write(byteArrayOf(0x30, 0x64))
        }
    }

    fun mediaInfo(
        selfMac: String,
        targetMac: String,
        streaming: Boolean = false,
        deviceName: String = "Android",
    ): ByteArray {
        require(isValidMac(selfMac) && isValidMac(targetMac))
        val name = sanitizedName(deviceName)
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("PlayingApp")
            putOpackString("com.google.ios.youtube")
            putOpackString("HostStreamingState")
            putOpackString(if (streaming) "YES" else "NO")
            putOpackString("btAddress")
            putOpackString(selfMac.uppercase())
            putOpackString("btName")
            putOpackString(name)
            putOpackString("otherDeviceAudioCategory")
            write(byteArrayOf(0x31, 0x2D, 0x01))
        }
    }

    fun showNearbyUi(targetMac: String): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE6.toByte()))
            putOpackString("SmartRoutingKeyShowNearbyUI")
            write(0x01)
            putOpackString("localscore")
            write(byteArrayOf(0x31, 0x2D, 0x01))
            putOpackString("reason")
            putOpackString("hijackv2")
            putOpackString("audioRoutingScore")
            write(0xA2)
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("remotescore")
            write(0xA2)
        }
    }

    fun hijackRequest(targetMac: String): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("localscore")
            write(byteArrayOf(0x30, 0x64))
            putOpackString("reason")
            putOpackString("Hijackv2")
            putOpackString("audioRoutingScore")
            write(byteArrayOf(0x31, 0x2D, 0x01))
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("remotescore")
            write(0xA5)
        }
    }

    fun hijackReversed(targetMac: String): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE3.toByte()))
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("audioRoutingShowReverseUI")
            write(0x01)
            putOpackString("reason")
            putOpackString("ReverseBannerTapped")
        }
    }

    private fun smartRoutingFrame(targetMac: String, buildPayload: ByteArrayOutputStream.() -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().apply(buildPayload).toByteArray()
        require(payload.size in 1..1024)
        val out = ByteArrayOutputStream(14 + payload.size)
        out.write(Aacp.header)
        out.write(OPCODE_SMART_ROUTING.toInt() and 0xFF)
        out.write(0x00)
        out.write(reversedMacBytes(targetMac))
        out.write(payload.size and 0xFF)
        out.write((payload.size ushr 8) and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.putOpackString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 31) { "OPACK short string must be <= 31 bytes: $value" }
        write(0x40 + bytes.size)
        write(bytes)
    }

    private fun reversedMacBytes(mac: String): ByteArray =
        mac.split(":").map { it.toInt(16).toByte() }.toByteArray().reversedArray()

    private fun sanitizedName(name: String): String {
        val trimmed = name.trim().ifEmpty { "Android" }
        val bytes = trimmed.toByteArray(Charsets.UTF_8)
        if (bytes.size <= 31) return trimmed
        return String(bytes.copyOf(31), Charsets.UTF_8)
    }
}

sealed interface SmartRoutingAction {
    data class Send(val packets: List<ByteArray>) : SmartRoutingAction
    data object DisconnectAudio : SmartRoutingAction
    data object ConnectAudio : SmartRoutingAction
    data object PauseLocalMedia : SmartRoutingAction
    data class YieldedToPeer(val peerHint: String?, val reversed: Boolean) : SmartRoutingAction
    data object ClaimedAudio : SmartRoutingAction
}

data class SmartRoutingSnapshot(
    val ownsConnection: Boolean? = null,
    val remotePeerCount: Int = 0,
    val peerHint: String? = null,
    val audioSourceState: Int = 0,
    val audioSourceIsRemote: Boolean = false,
    val yieldedToPeer: Boolean = false,
    val blockedByReverse: Boolean = false,
)

/**
 * Pure-Kotlin state machine for AirPods multipoint / Smart Routing.
 * Coordinates TiPi peer registration, yielding when another Apple device hijacks audio,
 * and reclaiming audio ownership when local playback or a call begins.
 */
class SmartRoutingPolicy {
    private var ownsConnection: Boolean? = null
    private val knownPeers = linkedMapOf<String, String?>() // uppercase MAC -> optional device hint
    private var audioSourceState: Int = 0
    private var audioSourceMac: String = ""
    private var yieldedToPeer: Boolean = false
    private var blockedByReverse: Boolean = false

    fun reset() {
        ownsConnection = null
        knownPeers.clear()
        audioSourceState = 0
        audioSourceMac = ""
        yieldedToPeer = false
        blockedByReverse = false
    }

    fun snapshot(selfMac: String): SmartRoutingSnapshot {
        val normalizedSelf = selfMac.uppercase()
        val remotePeers = knownPeers.filterKeys { !it.equals(normalizedSelf, ignoreCase = true) }
        val isRemoteSource = audioSourceState != 0 && audioSourceMac.isNotEmpty() &&
            !audioSourceMac.equals(normalizedSelf, ignoreCase = true)
        return SmartRoutingSnapshot(
            ownsConnection = ownsConnection,
            remotePeerCount = remotePeers.size,
            peerHint = remotePeers.values.firstOrNull { !it.isNullOrBlank() },
            audioSourceState = audioSourceState,
            audioSourceIsRemote = isRemoteSource,
            yieldedToPeer = yieldedToPeer,
            blockedByReverse = blockedByReverse,
        )
    }

    fun onConnectedDevices(selfMac: String, event: Event.ConnectedDevices): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        val previous = knownPeers.keys.toSet()
        val currentMacs = event.devices.map { it.mac.uppercase() }.toSet()
        knownPeers.keys.retainAll(currentMacs)
        for (peer in event.devices) {
            val mac = peer.mac.uppercase()
            if (mac !in knownPeers) knownPeers[mac] = null
        }
        if (!SmartRoutingCodec.isValidMac(normalizedSelf)) return emptyList()
        val packets = mutableListOf<ByteArray>()
        for (peer in event.devices) {
            val mac = peer.mac.uppercase()
            if (mac != normalizedSelf && mac !in previous && SmartRoutingCodec.isValidMac(mac)) {
                packets += SmartRoutingCodec.mediaInfoNewDevice(normalizedSelf, mac)
                packets += SmartRoutingCodec.addTiPiDevice(normalizedSelf, mac)
            }
        }
        return if (packets.isEmpty()) emptyList() else listOf(SmartRoutingAction.Send(packets))
    }

    fun onControl(event: Event.Control): List<SmartRoutingAction> {
        if (event.id != SmartRoutingCodec.OWNS_CONNECTION_ID || event.value.isEmpty()) return emptyList()
        val nowOwns = event.value[0] == 1
        val previouslyOwned = ownsConnection
        ownsConnection = nowOwns
        if (!nowOwns && previouslyOwned == true) {
            yieldedToPeer = true
            val hint = knownPeers.values.firstOrNull { !it.isNullOrBlank() }
            return listOf(
                SmartRoutingAction.PauseLocalMedia,
                SmartRoutingAction.DisconnectAudio,
                SmartRoutingAction.YieldedToPeer(hint, reversed = false),
            )
        }
        if (nowOwns) {
            yieldedToPeer = false
            blockedByReverse = false
        }
        return emptyList()
    }

    fun onAudioSource(
        selfMac: String,
        event: Event.AudioSource,
        localAudioConnected: Boolean = true,
        suppressYield: Boolean = false,
    ): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        val wasRemoteActive = audioSourceState != 0 && audioSourceMac.isNotEmpty() &&
            normalizedSelf.isNotEmpty() && !audioSourceMac.equals(normalizedSelf, ignoreCase = true)
        audioSourceState = event.state
        audioSourceMac = event.mac.uppercase()
        val remoteActive = event.state != 0 && audioSourceMac.isNotEmpty() &&
            normalizedSelf.isNotEmpty() && !audioSourceMac.equals(normalizedSelf, ignoreCase = true)
        if (!remoteActive || suppressYield) return emptyList()

        val previouslyOwned = ownsConnection
        val actions = mutableListOf<SmartRoutingAction>()
        if (previouslyOwned == true) {
            ownsConnection = false
            actions += SmartRoutingAction.Send(listOf(SmartRoutingCodec.ownsConnection(false)))
        }
        val shouldDisconnect = previouslyOwned == true || (localAudioConnected && (!yieldedToPeer || !wasRemoteActive))
        if (shouldDisconnect) {
            yieldedToPeer = true
            val hint = knownPeers[audioSourceMac] ?: knownPeers.values.firstOrNull { !it.isNullOrBlank() }
            actions += SmartRoutingAction.PauseLocalMedia
            actions += SmartRoutingAction.DisconnectAudio
            actions += SmartRoutingAction.YieldedToPeer(hint, reversed = false)
        }
        return actions
    }

    fun onLocalAudioConnected(selfMac: String): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        val remoteActive = audioSourceState != 0 && audioSourceMac.isNotEmpty() &&
            normalizedSelf.isNotEmpty() && !audioSourceMac.equals(normalizedSelf, ignoreCase = true)
        if (!remoteActive || ownsConnection == true) return emptyList()
        val previouslyYielded = yieldedToPeer
        yieldedToPeer = true
        val actions = mutableListOf<SmartRoutingAction>(
            SmartRoutingAction.PauseLocalMedia,
            SmartRoutingAction.DisconnectAudio,
        )
        if (!previouslyYielded) {
            val hint = knownPeers[audioSourceMac] ?: knownPeers.values.firstOrNull { !it.isNullOrBlank() }
            actions += SmartRoutingAction.YieldedToPeer(hint, reversed = false)
        }
        return actions
    }

    fun onSmartRouting(event: Event.SmartRouting): List<SmartRoutingAction> {
        val sender = event.senderMac.uppercase()
        if (!event.deviceHint.isNullOrBlank()) {
            knownPeers[sender] = event.deviceHint
        }
        val hint = knownPeers[sender] ?: event.deviceHint
        val actions = mutableListOf<SmartRoutingAction>()
        if (event.setOwnershipToFalse) {
            ownsConnection = false
            yieldedToPeer = true
            if (event.reverseBannerTapped) blockedByReverse = true
            actions += SmartRoutingAction.Send(listOf(SmartRoutingCodec.ownsConnection(false)))
            actions += SmartRoutingAction.PauseLocalMedia
            actions += SmartRoutingAction.DisconnectAudio
            actions += SmartRoutingAction.YieldedToPeer(hint, reversed = event.reverseBannerTapped)
        } else if (event.showNearbyUi) {
            actions += SmartRoutingAction.YieldedToPeer(hint, reversed = false)
        }
        return actions
    }

    fun requestTakeOver(
        selfMac: String,
        manual: Boolean = false,
        reverse: Boolean = false,
        localAudioConnected: Boolean = true,
    ): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        if (!SmartRoutingCodec.isValidMac(normalizedSelf)) return emptyList()
        if (blockedByReverse && !manual && !reverse) return emptyList()

        val remoteActive = audioSourceState != 0 && audioSourceMac.isNotEmpty() &&
            !audioSourceMac.equals(normalizedSelf, ignoreCase = true)
        val needsTakeOver = reverse || manual || !localAudioConnected || ownsConnection != true || remoteActive || yieldedToPeer
        if (!needsTakeOver) return emptyList()

        val remotePeers = knownPeers.keys.filter {
            !it.equals(normalizedSelf, ignoreCase = true) && SmartRoutingCodec.isValidMac(it)
        }
        val packets = mutableListOf<ByteArray>()
        packets += SmartRoutingCodec.ownsConnection(true)
        for (peer in remotePeers) {
            packets += SmartRoutingCodec.mediaInfo(normalizedSelf, peer, streaming = false)
            if (reverse) {
                packets += SmartRoutingCodec.hijackReversed(peer)
            } else {
                packets += SmartRoutingCodec.showNearbyUi(peer)
                packets += SmartRoutingCodec.hijackRequest(peer)
            }
        }
        ownsConnection = true
        yieldedToPeer = false
        blockedByReverse = false
        return listOf(
            SmartRoutingAction.Send(packets),
            SmartRoutingAction.ConnectAudio,
            SmartRoutingAction.ClaimedAudio,
        )
    }
}

sealed interface SmartRoutingBannerEffect {
    data class Show(val peerHint: String?) : SmartRoutingBannerEffect
    data object Dismiss : SmartRoutingBannerEffect
    data object None : SmartRoutingBannerEffect
}

/**
 * Pure state tracker for the Smart Routing yield island.
 * Suppresses reverse-triggered yields to prevent ping-pong loops, deduplicates rapid
 * multi-packet notifications from the same switch, and updates an active island if a
 * later packet supplies a concrete peer name.
 */
class SmartRoutingYieldBanner(private val dedupWindowMs: Long = 2_500L) {
    private var active: Boolean = false
    private var shownAtMs: Long = Long.MIN_VALUE
    private var lastPeerHint: String? = null

    fun onYield(peerHint: String?, reversed: Boolean, nowMs: Long): SmartRoutingBannerEffect {
        val normalized = peerHint?.trim()?.takeIf { it.isNotEmpty() }
        if (reversed) {
            val wasActive = active
            reset()
            return if (wasActive) SmartRoutingBannerEffect.Dismiss else SmartRoutingBannerEffect.None
        }
        val withinWindow = active && nowMs >= shownAtMs && (nowMs - shownAtMs) < dedupWindowMs
        if (withinWindow) {
            if (normalized != null && normalized != lastPeerHint) {
                lastPeerHint = normalized
                return SmartRoutingBannerEffect.Show(normalized)
            }
            return SmartRoutingBannerEffect.None
        }
        active = true
        shownAtMs = nowMs
        lastPeerHint = normalized
        return SmartRoutingBannerEffect.Show(normalized)
    }

    fun onReclaimedOrDisconnected(): SmartRoutingBannerEffect {
        if (!active) return SmartRoutingBannerEffect.None
        reset()
        return SmartRoutingBannerEffect.Dismiss
    }

    fun reset() {
        active = false
        shownAtMs = Long.MIN_VALUE
        lastPeerHint = null
    }
}
