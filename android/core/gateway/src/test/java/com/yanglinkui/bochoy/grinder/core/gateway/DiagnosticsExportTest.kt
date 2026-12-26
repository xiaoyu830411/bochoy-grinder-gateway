package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsExportTest {
    private class Clock(var value: Instant) : DiagnosticsClock {
        override fun now(): Instant = value
    }

    @Test
    fun `export is a consistent sorted ZIP and recursively excludes current and rotated credentials`() {
        val current = "current-token-canary-1234567890-abcdefghijkl"
        val rotated = "rotated-token-canary-0987654321-zyxwvutsrqpo"
        val directory = Files.createTempDirectory("diagnostics-export-test").toFile()
        val clock = Clock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock, secretValues = { setOf(current, rotated) })
        store.setEnabled(true)
        store.record(DiagnosticObservation(
            level = DiagnosticLevel.INFO,
            category = DiagnosticCategory.CANDIDATE,
            event = "nearbyDevice",
            operationId = "operation-2",
            platformDeviceId = "AA:BB:CC:DD:EE:FF",
            details = buildJsonObject {
                put("name", "Nearby speaker")
                put("advertisementHex", "0102AABB")
                put("nested", JsonObject(mapOf(
                    "authorization" to JsonPrimitive("Bearer $current"),
                    "apiToken" to JsonPrimitive(rotated),
                    "history" to JsonPrimitive("previous=$rotated"),
                    "samples" to JsonArray(listOf(JsonPrimitive("Bearer $current"))),
                )))
            },
        ))
        clock.value = Instant.parse("2026-12-25T00:00:01Z")
        store.record(DiagnosticObservation(
            level = DiagnosticLevel.ERROR,
            category = DiagnosticCategory.OPERATION,
            event = "failed for $current",
            operationId = "operation-1",
            details = buildJsonObject {
                put("nativeType", "SecurityException")
                put("nativeCode", 3)
                put("permissionGranted", true)
                put("credential", current)
            },
        ))

        val entries = unzip(store.exportZip())
        assertEquals(setOf("manifest.json", "summary.txt", "events.jsonl"), entries.keys)
        val allText = entries.values.joinToString("\n") { String(it, Charsets.UTF_8) }
        assertFalse(allText.contains(current))
        assertFalse(allText.contains(rotated))
        assertFalse(allText.contains("previous=rotated-token"))

        val lines = String(entries.getValue("events.jsonl"), Charsets.UTF_8).lines().filter { it.isNotBlank() }
        assertEquals(2, lines.size)
        val events = lines.map { Json.parseToJsonElement(it) }
        assertEquals(listOf(1, 2), events.map { it.jsonObject.getValue("sequence").jsonPrimitive.content.toInt() })
        assertEquals(listOf("operation-2", "operation-1"), events.map { it.jsonObject.getValue("operationId").jsonPrimitive.content })
        val operationDetails = events[1].jsonObject.getValue("details").jsonObject
        assertFalse(operationDetails.getValue("nativeCode").jsonPrimitive.isString)
        assertEquals(3, operationDetails.getValue("nativeCode").jsonPrimitive.content.toInt())
        assertFalse(operationDetails.getValue("permissionGranted").jsonPrimitive.isString)
        assertEquals(true, operationDetails.getValue("permissionGranted").jsonPrimitive.content.toBooleanStrict())
        assertTrue(String(entries.getValue("summary.txt"), Charsets.UTF_8).contains("operation-1"))
        assertEquals(2, Json.parseToJsonElement(String(entries.getValue("manifest.json"), Charsets.UTF_8)).jsonObject.getValue("eventCount").jsonPrimitive.content.toInt())
        validateAgainstSharedEventSchema(lines)
    }

    @Test
    fun `concurrent clear and export produce only complete pre-clear or post-clear snapshots`() {
        val directory = Files.createTempDirectory("diagnostics-export-clear-race").toFile()
        val clock = Clock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(20) { iteration ->
                store.record(DiagnosticObservation(
                    DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "before-clear-$iteration",
                ))
                val start = CountDownLatch(1)
                val exported = executor.submit<ByteArray> {
                    start.await()
                    store.exportZip()
                }
                val cleared = executor.submit<Unit> {
                    start.await()
                    store.clear()
                }
                start.countDown()
                val entries = unzip(exported.get(30, TimeUnit.SECONDS))
                cleared.get(30, TimeUnit.SECONDS)

                val lines = String(entries.getValue("events.jsonl"), Charsets.UTF_8)
                    .lines().filter { it.isNotBlank() }
                val manifest = Json.parseToJsonElement(String(entries.getValue("manifest.json"), Charsets.UTF_8)).jsonObject
                assertEquals(lines.size, manifest.getValue("eventCount").jsonPrimitive.content.toInt())
                assertTrue(lines.size == 0 || lines.size == 1)
                if (lines.size == 1) {
                    val event = Json.parseToJsonElement(lines.single()).jsonObject
                    assertEquals("before-clear-$iteration", event.getValue("event").jsonPrimitive.content)
                }
                assertEquals(0, store.status().eventCount)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun validateAgainstSharedEventSchema(lines: List<String>) {
        val contractRoot = File(System.getProperty("contractRoot"))
        val input = Files.createTempFile("diagnostic-events", ".jsonl").toFile()
        input.writeText(lines.joinToString("\n", postfix = "\n"))
        val script = """
            import json, jsonschema, sys
            schema = json.load(open(sys.argv[1], encoding='utf-8'))
            with open(sys.argv[2], encoding='utf-8') as source:
                for line in source:
                    if line.strip(): jsonschema.validate(json.loads(line), schema)
        """.trimIndent()
        val process = ProcessBuilder("python3", "-c", script,
            File(contractRoot, "schemas/diagnostic-event.json").absolutePath, input.absolutePath)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals("shared diagnostic-event.json rejected export: $output", 0, process.waitFor())
    }

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val result = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                result[entry.name] = zip.readBytes()
            }
        }
        return result
    }
}
