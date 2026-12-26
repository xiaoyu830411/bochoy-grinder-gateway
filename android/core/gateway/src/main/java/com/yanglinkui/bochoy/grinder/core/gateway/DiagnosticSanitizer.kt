package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Structured allowlisting plus recursive credential cleanup for all diagnostic strings. */
internal class DiagnosticSanitizer(private val secretValues: () -> Set<String>) {
    private val excludedKey = Regex("(?i)(token|authorization|credential|secret)")
    private val bearerValue = Regex("(?i)Bearer\\s+[A-Za-z0-9._~+/=-]+")

    fun observation(input: DiagnosticObservation): DiagnosticObservation = input.copy(
        event = string(input.event).take(128).ifBlank { "redacted" },
        operationId = input.operationId?.let { string(it).take(512) },
        adapterId = input.adapterId?.let { string(it).take(512) },
        platformDeviceId = input.platformDeviceId?.let { string(it).take(512) },
        details = objectValue(input.details),
    )

    fun string(input: String): String = redact(input).take(16_384)

    fun exportText(input: String): String = redact(input)

    private fun redact(input: String): String {
        var result = bearerValue.replace(input, "[redacted]")
        secretValues().filter { it.length >= 8 }.sortedByDescending { it.length }.forEach { secret ->
            result = result.replace(secret, "[redacted]")
        }
        return result
    }

    private fun objectValue(input: JsonObject): JsonObject = JsonObject(
        input.entries.filterNot { excludedKey.containsMatchIn(it.key) }.take(128).associate { (key, value) ->
            key to jsonValue(value)
        },
    )

    private fun jsonValue(input: JsonElement): JsonElement = when (input) {
        is JsonObject -> objectValue(input)
        is JsonArray -> JsonArray(input.take(256).map { jsonValue(it) })
        is JsonPrimitive -> if (input.isString) JsonPrimitive(string(input.content)) else input
        JsonNull -> JsonNull
    }
}
