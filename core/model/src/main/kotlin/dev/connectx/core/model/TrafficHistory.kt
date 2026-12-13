package dev.connectx.core.model

/** Numeric Lab counters only. No target, payload, DNS answer or session identifier. */
data class TrafficSample(
    val mode: EngineMode,
    val uploadedBytes: Long,
    val downloadedBytes: Long,
    val latencyMillis: Long?,
    val connections: Long,
)

/** Oldest first. The UI and reducer share one immutable snapshot per completion. */
class TrafficHistory private constructor(val samples: List<TrafficSample>) {
    val latest = samples.lastOrNull()
    val uploadedBytes = samples.sumOf { it.uploadedBytes }
    val downloadedBytes = samples.sumOf { it.downloadedBytes }
    val bytesByMode = samples.groupBy { it.mode }.mapValues { (_, entries) ->
        entries.sumOf { it.uploadedBytes + it.downloadedBytes }
    }

    internal fun append(sample: TrafficSample): TrafficHistory {
        // Keep both directions and their combined window total representable.
        if (sample.uploadedBytes !in 0L..MAX_COUNTER || sample.downloadedBytes !in 0L..MAX_COUNTER ||
            sample.connections < 0 || (sample.latencyMillis != null && sample.latencyMillis < 0)
        ) return this
        return TrafficHistory((samples + sample).takeLast(CAPACITY))
    }

    companion object {
        const val CAPACITY = 12
        private const val MAX_COUNTER = Long.MAX_VALUE / (2 * CAPACITY)
        val EMPTY = TrafficHistory(emptyList())
    }
}
