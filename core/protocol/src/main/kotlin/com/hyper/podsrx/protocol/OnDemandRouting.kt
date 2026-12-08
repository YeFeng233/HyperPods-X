/* SPDX-License-Identifier: GPL-3.0-or-later
 * HyperPods-X: pure-Kotlin policy for dormant BLE-only standby, stealth AACP-first control,
 * and on-demand audio takeover with low-power backoff and presence gating.
 */
package com.hyper.podsrx.protocol

enum class WakeIntent {
    /** Dormant standby: never actively page a disconnected BR/EDR ACL. */
    PASSIVE,

    /** Stealth AACP-first: page L2CAP to inspect/modify headset settings while blocking local A2DP/HFP. */
    STEALTH_CONTROL,

    /** Active takeover: page L2CAP if needed, claim AACP ownership, then unlock A2DP/HFP. */
    AUDIO_TAKEOVER,
}

enum class AudioGateMode(val wireValue: Int) {
    /** Normal local audio allowed. */
    ALLOW(0),

    /** Audio route yielded to another Apple device; reject incoming/spontaneous reconnects. */
    BLOCK_YIELDED(1),

    /** Stealth L2CAP control session; keep all local A2DP/HFP profiles blocked. */
    BLOCK_STEALTH_CONTROL(2),
}

/**
 * Low-power headset presence derived from hardware-filtered BLE advertisements and cached
 * control/wear reports without keeping a permanent BR/EDR ACL open.
 */
data class HeadsetPresence(
    val nearby: Boolean,
    val allInCase: Boolean,
    val lidOpen: Boolean?,
    val inEarKnown: Boolean,
    val inEar: Boolean,
    val lastHeardMs: Long,
) {
    fun allowsAutoAudioTakeOver(
        nowMs: Long,
        enteringCall: Boolean,
        freshWindowMs: Long = PRESENCE_FRESH_MS,
    ): Boolean {
        if (!nearby) return false
        val age = nowMs - lastHeardMs
        if (age < 0L || age > freshWindowMs) return false
        if (allInCase && lidOpen != true) return false
        if (!enteringCall && inEarKnown && !inEar) return false
        return true
    }

    companion object {
        const val PRESENCE_FRESH_MS = 45_000L

        fun fromReadings(
            lidOpen: Boolean?,
            leftCharging: Boolean?,
            rightCharging: Boolean?,
            inEarCount: Int?,
            lastHeardMs: Long,
        ): HeadsetPresence {
            val allInCase = leftCharging == true && rightCharging == true
            val inEarKnown = inEarCount != null || (allInCase && lidOpen != true)
            val inEar = when {
                inEarCount != null -> inEarCount > 0
                allInCase && lidOpen != true -> false
                else -> false
            }
            return HeadsetPresence(
                nearby = lastHeardMs > 0L,
                allInCase = allInCase,
                lidOpen = lidOpen,
                inEarKnown = inEarKnown,
                inEar = inEar,
                lastHeardMs = lastHeardMs,
            )
        }
    }
}

enum class PreConnectDecision {
    /** Do not connect automatically (e.g. busy on another device, already connected, or disabled). */
    NONE,

    /** Pre-warm BR/EDR ACL + AACP without taking over local audio route (while phone plays speaker audio and buds are not in ear). */
    STEALTH_PREWARM,

    /** Connect audio profiles (A2DP/HFP) and AACP immediately. */
    AUDIO_CONNECT,
}

object ProximityPreConnectPolicy {
    /**
     * Matches Apple's Smart Routing connection eligibility on lid-open / nearby discovery:
     * - Never steal while another device is actively streaming audio (`audioState != 0`).
     * - Connect only when the headset is idle (`sourceCount == 0`) or was last routed to this host.
     * - If buds are not yet in ear while the phone is playing speaker audio, pre-warm ACL + AACP
     *   stealthily instead of interrupting speaker output, then promote to A2DP upon wearing.
     */
    @JvmStatic
    fun evaluate(
        proximity: Proximity?,
        localMac: String?,
        autoConnect: Boolean,
        interactiveUnlocked: Boolean,
        competingBluetoothOutput: Boolean,
        controlConnected: Boolean,
        audioConnected: Boolean,
        phoneAudioActive: Boolean,
        canStealthGate: Boolean,
    ): PreConnectDecision {
        if (!autoConnect || !interactiveUnlocked || competingBluetoothOutput) return PreConnectDecision.NONE
        if (audioConnected) return PreConnectDecision.NONE
        if (proximity == null) {
            return if (controlConnected) PreConnectDecision.NONE else PreConnectDecision.AUDIO_CONNECT
        }
        if (!proximity.lidOpen && !proximity.inEar) return PreConnectDecision.NONE
        if (proximity.remoteAudioActive) return PreConnectDecision.NONE
        val eligible = proximity.sourceCount == 0 || proximity.lastConnectMatches(localMac)
        if (!eligible) return PreConnectDecision.NONE
        if (!proximity.inEar && phoneAudioActive) {
            return if (canStealthGate && !controlConnected) {
                PreConnectDecision.STEALTH_PREWARM
            } else {
                PreConnectDecision.NONE
            }
        }
        return PreConnectDecision.AUDIO_CONNECT
    }
}

sealed interface PlaybackWakeDecision {
    data object None : PlaybackWakeDecision
    data class DebounceWait(val delayMs: Long) : PlaybackWakeDecision
    data object WakeTakeOver : PlaybackWakeDecision
}

/**
 * Deterministic policy governing:
 * - Passive vs. on-demand L2CAP paging (`STEALTH_CONTROL` / `AUDIO_TAKEOVER`)
 * - Exponential page backoff when the headset is out of range or powered off
 * - Transient audio playback debouncing (filtering <500ms notification chimes)
 * - Graceful retirement of yielded or stealth-only standby L2CAP channels
 */
class OnDemandRoutingPolicy(
    private val wakeTimeoutMs: Long = DEFAULT_WAKE_TIMEOUT_MS,
    private val baseBackoffMs: Long = DEFAULT_BASE_BACKOFF_MS,
    private val maxBackoffShift: Int = DEFAULT_MAX_BACKOFF_SHIFT,
    private val playbackDebounceMs: Long = DEFAULT_PLAYBACK_DEBOUNCE_MS,
    private val standbyGraceMs: Long = DEFAULT_STANDBY_GRACE_MS,
    private val stealthIdleMs: Long = DEFAULT_STEALTH_IDLE_MS,
) {
    var intent: WakeIntent = WakeIntent.PASSIVE
        private set
    var intentManual: Boolean = false
        private set
    var intentReverse: Boolean = false
        private set

    private var intentRequestedAtMs: Long = Long.MIN_VALUE / 2
    private var stealthActiveAtMs: Long = Long.MIN_VALUE / 2
    private var yieldedAtMs: Long? = null
    private var pageFailures: Int = 0
    private var backoffUntilMs: Long = Long.MIN_VALUE / 2
    private var pendingPlaybackSinceMs: Long? = null

    fun reset() {
        intent = WakeIntent.PASSIVE
        intentManual = false
        intentReverse = false
        intentRequestedAtMs = Long.MIN_VALUE / 2
        stealthActiveAtMs = Long.MIN_VALUE / 2
        yieldedAtMs = null
        pageFailures = 0
        backoffUntilMs = Long.MIN_VALUE / 2
        pendingPlaybackSinceMs = null
    }

    /** Requests an on-demand wake; manual/interactive requests clear active page backoff. */
    fun requestWake(
        nextIntent: WakeIntent,
        nowMs: Long,
        manual: Boolean = false,
        reverse: Boolean = false,
    ): Boolean {
        if (nextIntent == WakeIntent.PASSIVE) return false
        if (manual || nextIntent == WakeIntent.AUDIO_TAKEOVER) {
            backoffUntilMs = Long.MIN_VALUE / 2
            pageFailures = 0
        }
        val upgraded = intent == WakeIntent.PASSIVE || nextIntent == WakeIntent.AUDIO_TAKEOVER
        if (upgraded) {
            intent = nextIntent
            intentManual = manual || intentManual
            intentReverse = reverse || intentReverse
        } else {
            // STEALTH_CONTROL already requested or AUDIO_TAKEOVER active: extend deadline
            intentManual = manual || intentManual
        }
        intentRequestedAtMs = nowMs
        if (intent == WakeIntent.STEALTH_CONTROL) {
            stealthActiveAtMs = nowMs
        }
        return true
    }

    fun touchStealthActivity(nowMs: Long) {
        if (intent == WakeIntent.STEALTH_CONTROL) {
            stealthActiveAtMs = nowMs
        }
    }

    fun shouldAllowPage(linkUp: Boolean, nowMs: Long): Boolean {
        if (linkUp) return true
        if (intent == WakeIntent.PASSIVE) return false
        if (nowMs < backoffUntilMs) return false
        val age = nowMs - intentRequestedAtMs
        if (age < 0L || age > wakeTimeoutMs) {
            intent = WakeIntent.PASSIVE
            intentManual = false
            intentReverse = false
            return false
        }
        return true
    }

    /** Records a failed L2CAP page when `linkUp` was false and returns backoff delay in ms. */
    fun onPageFailed(nowMs: Long): Long {
        val shift = pageFailures.coerceIn(0, maxBackoffShift)
        val delayMs = baseBackoffMs shl shift
        pageFailures = (pageFailures + 1).coerceAtMost(maxBackoffShift + 1)
        backoffUntilMs = nowMs + delayMs
        intent = WakeIntent.PASSIVE
        intentManual = false
        intentReverse = false
        return delayMs
    }

    fun onPageSucceeded(nowMs: Long) {
        pageFailures = 0
        backoffUntilMs = Long.MIN_VALUE / 2
        if (intent == WakeIntent.STEALTH_CONTROL) {
            stealthActiveAtMs = nowMs
        }
    }

    /** Consumes and returns the pending wake intent when AACP settles, reverting to PASSIVE. */
    fun consumePendingIntent(): Triple<WakeIntent, Boolean, Boolean> {
        val result = Triple(intent, intentManual, intentReverse)
        if (intent == WakeIntent.AUDIO_TAKEOVER) {
            intent = WakeIntent.PASSIVE
            intentManual = false
            intentReverse = false
        }
        return result
    }

    fun onYielded(nowMs: Long) {
        yieldedAtMs = nowMs
        if (intent == WakeIntent.AUDIO_TAKEOVER) {
            intent = WakeIntent.PASSIVE
            intentManual = false
            intentReverse = false
        }
    }

    fun onReclaimedOrAudioConnected() {
        yieldedAtMs = null
        if (intent == WakeIntent.STEALTH_CONTROL) {
            intent = WakeIntent.PASSIVE
        }
    }

    fun desiredAudioGate(yieldedToPeer: Boolean, audioConnected: Boolean): AudioGateMode = when {
        intent == WakeIntent.STEALTH_CONTROL -> AudioGateMode.BLOCK_STEALTH_CONTROL
        yieldedToPeer && !audioConnected -> AudioGateMode.BLOCK_YIELDED
        intent == WakeIntent.AUDIO_TAKEOVER && !audioConnected -> AudioGateMode.BLOCK_STEALTH_CONTROL
        else -> AudioGateMode.ALLOW
    }

    fun touchStandbyGrace(nowMs: Long) {
        if (yieldedAtMs != null) {
            yieldedAtMs = nowMs
        }
        if (intent == WakeIntent.STEALTH_CONTROL) {
            stealthActiveAtMs = nowMs
        }
    }

    @JvmOverloads
    fun standbyRetireDelayMs(
        controlConnected: Boolean,
        audioConnected: Boolean,
        hasPendingControls: Boolean,
        nowMs: Long,
        inEar: Boolean = false,
    ): Long? {
        if (!controlConnected || audioConnected || hasPendingControls || inEar) return null
        val yieldedDelay = yieldedAtMs?.let {
            val elapsed = (nowMs - it).coerceAtLeast(0L)
            (standbyGraceMs - elapsed).coerceAtLeast(0L)
        }
        val stealthDelay = if (intent == WakeIntent.STEALTH_CONTROL) {
            val elapsed = (nowMs - stealthActiveAtMs).coerceAtLeast(0L)
            (stealthIdleMs - elapsed).coerceAtLeast(0L)
        } else null
        return listOfNotNull(yieldedDelay, stealthDelay).minOrNull()
    }

    fun onStandbyRetired() {
        yieldedAtMs = null
        intent = WakeIntent.PASSIVE
        intentManual = false
        intentReverse = false
    }

    fun evaluatePlaybackActivity(
        musicActive: Boolean,
        enteringCall: Boolean,
        presence: HeadsetPresence?,
        controlConnected: Boolean,
        nowMs: Long,
    ): PlaybackWakeDecision {
        if (enteringCall) {
            pendingPlaybackSinceMs = null
            val allowed = controlConnected || (presence?.allowsAutoAudioTakeOver(nowMs, enteringCall = true) == true)
            return if (allowed) PlaybackWakeDecision.WakeTakeOver else PlaybackWakeDecision.None
        }
        if (!musicActive) {
            pendingPlaybackSinceMs = null
            return PlaybackWakeDecision.None
        }
        if (pendingPlaybackSinceMs == null) {
            pendingPlaybackSinceMs = nowMs
        }
        val elapsed = (nowMs - (pendingPlaybackSinceMs ?: nowMs)).coerceAtLeast(0L)
        if (elapsed < playbackDebounceMs) {
            return PlaybackWakeDecision.DebounceWait(playbackDebounceMs - elapsed)
        }
        val allowed = controlConnected || (presence?.allowsAutoAudioTakeOver(nowMs, enteringCall = false) == true)
        return if (allowed) PlaybackWakeDecision.WakeTakeOver else PlaybackWakeDecision.None
    }

    companion object {
        const val DEFAULT_WAKE_TIMEOUT_MS = 12_000L
        const val DEFAULT_BASE_BACKOFF_MS = 4_000L
        const val DEFAULT_MAX_BACKOFF_SHIFT = 3 // up to 32 s
        const val DEFAULT_PLAYBACK_DEBOUNCE_MS = 150L
        const val DEFAULT_STANDBY_GRACE_MS = 90_000L
        const val DEFAULT_STEALTH_IDLE_MS = 45_000L
    }
}
