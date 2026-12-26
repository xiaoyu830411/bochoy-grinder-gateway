package com.yanglinkui.bochoy.grinder.core.ble

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidBluetoothDiagnosticsTest {
    private class RecordingSink : DiagnosticSink {
        val observations = mutableListOf<DiagnosticObservation>()
        override fun record(observation: DiagnosticObservation) { observations += observation }
    }

    @Test
    fun `native callbacks record structured passive evidence and aggregate nearby advertisements`() {
        val sink = RecordingSink()
        val diagnostics = AndroidBluetoothDiagnostics(null, sink, operationId = { "operation-9" })
        diagnostics.permissions("scan", mapOf("BLUETOOTH_SCAN" to false, "BLUETOOTH_CONNECT" to true), 36)
        diagnostics.bluetoothState("poweredOn", true)
        diagnostics.scanStarted()
        diagnostics.rawDiscovered("aa:bb", "Nearby", -70, listOf("180F"), "0102", callbackType = 1)
        diagnostics.rawDiscovered("aa:bb", "Nearby renamed", -60, listOf("180F"), "0103", callbackType = 2)
        diagnostics.rawDiscovered("cc:dd", null, -90, emptyList(), "")
        diagnostics.scanRejected("cc:dd", "missingName")
        diagnostics.scanDuplicate("aa:bb")
        diagnostics.discovered("aa:bb", "CRYSTAL-A", -60, "advertisement", listOf("180F"), "0103")
        diagnostics.scanFailed(TransportException.ScanFailed(2))
        diagnostics.scanStopped()
        diagnostics.gattCallback("notify", CrystalGATT.Characteristic.SYSTEM_STATE, byteArrayOf(0, 1), null)
        diagnostics.disconnectRequested("aa:bb")

        val permission = sink.observations.single { it.event == "permissionResult" }
        assertEquals(DiagnosticCategory.PERMISSION, permission.category)
        assertEquals("operation-9", permission.operationId)
        assertFalse(permission.details.getValue("BLUETOOTH_SCAN").jsonPrimitive.content.toBoolean())
        assertEquals(36, permission.details.getValue("sdkInt").jsonPrimitive.int)
        val scanFailure = sink.observations.single { it.event == "scanFailed" }
        assertEquals(2, scanFailure.details.getValue("nativeCode").jsonPrimitive.int)
        assertEquals("ScanFailed", scanFailure.details.getValue("nativeType").jsonPrimitive.content)
        val summary = sink.observations.single { it.event == "scanStopped" }
        assertEquals(3, summary.details.getValue("rawCount").jsonPrimitive.int)
        assertEquals(1, summary.details.getValue("matchedCount").jsonPrimitive.int)
        assertEquals(1, summary.details.getValue("rejectedCount").jsonPrimitive.int)
        assertEquals(1, summary.details.getValue("duplicateCount").jsonPrimitive.int)
        val nearbyDevices = summary.details.getValue("nearbyDevices").jsonArray
        assertEquals(2, nearbyDevices.size)
        val nearby = nearbyDevices.map { it.jsonObject }.single { it.getValue("platformDeviceId").jsonPrimitive.content == "AA:BB" }
        assertEquals("AA:BB", nearby.getValue("platformDeviceId").jsonPrimitive.content)
        assertEquals(2, nearby.getValue("count").jsonPrimitive.int)
        assertEquals(-70, nearby.getValue("minRssi").jsonPrimitive.int)
        assertEquals(-60, nearby.getValue("maxRssi").jsonPrimitive.int)
        assertTrue(nearby.getValue("advertisementChanged").jsonPrimitive.content.toBoolean())
        assertEquals("0103", nearby.getValue("latestAdvertisementHex").jsonPrimitive.content)
        assertEquals(2, nearby.getValue("callbackType").jsonPrimitive.int)
        assertEquals("notify", sink.observations.single { it.category == DiagnosticCategory.NOTIFICATION }.event)
        assertEquals(DiagnosticCategory.RELEASE, sink.observations.last().category)
    }

    @Test
    fun `repeated advertisements aggregate by platform identity instead of unbounded candidate events`() {
        val sink = RecordingSink()
        val diagnostics = AndroidBluetoothDiagnostics(null, sink)
        diagnostics.scanStarted()
        repeat(25) {
            diagnostics.rawDiscovered("aa:bb", "Other", -70)
            diagnostics.scanRejected("aa:bb", "namePrefixMismatch")
        }
        diagnostics.rawDiscovered("cc:dd", "CRYSTAL-A", -60)
        diagnostics.discovered("cc:dd", "CRYSTAL-A", -60)
        repeat(25) {
            diagnostics.rawDiscovered("cc:dd", "CRYSTAL-A", -60)
            diagnostics.scanDuplicate("cc:dd")
        }
        diagnostics.scanStopped()

        assertEquals(0, sink.observations.count { it.event == "candidateRejected" })
        assertEquals(0, sink.observations.count { it.event == "candidateDuplicate" })
        assertEquals(1, sink.observations.count { it.event == "candidateMatched" })
        val summary = sink.observations.single { it.event == "scanStopped" }
        assertEquals(51, summary.details.getValue("rawCount").jsonPrimitive.int)
        assertEquals(1, summary.details.getValue("matchedCount").jsonPrimitive.int)
        assertEquals(25, summary.details.getValue("rejectedCount").jsonPrimitive.int)
        assertEquals(25, summary.details.getValue("duplicateCount").jsonPrimitive.int)
        val devices = summary.details.getValue("nearbyDevices").jsonArray.map { it.jsonObject }
        assertEquals(2, devices.size)
        val rejected = devices.single { it.getValue("platformDeviceId").jsonPrimitive.content == "AA:BB" }
        assertEquals(25, rejected.getValue("count").jsonPrimitive.int)
        assertEquals(25, rejected.getValue("rejectedCount").jsonPrimitive.int)
        assertEquals(25, rejected.getValue("rejectionReasons").jsonObject.getValue("namePrefixMismatch").jsonPrimitive.int)
        val duplicate = devices.single { it.getValue("platformDeviceId").jsonPrimitive.content == "CC:DD" }
        assertEquals(26, duplicate.getValue("count").jsonPrimitive.int)
        assertEquals(25, duplicate.getValue("duplicateCount").jsonPrimitive.int)
    }

    @Test
    fun `scan snapshots and native callbacks serialize shared callback state`() {
        val observations = Collections.synchronizedList(mutableListOf<DiagnosticObservation>())
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val sink = DiagnosticSink { observation ->
            observations += observation
            if (observation.event == "scanStopped" && stopEntered.count > 0) {
                stopEntered.countDown()
                releaseStop.await(5, TimeUnit.SECONDS)
            }
        }
        val diagnostics = AndroidBluetoothDiagnostics(null, sink)
        diagnostics.scanStarted()
        diagnostics.rawDiscovered("aa:bb", "First", -70)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val stopping = executor.submit { diagnostics.scanStopped() }
            assertTrue(stopEntered.await(5, TimeUnit.SECONDS))
            val callbackStarted = CountDownLatch(1)
            val callback = executor.submit {
                callbackStarted.countDown()
                diagnostics.rawDiscovered("cc:dd", "Second", -60)
            }
            assertTrue(callbackStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { callback.get(100, TimeUnit.MILLISECONDS) }

            releaseStop.countDown()
            stopping.get(5, TimeUnit.SECONDS)
            callback.get(5, TimeUnit.SECONDS)
            diagnostics.scanStopped()

            val summaries = observations.filter { it.event == "scanStopped" }
            assertEquals(2, summaries.size)
            assertEquals(listOf(1, 1), summaries.map { it.details.getValue("rawCount").jsonPrimitive.int })
            assertEquals(
                listOf("AA:BB", "CC:DD"),
                summaries.map { it.details.getValue("nearbyDevices").jsonArray.single().jsonObject.getValue("platformDeviceId").jsonPrimitive.content },
            )
        } finally {
            releaseStop.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `connection gatt notification and release observations carry the native generation`() {
        val sink = RecordingSink()
        val diagnostics = AndroidBluetoothDiagnostics(null, sink, { "operation-connection" }, { 7L })
        diagnostics.connectStarted("AA:BB")
        diagnostics.gattCallback("read", CrystalGATT.Characteristic.SYSTEM_STATE, byteArrayOf(0, 0), null)
        diagnostics.gattCallback("notify", CrystalGATT.Characteristic.SYSTEM_STATE, byteArrayOf(0, 1), null)
        diagnostics.disconnectRequested("AA:BB")

        assertEquals(4, sink.observations.size)
        assertTrue(sink.observations.all { it.connectionGeneration == 7L })
        assertTrue(sink.observations.all { it.operationId == "operation-connection" })
    }

    @Test
    fun `diagnostic sink failure cannot escape a native callback`() {
        val diagnostics = AndroidBluetoothDiagnostics(null, DiagnosticSink { error("injected sink failure") }, operationId = { null })
        diagnostics.bluetoothState("poweredOff", false)
        diagnostics.scanStarted()
        diagnostics.disconnectRequested(null)
    }
}
