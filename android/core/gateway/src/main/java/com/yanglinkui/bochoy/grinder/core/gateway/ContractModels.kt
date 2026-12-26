package com.yanglinkui.bochoy.grinder.core.gateway

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Parameters(
    val targetGrindSetting: Int,
    val motorSetting: Int,
    val feedSetting: Int,
) {
    fun isValid(): Boolean =
        targetGrindSetting in 0..1500 && motorSetting in 0..1500 && feedSetting in 0..150
}

@Serializable
enum class OperationKind {
    @SerialName("discover") DISCOVER,
    @SerialName("bind") BIND,
    @SerialName("loadParameters") LOAD_PARAMETERS,
    @SerialName("smartStart") SMART_START,
    @SerialName("stop") STOP,
    @SerialName("recheck") RECHECK,
}

@Serializable
data class CreateOperationRequest(
    val clientId: String,
    val clientRequestId: String,
    val kind: OperationKind,
    val parameters: Parameters? = null,
    val parametersRevision: String? = null,
    val expectedParameters: Parameters? = null,
    val discoveryOperationId: String? = null,
    val candidateId: String? = null,
) {
    fun validate(): List<String> = buildList {
        if (clientId.isBlank()) add("clientId is required")
        if (clientRequestId.isBlank()) add("clientRequestId is required")
        when (kind) {
            OperationKind.LOAD_PARAMETERS -> {
                if (parameters == null) add("parameters is required")
                else if (!parameters.isValid()) add("parameters are out of range")
            }
            OperationKind.SMART_START -> if (parametersRevision.isNullOrBlank()) add("parametersRevision is required")
            OperationKind.BIND -> {
                if (discoveryOperationId.isNullOrBlank()) add("discoveryOperationId is required")
                if (candidateId.isNullOrBlank()) add("candidateId is required")
            }
            OperationKind.RECHECK -> if (expectedParameters != null && !expectedParameters.isValid()) add("expectedParameters are out of range")
            else -> Unit
        }
        if (kind != OperationKind.LOAD_PARAMETERS && parameters != null) add("parameters is only valid for loadParameters")
        if (kind != OperationKind.SMART_START && parametersRevision != null) add("parametersRevision is only valid for smartStart")
        if (kind != OperationKind.RECHECK && expectedParameters != null) add("expectedParameters is only valid for recheck")
    }
}

@Serializable
enum class ErrorCode(val wireValue: String) {
    @SerialName("invalid_request") INVALID_REQUEST("invalid_request"),
    @SerialName("unauthorized") UNAUTHORIZED("unauthorized"),
    @SerialName("not_found") NOT_FOUND("not_found"),
    @SerialName("request_id_conflict") REQUEST_ID_CONFLICT("request_id_conflict"),
    @SerialName("operation_conflict") OPERATION_CONFLICT("operation_conflict"),
    @SerialName("not_bound") NOT_BOUND("not_bound"),
    @SerialName("parameters_not_ready") PARAMETERS_NOT_READY("parameters_not_ready"),
    @SerialName("stale_parameters") STALE_PARAMETERS("stale_parameters"),
    @SerialName("device_busy") DEVICE_BUSY("device_busy"),
    @SerialName("bluetooth_unavailable") BLUETOOTH_UNAVAILABLE("bluetooth_unavailable"),
    @SerialName("device_unreachable") DEVICE_UNREACHABLE("device_unreachable"),
    @SerialName("not_written") NOT_WRITTEN("not_written"),
    @SerialName("write_unknown") WRITE_UNKNOWN("write_unknown"),
    @SerialName("push_not_in_place") PUSH_NOT_IN_PLACE("push_not_in_place"),
    @SerialName("push_unconfirmed") PUSH_UNCONFIRMED("push_unconfirmed"),
    @SerialName("start_unconfirmed") START_UNCONFIRMED("start_unconfirmed"),
    @SerialName("stop_unconfirmed") STOP_UNCONFIRMED("stop_unconfirmed"),
    @SerialName("result_unconfirmed") RESULT_UNCONFIRMED("result_unconfirmed"),
    @SerialName("cancelled_by_stop") CANCELLED_BY_STOP("cancelled_by_stop"),
    @SerialName("not_executed_requires_retry") NOT_EXECUTED_REQUIRES_RETRY("not_executed_requires_retry"),
    @SerialName("release_unconfirmed") RELEASE_UNCONFIRMED("release_unconfirmed"),
    @SerialName("persistence_unavailable") PERSISTENCE_UNAVAILABLE("persistence_unavailable"),
    @SerialName("internal_error") INTERNAL_ERROR("internal_error"),
}
