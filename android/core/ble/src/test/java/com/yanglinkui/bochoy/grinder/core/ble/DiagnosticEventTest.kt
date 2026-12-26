package com.yanglinkui.bochoy.grinder.core.ble

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiagnosticEventTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `shared event model contains every required field including explicit null associations`() {
        val event = DiagnosticEvent(
            sequence = 7,
            timestamp = "2026-12-25T00:01:02Z",
            level = DiagnosticLevel.INFO,
            category = DiagnosticCategory.SCAN,
            event = "scanResult",
            operationId = "operation-1",
            elapsedMillis = 125,
            details = JsonObject(mapOf("rssi" to JsonPrimitive(-61))),
        )

        val encoded = json.encodeToString(DiagnosticEvent.serializer(), event)
        val objectValue = json.parseToJsonElement(encoded).jsonObject
        assertEquals(1, objectValue.getValue("schemaVersion").jsonPrimitive.content.toInt())
        assertEquals(7, objectValue.getValue("sequence").jsonPrimitive.content.toInt())
        assertEquals("info", objectValue.getValue("level").jsonPrimitive.content)
        assertEquals("scan", objectValue.getValue("category").jsonPrimitive.content)
        assertNull(objectValue.getValue("connectionGeneration").jsonPrimitive.contentOrNull)
        assertNull(objectValue.getValue("adapterId").jsonPrimitive.contentOrNull)
        assertNull(objectValue.getValue("platformDeviceId").jsonPrimitive.contentOrNull)
        assertEquals(-61, objectValue.getValue("details").jsonObject.getValue("rssi").jsonPrimitive.content.toInt())
    }
}
