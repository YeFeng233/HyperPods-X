package com.hyper.podsrx.protocol

import kotlin.test.*

class AdaptiveVolumePolicyTest {
    private val policy = AdaptiveVolumePolicy()
    private val report = Event.AdaptiveVolume(56, 53, 56, 100, 100)

    @Test fun matchesMacAndAndroidQuantization() {
        assertEquals(0x47, AdaptiveVolumePolicy.absolute(56))
        assertEquals(0x45, AdaptiveVolumePolicy.absolute(55))
        assertEquals(0x42, AdaptiveVolumePolicy.absolute(52))
        assertEquals(84, AdaptiveVolumePolicy.mediaIndex(0x47, 150))
        for (max in listOf(15, 100, 150)) {
            for (raw in 0..127) {
                assertEquals(Math.round(raw * max / 127.0).toInt(), AdaptiveVolumePolicy.mediaIndex(raw, max))
            }
        }
        assertFailsWith<IllegalArgumentException> { AdaptiveVolumePolicy.absolute(101) }
        assertFailsWith<IllegalArgumentException> { AdaptiveVolumePolicy.mediaIndex(128, 150) }
    }

    @Test fun waitsForFeatureReportAndDropsExpiredRequests() {
        policy.receive(report, 20)
        assertNull(policy.pending(30))
        policy.setEnabled(true)
        assertEquals(report, policy.pending(40))
        assertNull(policy.pending(20 + AdaptiveVolumePolicy.TARGET_TTL_MS))
        policy.receive(report, 2000)
        policy.setEnabled(false)
        policy.receive(report, 2050)
        policy.setEnabled(true)
        assertNull(policy.pending(2100))
    }

    @Test fun takeoverWaitsForRealOwnershipEvenIfTheRouteIsAlreadyActive() {
        policy.setEnabled(true)
        policy.setOwned(false)
        policy.beginClaim()
        policy.receive(report, 10)
        assertNull(policy.pending(15))
        assertTrue(policy.setOwned(true))
        assertEquals(report, policy.pending(20))
        assertFalse(policy.setOwned(true))
        policy.beginClaim()
        assertNull(policy.pending(25))
        policy.receive(report, 35)
        policy.setOwned(false)
        policy.setOwned(true)
        assertNull(policy.pending(45))
    }

    @Test fun localSourceOnlyConfirmsAnOutstandingClaim() {
        policy.setEnabled(true)
        assertFalse(policy.confirmSource())
        policy.beginClaim()
        policy.receive(report, 60)
        assertTrue(policy.confirmSource())
        assertEquals(report, policy.pending(70))
        policy.discardTarget()
        assertNull(policy.pending(80))
        policy.setOwned(false)
        assertFalse(policy.confirmSource())
    }

    @Test fun relinquishingDropsOldTargetsAndManualFeedback() {
        policy.setEnabled(true)
        policy.setOwned(true)
        policy.receive(report, 100)
        policy.setOwned(false)
        policy.receive(report, 150)
        assertNull(policy.localChange(1, 75, 85, 150, 155))
        policy.setOwned(true)
        assertNull(policy.pending(200))
        policy.receive(report, 210)
        policy.receive(report.copy(media = 55), 220)
        assertEquals(55, policy.pending(230)?.media)
    }

    @Test fun automaticChangesAreNotLearnedAsManualCorrections() {
        policy.setEnabled(true)
        policy.receive(report, 100)
        policy.applied(1, 65, 84, 120)
        assertNull(policy.pending(121))
        policy.applied(1, 84, 81, 130)
        assertNull(policy.localChange(1, 65, 84, 150, 140))
        assertNull(policy.localChange(1, 84, 81, 150, 150))
        assertNotNull(policy.localChange(1, 81, 84, 150, 160))
        assertNotNull(policy.localChange(1, 84, 81, 150, 170))
    }

    @Test fun manualFeedbackPreservesAnAcceptedScalarButNeverARejectedOne() {
        policy.setEnabled(true)
        policy.receive(report.copy(media = 55), 100)
        policy.applied(1, 84, 81, 110)
        assertNull(policy.localChange(1, 84, 81, 150, 120))
        assertContentEquals(Aacp.manualVolume(1, 55, 60, false), policy.localChange(1, 81, 90, 150, 130))
        policy.receive(report.copy(media = 80), 500)
        policy.applied(1, 90, 90, 510, accepted = false)
        assertContentEquals(Aacp.manualVolume(1, 60, 50, false), policy.localChange(1, 90, 75, 150, 520))
    }

    @Test fun manualChangesWinOverDeferredTargetsAndUseTheCorrectCategory() {
        policy.setEnabled(true)
        policy.receive(report, 100)
        assertContentEquals(Aacp.manualVolume(1, 50, 55, false), policy.localChange(1, 75, 83, 150, 110))
        policy.receive(report, 125)
        assertNull(policy.pending(140))
        policy.receive(report, 500)
        assertEquals(report, policy.pending(510))
        assertContentEquals(Aacp.manualVolume(2, 40, 60, false), policy.localChange(2, 2, 3, 5, 520))
        assertNull(policy.pending(530))
        assertNull(policy.localChange(2, 3, 3, 5, 540))
        assertNull(policy.localChange(1, 3, 5, 0, 550))
        assertNull(policy.localChange(1, -1, 5, 150, 560))
    }
}
