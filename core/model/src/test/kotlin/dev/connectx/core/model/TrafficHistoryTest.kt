package dev.connectx.core.model

import org.junit.Assert.*
import org.junit.Test

class TrafficHistoryTest {
    private fun reduce(vararg events: ConnectionEvent) =
        events.fold(ConnectionUiState(), ConnectionStateReducer::reduce)

    @Test fun orderIsChronologicalAndOneSampleSuppliesAllLatestCounters() {
        val history = reduce(
            ConnectionEvent.StrategyProbeCompleted("lab", 2, 1, 21, 100, 8, 1),
            ConnectionEvent.DnsProbeCompleted(19, 10, 14, 1, 2, 1, 1, "private.example"),
            ConnectionEvent.UdpProbeCompleted(16, 13, 12, 3, 5),
            ConnectionEvent.ProbeCompleted(5, 6, 8, 2),
        ).traffic
        assertEquals(TrafficSample(EngineMode.NATIVE_TCP_PROBE, 6, 8, 5, 2), history.latest)
        assertEquals(129L, history.uploadedBytes)
        assertEquals(42L, history.downloadedBytes)
        assertEquals(24L, history.bytesByMode.getValue(EngineMode.NATIVE_DNS_PROBE))
        assertEquals(25L, history.bytesByMode.getValue(EngineMode.NATIVE_UDP_PROBE))
        assertFalse(history.samples.toString().contains("private.example"))
    }

    @Test fun evaluationWithMissingLatencyNeverBorrowsThePreviousValue() {
        val result = ConnectionEvent.StrategyEvaluationCompleted(
            "lab", 0, 0, "skip", "reason", null, null, null, null, null, null, null, null,
            1, 2, 0, "closed", null,
        )
        val history = reduce(ConnectionEvent.ProbeCompleted(5, 10, 8, 2), result).traffic
        assertEquals(EngineMode.NATIVE_STRATEGY_EVALUATION, history.latest?.mode)
        assertNull(history.latest?.latencyMillis)
        assertEquals(3L, history.bytesByMode.getValue(EngineMode.NATIVE_STRATEGY_EVALUATION))
    }

    @Test fun windowEvictsOldestAndClearPreservesTheCurrentSessionAndDiagnostics() {
        val probes = (0..TrafficHistory.CAPACITY).map { ConnectionEvent.ProbeCompleted(it.toLong(), 1, 2, 3) }
        val state = reduce(*probes.toTypedArray(), ConnectionEvent.StartRequested(EngineMode.NATIVE_UDP_PROBE))
        assertEquals(TrafficHistory.CAPACITY, state.traffic.samples.size)
        assertEquals(1L, state.traffic.samples.first().latencyMillis)
        assertEquals(TrafficHistory.CAPACITY * 3L, state.traffic.bytesByMode.getValue(EngineMode.NATIVE_TCP_PROBE))
        val cleared = ConnectionStateReducer.reduce(state, ConnectionEvent.ClearTraffic)
        assertEquals(state.copy(traffic = TrafficHistory.EMPTY), cleared)
        assertNull(cleared.traffic.latest)
        assertTrue(cleared.traffic.bytesByMode.isEmpty())
        assertFalse(state.traffic.samples.isEmpty())
    }

    @Test fun invalidCountersCancellationAndRevocationDoNotInventSamples() {
        val state = reduce(
            ConnectionEvent.ProbeCompleted(1, -1, 2, 1),
            ConnectionEvent.ProbeCompleted(1, Long.MAX_VALUE, 2, 1),
            ConnectionEvent.UdpProbeCompleted(1, 2, 3, -1, 0),
            ConnectionEvent.DnsProbeCompleted(-1, 2, 3, 1, 2, 1, 1, "example"),
            ConnectionEvent.TunnelStopped,
            ConnectionEvent.Failed("revoked", revoked = true),
        )
        assertSame(TrafficHistory.EMPTY, state.traffic)
        assertEquals(ConnectionState.ERROR, state.state)
        assertEquals(state, ConnectionStateReducer.reduce(state, ConnectionEvent.ClearTraffic))
    }
}
