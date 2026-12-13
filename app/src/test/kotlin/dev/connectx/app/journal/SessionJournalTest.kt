package dev.connectx.app.journal

import dev.connectx.app.connectivity.ConnectivityReport
import dev.connectx.app.connectivity.ProbeFailure
import dev.connectx.app.connectivity.ProbeOutcome
import dev.connectx.app.connectivity.ProbeStage
import dev.connectx.app.connectivity.ProbeStep
import dev.connectx.core.model.ConnectionEvent
import dev.connectx.core.model.EngineMode
import org.junit.Assert.*
import org.junit.Test

class SessionJournalTest {
    private val journal = SessionJournal { 1234L }

    @Test fun revokeIsAClassifiedErrorAndClearingTrafficLeavesJournalIntact() {
        journal.configure(true)
        journal.record(ConnectionEvent.Failed("secret", revoked = true), EngineMode.NATIVE_TCP_PROBE)
        journal.record(ConnectionEvent.ClearTraffic, EngineMode.FOUNDATION)
        assertEquals(JournalKind.REVOKED, journal.entries.single().kind)
        assertTrue(JournalFilter.ERRORS.matches(journal.entries.single()))
        assertFalse(journal.entries.toString().contains("secret"))
    }

    @Test fun optInBoundAndErase() {
        journal.record(JournalKind.STARTED)
        assertTrue(journal.entries.isEmpty())
        journal.configure(true)
        repeat(100) { journal.record(JournalKind.STARTED) }
        assertEquals((100L downTo 37L).toList(), journal.entries.map { it.sequence })
        journal.clear()
        assertTrue(journal.enabled)
        assertTrue(journal.entries.isEmpty())
        journal.record(JournalKind.STOPPED)
        assertEquals(101L, journal.entries.single().sequence)
        journal.configure(false)
        journal.record(JournalKind.FAILED)
        assertTrue(journal.entries.isEmpty())
        journal.configure(true)
        assertTrue(journal.entries.isEmpty())
    }

    @Test fun dropsAllFreeTextAndFiltersOnlyRequestedEvents() {
        journal.configure(true)
        val secret = "private.example.org 192.0.2.10"
        journal.record(ConnectionEvent.Failed(secret), EngineMode.FOUNDATION)
        journal.record(ConnectionEvent.NativeAvailabilityChecked(true, secret, secret, secret), EngineMode.FOUNDATION)
        journal.record(ConnectionEvent.DnsProbeCompleted(23, 0, 0, 0, 0, 0, 0, secret), EngineMode.NATIVE_DNS_PROBE)
        journal.record(ConnectivityReport(listOf(ProbeStep(ProbeStage.DNS, ProbeOutcome.FAILED, 8, ProbeFailure.DNS_TIMEOUT))))
        journal.record(ConnectivityReport(ProbeStage.entries.map { ProbeStep(it, ProbeOutcome.PASSED, 3) }, 404))
        assertFalse(journal.entries.toString().contains("example.org"))
        assertFalse(journal.entries.toString().contains("192.0.2.10"))
        assertEquals(5, journal.entries.count(JournalFilter.ALL::matches))
        val direct = journal.entries.filter(JournalFilter.HTTPS::matches)
        assertEquals(listOf(JournalKind.DIRECT_RESPONSE, JournalKind.DIRECT_FAILURE), direct.map { it.kind })
        assertEquals(404, direct.first().httpStatus)
        assertEquals(12L, direct.first().durationMillis)
        assertEquals(ProbeFailure.DNS_TIMEOUT, direct.last().failure)
        assertEquals(listOf(JournalKind.DIRECT_FAILURE, JournalKind.FAILED),
            journal.entries.filter(JournalFilter.ERRORS::matches).map { it.kind })
    }
}
