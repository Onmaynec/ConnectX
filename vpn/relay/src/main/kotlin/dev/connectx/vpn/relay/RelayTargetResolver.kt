package dev.connectx.vpn.relay

/** A validated TCP target selected after an authenticated SOCKS5 request. */
data class RelayTarget(
    val host: String,
    val port: Int,
) {
    init {
        require(host.isNotBlank()) { "Relay target host is blank" }
        require(port in 1..65535) { "Relay target port is invalid: $port" }
    }
}

/** Select the protected destination before creating an outbound socket. */
fun interface RelayTargetResolver {
    fun resolve(host: String, port: Int): RelayTarget

    companion object {
        val DENY_ALL = RelayTargetResolver { _, _ ->
            throw IllegalArgumentException("TCP is disabled for this session")
        }
    }
}

/** An authenticated client may request only the configured endpoint. */
class ExactRelayTargetOverride(
    private val source: RelayTarget,
    private val destination: RelayTarget,
) : RelayTargetResolver {
    override fun resolve(host: String, port: Int): RelayTarget {
        require(host == source.host && port == source.port) { "TCP target outside allow-list" }
        return destination
    }
}
