package com.yanglinkui.bochoy.grinder.core.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class OperationState {
    @SerialName("queued") QUEUED,
    @SerialName("running") RUNNING,
    @SerialName("succeeded") SUCCEEDED,
    @SerialName("failed") FAILED,
    @SerialName("superseded") SUPERSEDED,
    @SerialName("cancelled") CANCELLED;
    fun isTerminal(): Boolean = this != QUEUED && this != RUNNING
}

@Serializable
enum class OperationPhase {
    @SerialName("validating") VALIDATING,
    @SerialName("queued") QUEUED,
    @SerialName("scanning") SCANNING,
    @SerialName("connecting") CONNECTING,
    @SerialName("preflight") PREFLIGHT,
    @SerialName("writing") WRITING,
    @SerialName("adjusting") ADJUSTING,
    @SerialName("verifying") VERIFYING,
    @SerialName("recovering") RECOVERING,
    @SerialName("starting") STARTING,
    @SerialName("grinding") GRINDING,
    @SerialName("stopping") STOPPING,
    @SerialName("releasing") RELEASING,
    @SerialName("completed") COMPLETED,
}

@Serializable
data class GatewayError(
    val code: ErrorCode,
    val message: String,
    val retryable: Boolean,
    val operationId: String? = null,
)

@Serializable
data class Operation(
    val contractVersion: Int = 1,
    val operationId: String,
    val kind: OperationKind,
    val state: OperationState,
    val phase: OperationPhase,
    val clientId: String,
    val clientRequestId: String,
    val createdAt: String,
    val updatedAt: String,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val parameters: Parameters? = null,
    val parametersRevision: String? = null,
    val result: JsonObject? = null,
    val error: GatewayError? = null,
)

@Serializable
data class StoredRequestKey(
    val clientId: String,
    val clientRequestId: String,
    val requestFingerprint: String,
)

@Serializable
data class StoredOperation(
    val operation: Operation,
    val requestFingerprint: String,
    val request: CreateOperationRequest? = null,
    val writeIntentRegistered: Boolean = false,
    val writeStep: String? = null,
    val confirmedGrinding: Boolean = false,
    val requestKeys: List<StoredRequestKey> = emptyList(),
    val stopRequested: Boolean = false,
)

@Serializable
data class ReadyRevision(
    val parametersRevision: String,
    val parameters: Parameters,
    val verifiedAt: String,
)

@Serializable
enum class BindingState { @SerialName("bound") BOUND, @SerialName("unbound") UNBOUND }

@Serializable
data class Binding(
    val state: BindingState = BindingState.UNBOUND,
    val displayName: String? = null,
    val platformDeviceId: String? = null,
)

@Serializable
data class DiscoveryCandidate(
    val candidateId: String,
    val displayName: String,
    val platformDeviceId: String,
)

@Serializable
data class DiscoveryRecord(
    val discoveryOperationId: String,
    val candidates: List<DiscoveryCandidate>,
)

@Serializable
data class PersistedGateway(
    val operations: List<StoredOperation> = emptyList(),
    val ready: ReadyRevision? = null,
    val binding: Binding = Binding(),
    val discoveries: List<DiscoveryRecord> = emptyList(),
)
