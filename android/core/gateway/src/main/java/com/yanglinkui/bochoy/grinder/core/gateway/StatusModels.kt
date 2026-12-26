package com.yanglinkui.bochoy.grinder.core.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class ServiceState { @SerialName("running") RUNNING, @SerialName("degraded") DEGRADED }

@Serializable
data class ServiceInfo(val state: ServiceState, val version: String)

@Serializable
enum class PhysicalConnectionState {
    @SerialName("disconnected") DISCONNECTED,
    @SerialName("connecting") CONNECTING,
    @SerialName("connected") CONNECTED,
    @SerialName("disconnecting") DISCONNECTING,
    @SerialName("releaseUnconfirmed") RELEASE_UNCONFIRMED,
}

@Serializable
data class PhysicalConnectionInfo(val state: PhysicalConnectionState, val generation: Long)

@Serializable
data class GatewayStatus(
    val contractVersion: Int = 1,
    val service: ServiceInfo,
    val binding: Binding,
    val physicalConnection: PhysicalConnectionInfo,
    val activeOperations: List<Operation>,
    val ready: ReadyRevision?,
    val observation: Observation,
    val lastError: GatewayError?,
)
