package com.yanglinkui.bochoy.grinder.gateway

/** Listener exposure is deliberately binary: local-only unless the operator explicitly enables LAN. */
data class GatewayListenerConfig(
    val exposeOnLan: Boolean = false,
    val port: Int = 18080,
) {
    init {
        require(port in 1..65_535) { "Gateway port must be in 1..65535" }
    }

    val host: String get() = if (exposeOnLan) "0.0.0.0" else "127.0.0.1"
}
