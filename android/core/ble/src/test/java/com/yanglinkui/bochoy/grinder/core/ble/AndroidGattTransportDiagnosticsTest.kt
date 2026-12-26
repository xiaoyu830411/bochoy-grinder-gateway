package com.yanglinkui.bochoy.grinder.core.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.Process
import android.text.TextUtils
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class AndroidGattTransportDiagnosticsTest {
    @Test
    fun `unfiltered low latency scan records rejection dedup name source services and bounded advertisement evidence`() = runTest {
        mockStatic(TextUtils::class.java).use {
            mockStatic(Process::class.java).use {
                val nativeSettings = mock(ScanSettings::class.java)
                `when`(nativeSettings.scanMode).thenReturn(ScanSettings.SCAN_MODE_LOW_LATENCY)
                mockConstruction(ScanSettings.Builder::class.java) { builder, _ ->
                    `when`(builder.setScanMode(ArgumentMatchers.anyInt())).thenReturn(builder)
                    `when`(builder.build()).thenReturn(nativeSettings)
                }.use {
                val context = mock(Context::class.java)
                val manager = mock(BluetoothManager::class.java)
                val adapter = mock(BluetoothAdapter::class.java)
                val scanner = mock(BluetoothLeScanner::class.java)
                `when`(context.applicationContext).thenReturn(context)
                `when`(context.getSystemService(Context.BLUETOOTH_SERVICE)).thenReturn(manager)
                `when`(manager.adapter).thenReturn(adapter)
                `when`(adapter.isEnabled).thenReturn(true)
                `when`(adapter.bluetoothLeScanner).thenReturn(scanner)
                val observations = mutableListOf<DiagnosticObservation>()
                val transport = AndroidGattTransport(context, scope = backgroundScope, diagnosticSink = { observations += it }) { "operation-scan" }
                val results = async { transport.scanDevices().toList() }
                runCurrent()

                val callback = ArgumentCaptor.forClass(ScanCallback::class.java)
                val settings = ArgumentCaptor.forClass(ScanSettings::class.java)
                verify(scanner).startScan(ArgumentMatchers.isNull(), settings.capture(), callback.capture())
                assertEquals(ScanSettings.SCAN_MODE_LOW_LATENCY, settings.value.scanMode)

                fun result(address: String?, advertised: String?, cached: String?, bytes: ByteArray = byteArrayOf()): ScanResult {
                    val device = mock(BluetoothDevice::class.java)
                    val record = mock(ScanRecord::class.java)
                    val scanResult = mock(ScanResult::class.java)
                    `when`(device.address).thenReturn(address)
                    `when`(device.name).thenReturn(cached)
                    `when`(record.deviceName).thenReturn(advertised)
                    val serviceUuid = mock(ParcelUuid::class.java)
                    `when`(serviceUuid.uuid).thenReturn(UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb"))
                    `when`(record.serviceUuids).thenReturn(listOf(serviceUuid))
                    `when`(record.bytes).thenReturn(bytes)
                    `when`(scanResult.device).thenReturn(device)
                    `when`(scanResult.scanRecord).thenReturn(record)
                    `when`(scanResult.rssi).thenReturn(-61)
                    return scanResult
                }
                callback.value.onScanResult(1, result("aa:bb:cc:dd:ee:ff", "CRYSTAL-advertised", "CRYSTAL-cached", byteArrayOf(1, 2, -1)))
                callback.value.onScanResult(1, result("AA:BB:CC:DD:EE:FF", null, "CRYSTAL-duplicate"))
                callback.value.onScanResult(1, result("11:22:33:44:55:66", "crystal-wrong-case", "CRYSTAL-cached-must-not-win"))
                callback.value.onScanResult(1, result("77:88:99:AA:BB:CC", null, null))
                runCurrent()
                transport.stopScan()
                runCurrent()

                val discovered = results.await()
                assertEquals(listOf("CRYSTAL-advertised"), discovered.map { it.name })
                assertEquals(listOf("AA:BB:CC:DD:EE:FF"), discovered.map { it.transportAddress })
                val matched = observations.single { it.event == "candidateMatched" }
                assertEquals("operation-scan", matched.operationId)
                assertEquals("advertisement", matched.details.getValue("nameSource").jsonPrimitive.content)
                assertEquals("0000180f-0000-1000-8000-00805f9b34fb", matched.details.getValue("serviceUuids").jsonArray.single().jsonPrimitive.content)
                assertEquals("01 02 FF", matched.details.getValue("advertisementHex").jsonPrimitive.content)
                assertEquals(0, observations.count { it.event == "candidateRejected" })
                assertEquals(0, observations.count { it.event == "candidateDuplicate" })
                val summary = observations.single { it.event == "scanStopped" }
                assertEquals(4, summary.details.getValue("rawCount").jsonPrimitive.int)
                assertEquals(1, summary.details.getValue("matchedCount").jsonPrimitive.int)
                assertEquals(2, summary.details.getValue("rejectedCount").jsonPrimitive.int)
                assertEquals(1, summary.details.getValue("duplicateCount").jsonPrimitive.int)
                }
            }
        }
    }

    @Test
    fun `platform scan stop failure is structured and reaches the caller`() = runTest {
        mockStatic(TextUtils::class.java).use {
            mockStatic(Process::class.java).use {
                val nativeSettings = mock(ScanSettings::class.java)
                mockConstruction(ScanSettings.Builder::class.java) { builder, _ ->
                    `when`(builder.setScanMode(ArgumentMatchers.anyInt())).thenReturn(builder)
                    `when`(builder.build()).thenReturn(nativeSettings)
                }.use {
                    val context = mock(Context::class.java)
                    val manager = mock(BluetoothManager::class.java)
                    val adapter = mock(BluetoothAdapter::class.java)
                    val scanner = mock(BluetoothLeScanner::class.java)
                    `when`(context.applicationContext).thenReturn(context)
                    `when`(context.getSystemService(Context.BLUETOOTH_SERVICE)).thenReturn(manager)
                    `when`(manager.adapter).thenReturn(adapter)
                    `when`(adapter.isEnabled).thenReturn(true)
                    `when`(adapter.bluetoothLeScanner).thenReturn(scanner)
                    val observations = mutableListOf<DiagnosticObservation>()
                    val transport = AndroidGattTransport(context, scope = backgroundScope, diagnosticSink = { observations += it })
                    val results = async { transport.scanDevices().toList() }
                    runCurrent()
                    verify(scanner).startScan(
                        ArgumentMatchers.isNull(),
                        ArgumentMatchers.any(ScanSettings::class.java),
                        ArgumentMatchers.any(ScanCallback::class.java),
                    )
                    Mockito.doThrow(SecurityException("permission revoked")).`when`(scanner)
                        .stopScan(ArgumentMatchers.any(ScanCallback::class.java))

                    val gatt = mock(android.bluetooth.BluetoothGatt::class.java)
                    AndroidGattTransport::class.java.getDeclaredField("gatt").apply {
                        isAccessible = true
                        set(transport, gatt)
                    }
                    assertThrows(TransportException.PermissionDenied::class.java) { transport.close() }
                    verify(gatt).disconnect()
                    verify(gatt).close()
                    runCurrent()
                    assertEquals(emptyList<DiscoveredGrinder>(), results.await())
                    val failure = observations.single { it.event == "scanFailed" }
                    assertEquals("PermissionDenied", failure.details.getValue("nativeType").jsonPrimitive.content)
                }
            }
        }
    }

    @Test
    fun `production transport emits permission and missing adapter observations through injected sink`() = runTest {
        mockStatic(TextUtils::class.java).use {
            mockStatic(Process::class.java).use {
            val context = mock(Context::class.java)
            `when`(context.applicationContext).thenReturn(context)
            val observations = mutableListOf<DiagnosticObservation>()
            val transport = AndroidGattTransport(context, diagnosticSink = { observations += it }) { "operation-native" }

            try {
                transport.scanDevices().collect()
            } catch (_: TransportException.BluetoothUnavailable) {
                // Expected with no Android BluetoothManager in this JVM fixture.
            }

            assertTrue(observations.any { it.event == "permissionResult" && it.operationId == "operation-native" })
            assertEquals("adapterUnavailable", observations.last().event)
            transport.close()
            }
        }
    }
}
