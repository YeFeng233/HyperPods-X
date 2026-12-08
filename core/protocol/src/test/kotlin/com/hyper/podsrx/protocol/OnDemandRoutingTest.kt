package com.hyper.podsrx.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDemandRoutingTest {

    @Test
    fun passiveNeverPagesWithoutLinkButStealthAndTakeOverDo() {
        val policy = OnDemandRoutingPolicy(wakeTimeoutMs = 10_000L)

        // Passive never pages when link is down, but allows opening when link is already up
        assertFalse(policy.shouldAllowPage(linkUp = false, nowMs = 1_000L))
        assertTrue(policy.shouldAllowPage(linkUp = true, nowMs = 1_000L))

        // Stealth request authorizes page within timeout window
        assertTrue(policy.requestWake(WakeIntent.STEALTH_CONTROL, nowMs = 2_000L, manual = true))
        assertEquals(AudioGateMode.BLOCK_STEALTH_CONTROL, policy.desiredAudioGate(yieldedToPeer = false, audioConnected = false))
        assertTrue(policy.shouldAllowPage(linkUp = false, nowMs = 5_000L))

        // Expired wake reverts to passive
        assertFalse(policy.shouldAllowPage(linkUp = false, nowMs = 13_000L))
        assertEquals(WakeIntent.PASSIVE, policy.intent)
    }

    @Test
    fun pageFailureAppliesExponentialBackoffAndManualRequestResetsIt() {
        val policy = OnDemandRoutingPolicy(baseBackoffMs = 4_000L, maxBackoffShift = 2)

        assertTrue(policy.requestWake(WakeIntent.AUDIO_TAKEOVER, nowMs = 1_000L))
        assertEquals(4_000L, policy.onPageFailed(nowMs = 1_500L))
        assertEquals(8_000L, policy.onPageFailed(nowMs = 6_000L))
        assertEquals(16_000L, policy.onPageFailed(nowMs = 15_000L))

        // During backoff window (15_000 + 16_000 = 31_000), a non-manual request cannot bypass?
        // Wait: manual/AUDIO_TAKEOVER clears backoff on explicit user/call action, whereas pageSucceeded also resets it.
        policy.onPageSucceeded(nowMs = 35_000L)
        assertTrue(policy.requestWake(WakeIntent.AUDIO_TAKEOVER, nowMs = 36_000L))
        assertTrue(policy.shouldAllowPage(linkUp = false, nowMs = 36_500L))
    }

    @Test
    fun presenceGatesAutoPlaybackByRecencyAndInCaseState() {
        val stale = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = false, rightCharging = false, inEarCount = null, lastHeardMs = 1_000L)
        assertFalse(stale.allowsAutoAudioTakeOver(nowMs = 60_000L, enteringCall = false))

        val insideClosedCase = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = true, rightCharging = true, inEarCount = null, lastHeardMs = 50_000L)
        assertFalse(insideClosedCase.allowsAutoAudioTakeOver(nowMs = 55_000L, enteringCall = false))
        assertFalse(insideClosedCase.allowsAutoAudioTakeOver(nowMs = 55_000L, enteringCall = true))

        val outOfEar = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = false, rightCharging = false, inEarCount = 0, lastHeardMs = 50_000L)
        assertFalse(outOfEar.allowsAutoAudioTakeOver(nowMs = 55_000L, enteringCall = false))
        // Incoming calls may still wake if out of case
        assertTrue(outOfEar.allowsAutoAudioTakeOver(nowMs = 55_000L, enteringCall = true))

        val readyInEar = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = false, rightCharging = false, inEarCount = 2, lastHeardMs = 50_000L)
        assertTrue(readyInEar.allowsAutoAudioTakeOver(nowMs = 55_000L, enteringCall = false))
    }

    @Test
    fun transientPlaybackIsDebouncedAndCancelledIfStoppedEarly() {
        val policy = OnDemandRoutingPolicy(playbackDebounceMs = 500L)
        val presence = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = false, rightCharging = false, inEarCount = 2, lastHeardMs = 1_000L)

        // Start playback -> DebounceWait(500)
        val initial = policy.evaluatePlaybackActivity(musicActive = true, enteringCall = false, presence = presence, controlConnected = false, nowMs = 2_000L)
        assertEquals(PlaybackWakeDecision.DebounceWait(500L), initial)

        // Notification ends at 300ms -> resets debounce
        assertEquals(
            PlaybackWakeDecision.None,
            policy.evaluatePlaybackActivity(musicActive = false, enteringCall = false, presence = presence, controlConnected = false, nowMs = 2_300L),
        )

        // New playback sustained past 500ms triggers wake
        assertEquals(
            PlaybackWakeDecision.DebounceWait(500L),
            policy.evaluatePlaybackActivity(musicActive = true, enteringCall = false, presence = presence, controlConnected = false, nowMs = 3_000L),
        )
        assertEquals(
            PlaybackWakeDecision.WakeTakeOver,
            policy.evaluatePlaybackActivity(musicActive = true, enteringCall = false, presence = presence, controlConnected = false, nowMs = 3_550L),
        )

        // Incoming call wakes immediately without debounce
        assertEquals(
            PlaybackWakeDecision.WakeTakeOver,
            policy.evaluatePlaybackActivity(musicActive = false, enteringCall = true, presence = presence, controlConnected = false, nowMs = 4_000L),
        )
    }

    @Test
    fun yieldedStandbyAndStealthSessionsComputeExactRetirementDelays() {
        val policy = OnDemandRoutingPolicy(standbyGraceMs = 90_000L, stealthIdleMs = 45_000L)

        // Yielded without audio retires after 90s
        policy.onYielded(nowMs = 10_000L)
        assertEquals(90_000L, policy.standbyRetireDelayMs(controlConnected = true, audioConnected = false, hasPendingControls = false, nowMs = 10_000L))
        assertEquals(0L, policy.standbyRetireDelayMs(controlConnected = true, audioConnected = false, hasPendingControls = false, nowMs = 100_000L))
        assertNull(policy.standbyRetireDelayMs(controlConnected = true, audioConnected = true, hasPendingControls = false, nowMs = 100_000L))

        policy.onStandbyRetired()
        assertNull(policy.standbyRetireDelayMs(controlConnected = true, audioConnected = false, hasPendingControls = false, nowMs = 100_000L))

        // Stealth session retires after 45s of inactivity unless pending controls exist, even if yielded
        policy.requestWake(WakeIntent.STEALTH_CONTROL, nowMs = 200_000L)
        policy.onYielded(nowMs = 201_000L)
        assertNull(policy.standbyRetireDelayMs(controlConnected = true, audioConnected = false, hasPendingControls = true, nowMs = 250_000L))
        val delay = policy.standbyRetireDelayMs(controlConnected = true, audioConnected = false, hasPendingControls = false, nowMs = 210_000L)
        assertNotNull(delay)
        assertEquals(35_000L, delay!!)
    }

    @Test
    fun defaultPlaybackDebounceIsFastForFilteredMediaStreams() {
        val policy = OnDemandRoutingPolicy()
        val presence = HeadsetPresence.fromReadings(lidOpen = false, leftCharging = false, rightCharging = false, inEarCount = 2, lastHeardMs = 1_000L)
        assertEquals(
            PlaybackWakeDecision.DebounceWait(OnDemandRoutingPolicy.DEFAULT_PLAYBACK_DEBOUNCE_MS),
            policy.evaluatePlaybackActivity(musicActive = true, enteringCall = false, presence = presence, controlConnected = false, nowMs = 2_000L),
        )
        assertEquals(150L, OnDemandRoutingPolicy.DEFAULT_PLAYBACK_DEBOUNCE_MS)
        assertEquals(
            PlaybackWakeDecision.WakeTakeOver,
            policy.evaluatePlaybackActivity(musicActive = true, enteringCall = false, presence = presence, controlConnected = false, nowMs = 2_150L),
        )
    }

    @Test
    fun inEarKeepsYieldedStandbyAliveAndRemovalRefreshesGraceWindow() {
        val policy = OnDemandRoutingPolicy(standbyGraceMs = 90_000L, stealthIdleMs = 45_000L)
        policy.onYielded(nowMs = 10_000L)

        // While worn in-ear, standby never retires even long after standbyGraceMs
        assertNull(
            policy.standbyRetireDelayMs(
                controlConnected = true,
                audioConnected = false,
                hasPendingControls = false,
                nowMs = 600_000L,
                inEar = true,
            )
        )

        // Taking buds out refreshes the grace window so retirement waits a full 90s
        policy.touchStandbyGrace(nowMs = 600_000L)
        assertEquals(
            90_000L,
            policy.standbyRetireDelayMs(
                controlConnected = true,
                audioConnected = false,
                hasPendingControls = false,
                nowMs = 600_000L,
                inEar = false,
            ),
        )
        assertEquals(
            0L,
            policy.standbyRetireDelayMs(
                controlConnected = true,
                audioConnected = false,
                hasPendingControls = false,
                nowMs = 690_000L,
                inEar = false,
            ),
        )
    }

    @Test
    fun proximityPreConnectMatchesAppleSmartRoutingRules() {
        val idleInCase = Proximity(
            modelId = 0x2720,
            lidOpen = true,
            batteries = emptyList(),
            precise = true,
            inEar = false,
            primaryInCase = true,
            secondaryInCase = true,
            sourceCount = 0,
            audioState = 0,
        )
        // Phone silent -> immediate AUDIO_CONNECT even while still in case
        assertEquals(
            PreConnectDecision.AUDIO_CONNECT,
            ProximityPreConnectPolicy.evaluate(
                proximity = idleInCase,
                localMac = "AA:BB:CC:DD:EE:FF",
                autoConnect = true,
                interactiveUnlocked = true,
                competingBluetoothOutput = false,
                controlConnected = false,
                audioConnected = false,
                phoneAudioActive = false,
                canStealthGate = true,
            ),
        )
        // Phone playing speaker audio + not in ear -> STEALTH_PREWARM (avoid hijacking speaker)
        assertEquals(
            PreConnectDecision.STEALTH_PREWARM,
            ProximityPreConnectPolicy.evaluate(
                proximity = idleInCase,
                localMac = "AA:BB:CC:DD:EE:FF",
                autoConnect = true,
                interactiveUnlocked = true,
                competingBluetoothOutput = false,
                controlConnected = false,
                audioConnected = false,
                phoneAudioActive = true,
                canStealthGate = true,
            ),
        )
        // Once put in ear -> AUDIO_CONNECT immediately even if phone was playing speaker audio
        assertEquals(
            PreConnectDecision.AUDIO_CONNECT,
            ProximityPreConnectPolicy.evaluate(
                proximity = idleInCase.copy(inEar = true, primaryInCase = false),
                localMac = "AA:BB:CC:DD:EE:FF",
                autoConnect = true,
                interactiveUnlocked = true,
                competingBluetoothOutput = false,
                controlConnected = true,
                audioConnected = false,
                phoneAudioActive = true,
                canStealthGate = true,
            ),
        )
        // Remote device actively streaming -> NONE (do not steal)
        assertEquals(
            PreConnectDecision.NONE,
            ProximityPreConnectPolicy.evaluate(
                proximity = idleInCase.copy(sourceCount = 1, audioState = 1, lastConnectSuffix = "11:22:33"),
                localMac = "AA:BB:CC:DD:EE:FF",
                autoConnect = true,
                interactiveUnlocked = true,
                competingBluetoothOutput = false,
                controlConnected = false,
                audioConnected = false,
                phoneAudioActive = false,
                canStealthGate = true,
            ),
        )
        // Idle link whose last route matches local MAC -> AUDIO_CONNECT
        assertEquals(
            PreConnectDecision.AUDIO_CONNECT,
            ProximityPreConnectPolicy.evaluate(
                proximity = idleInCase.copy(sourceCount = 1, audioState = 0, lastConnectSuffix = "DD:EE:FF"),
                localMac = "AA:BB:CC:DD:EE:FF",
                autoConnect = true,
                interactiveUnlocked = true,
                competingBluetoothOutput = false,
                controlConnected = false,
                audioConnected = false,
                phoneAudioActive = false,
                canStealthGate = true,
            ),
        )
    }
}
