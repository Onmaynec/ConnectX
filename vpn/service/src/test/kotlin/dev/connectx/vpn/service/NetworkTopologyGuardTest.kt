package dev.connectx.vpn.service

import org.junit.Assert.*
import org.junit.Test

class NetworkTopologyGuardTest {
    @Test
    fun initialReplayAndUnknownLossDoNotStopTheSession() {
        val guard = NetworkTopologyGuard(setOf("wifi", "cellular"))
        assertFalse(guard.available("wifi"))
        assertFalse(guard.available("cellular"))
        assertFalse(guard.lost("unrelated"))
        assertFalse(guard.reconcile(setOf("cellular", "wifi")))
    }

    @Test
    fun handoverInvalidatesOnceEvenWithSeveralCallbacks() {
        val guard = NetworkTopologyGuard(setOf("wifi"))
        assertTrue(guard.available("cellular"))
        assertFalse(guard.lost("wifi"))
        assertFalse(guard.reconcile(emptySet()))
        // A manual new session has an independent baseline.
        val next = NetworkTopologyGuard(setOf("cellular"))
        assertFalse(next.available("cellular"))
        assertTrue(next.lost("cellular"))
    }

    @Test
    fun networkLossAndReturnFromOfflineAreBothHandled() {
        assertTrue(NetworkTopologyGuard(setOf("wifi")).lost("wifi"))
        assertTrue(NetworkTopologyGuard(emptySet<String>()).available("wifi"))
    }

    @Test
    fun registrationRaceIsDetectedBySnapshotReconciliation() {
        val guard = NetworkTopologyGuard(setOf("wifi"))
        assertTrue(guard.reconcile(setOf("cellular")))
        assertFalse(guard.available("cellular"))
        assertFalse(guard.lost("wifi"))
    }
}
