/* Copyright (c) 2026 Bochoy Grinder. SPDX-License-Identifier: MIT. */
package com.yanglinkui.bochoy.grinder.core.ble

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
enum class DiagnosticLevel {
    @SerialName("debug") DEBUG,
    @SerialName("info") INFO,
    @SerialName("warn") WARN,
    @SerialName("error") ERROR,
}

@Serializable
enum class DiagnosticCategory {
    @SerialName("adapter") ADAPTER,
    @SerialName("candidate") CANDIDATE,
    @SerialName("connection") CONNECTION,
    @SerialName("diagnostics") DIAGNOSTICS,
    @SerialName("gatt") GATT,
    @SerialName("notification") NOTIFICATION,
    @SerialName("operation") OPERATION,
    @SerialName("permission") PERMISSION,
    @SerialName("persistence") PERSISTENCE,
    @SerialName("release") RELEASE,
    @SerialName("scan") SCAN,
}

/** Shared Gateway Contract v1 diagnostic event. Details are constructed from JSON allowlists by callers. */
@Serializable
data class DiagnosticEvent(
    val schemaVersion: Int = 1,
    val sequence: Long,
    val timestamp: String,
    val level: DiagnosticLevel,
    val category: DiagnosticCategory,
    val event: String,
    val operationId: String? = null,
    val connectionGeneration: Long? = null,
    val adapterId: String? = null,
    val platformDeviceId: String? = null,
    val elapsedMillis: Long? = null,
    val details: JsonObject = JsonObject(emptyMap()),
)

/** A naturally occurring observation before the persistent store assigns time and sequence. */
data class DiagnosticObservation(
    val level: DiagnosticLevel,
    val category: DiagnosticCategory,
    val event: String,
    val operationId: String? = null,
    val connectionGeneration: Long? = null,
    val adapterId: String? = null,
    val platformDeviceId: String? = null,
    val elapsedMillis: Long? = null,
    val details: JsonObject = JsonObject(emptyMap()),
)

/** Passive observation boundary. Implementations must isolate all recording failures from device work. */
fun interface DiagnosticSink {
    fun record(observation: DiagnosticObservation)
}

object NoOpDiagnosticSink : DiagnosticSink {
    override fun record(observation: DiagnosticObservation) = Unit
}
