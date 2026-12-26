/* Copyright (c) 2026 Bochoy Grinder. SPDX-License-Identifier: MIT. Derived from bochoy-grinder-android; see LICENSE. */
package com.yanglinkui.bochoy.grinder.core.ble

import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import java.time.Instant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Structured, passive observations from the existing native Android BLE path. */
internal class AndroidBluetoothDiagnostics(
    private val log: DiagnosticLog?,
    private val sink: DiagnosticSink? = null,
    private val operationId: () -> String? = { null },
    private val connectionGeneration: () -> Long? = { null },
) {
    private data class Nearby(
        val firstSeenAt: String,
        var lastSeenAt: String,
        var count: Int,
        var latestName: String?,
        var minRssi: Int,
        var maxRssi: Int,
        var serviceUuids: List<String>,
        var latestAdvertisementHex: String,
        var advertisementChanged: Boolean,
        var callbackType: Int?,
        var rejectedCount: Int = 0,
        var duplicateCount: Int = 0,
        val rejectionReasons: MutableMap<String, Int> = mutableMapOf(),
    )

    private var rawCount = 0
    private var matchedCount = 0
    private var rejectedCount = 0
    private var duplicateCount = 0
    private val nearby = linkedMapOf<String, Nearby>()

    fun permissions(operation: String, grants: Map<String, Boolean>, sdkInt: Int) {
        emit(DiagnosticLevel.INFO, DiagnosticCategory.PERMISSION, "permissionResult", JsonObject(buildMap {
            put("operation", JsonPrimitive(operation))
            put("sdkInt", JsonPrimitive(sdkInt))
            grants.forEach { (permission, granted) -> put(permission, JsonPrimitive(granted)) }
        }))
    }

    fun bluetoothState(state: String, enabled: Boolean?) {
        write(DiagnosticLog.Level.INFO, "BLUETOOTH", "state=$state enabled=$enabled")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.ADAPTER, "adapterState", details(
            "state" to state, "enabled" to enabled,
        ))
    }

    fun adapterUnavailable() {
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.ADAPTER, "adapterUnavailable", details("nativeType" to "BluetoothAdapterUnavailable"))
    }

    fun scannerUnavailable() {
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.ADAPTER, "scannerUnavailable", details("nativeType" to "BluetoothLeScannerUnavailable"))
    }

    fun scanStarted() {
        write(DiagnosticLog.Level.INFO, "SCAN", "started services=all namePrefix=${CrystalGATT.DEVICE_NAME_PREFIX}")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "scanStarted", details(
            "scanMode" to "LOW_LATENCY", "namePrefix" to CrystalGATT.DEVICE_NAME_PREFIX,
            "serviceFilter" to null,
        ))
    }

    fun scanFailed(error: Throwable) {
        write(DiagnosticLog.Level.ERROR, "SCAN", "failed error=${describe(error)}")
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.SCAN, "scanFailed", nativeDetails(error))
    }

    @Synchronized
    fun scanStopped() {
        write(DiagnosticLog.Level.INFO, "SCAN", "stopped")
        val nearbyJson = JsonArray(nearby.map { (id, item) ->
            JsonObject(mapOf(
                "platformDeviceId" to JsonPrimitive(id),
                "firstSeenAt" to JsonPrimitive(item.firstSeenAt),
                "lastSeenAt" to JsonPrimitive(item.lastSeenAt),
                "count" to JsonPrimitive(item.count),
                "latestName" to item.latestName.json(),
                "minRssi" to JsonPrimitive(item.minRssi),
                "maxRssi" to JsonPrimitive(item.maxRssi),
                "serviceUuids" to strings(item.serviceUuids),
                "latestAdvertisementHex" to JsonPrimitive(item.latestAdvertisementHex),
                "advertisementChanged" to JsonPrimitive(item.advertisementChanged),
                "callbackType" to (item.callbackType?.let { JsonPrimitive(it) } ?: JsonNull),
                "rejectedCount" to JsonPrimitive(item.rejectedCount),
                "duplicateCount" to JsonPrimitive(item.duplicateCount),
                "rejectionReasons" to JsonObject(item.rejectionReasons.mapValues { (_, count) -> JsonPrimitive(count) }),
            ))
        })
        emit(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "scanStopped", JsonObject(mapOf(
            "rawCount" to JsonPrimitive(rawCount),
            "matchedCount" to JsonPrimitive(matchedCount),
            "rejectedCount" to JsonPrimitive(rejectedCount),
            "duplicateCount" to JsonPrimitive(duplicateCount),
            "nearbyDevices" to nearbyJson,
        )))
        rawCount = 0
        matchedCount = 0
        rejectedCount = 0
        duplicateCount = 0
        nearby.clear()
    }

    @Synchronized
    fun rawDiscovered(
        id: String,
        name: String?,
        rssi: Int,
        serviceUuids: List<String> = emptyList(),
        advertisementHex: String = "",
        callbackType: Int? = null,
    ) {
        write(DiagnosticLog.Level.DEBUG, "DISCOVERY", "raw id=$id name=${name ?: "nil"} rssi=$rssi")
        rawCount++
        val normalized = AndroidScanFilter.normalizeAddress(id)
        val now = Instant.now().toString()
        val boundedHex = advertisementHex.take(2048)
        val existing = nearby[normalized]
        if (existing == null) {
            nearby[normalized] = Nearby(now, now, 1, name, rssi, rssi, serviceUuids.take(32), boundedHex, false, callbackType)
        } else {
            existing.lastSeenAt = now
            existing.count++
            existing.latestName = name
            existing.minRssi = minOf(existing.minRssi, rssi)
            existing.maxRssi = maxOf(existing.maxRssi, rssi)
            existing.advertisementChanged = existing.advertisementChanged || existing.latestAdvertisementHex != boundedHex
            existing.latestAdvertisementHex = boundedHex
            existing.serviceUuids = serviceUuids.take(32)
            existing.callbackType = callbackType
        }
    }

    @Synchronized
    fun scanRejected(id: String, reason: String) {
        rejectedCount++
        nearby[AndroidScanFilter.normalizeAddress(id)]?.let { item ->
            item.rejectedCount++
            item.rejectionReasons[reason] = (item.rejectionReasons[reason] ?: 0) + 1
        }
    }

    @Synchronized
    fun scanDuplicate(id: String) {
        duplicateCount++
        nearby[AndroidScanFilter.normalizeAddress(id)]?.duplicateCount++
    }

    @Synchronized
    fun discovered(
        id: String,
        name: String,
        rssi: Int,
        nameSource: String = "unknown",
        serviceUuids: List<String> = emptyList(),
        advertisementHex: String = "",
    ) {
        matchedCount++
        write(DiagnosticLog.Level.INFO, "DISCOVERY", "device=$name id=$id rssi=$rssi")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.CANDIDATE, "candidateMatched", details(
            "name" to name, "nameSource" to nameSource, "rssi" to rssi,
            "serviceUuids" to serviceUuids, "advertisementHex" to advertisementHex.take(2048),
        ), platformDeviceId = id)
    }

    fun connectStarted(id: String) {
        write(DiagnosticLog.Level.INFO, "CONNECT", "started id=$id")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.CONNECTION, "connectStarted", platformDeviceId = id)
    }

    fun connectSucceeded(id: String) {
        write(DiagnosticLog.Level.INFO, "CONNECT", "succeeded id=$id")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.CONNECTION, "connectSucceeded", platformDeviceId = id)
    }

    fun connectFailed(id: String, error: Throwable?) {
        write(DiagnosticLog.Level.ERROR, "CONNECT", "failed id=$id error=${describe(error)}")
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.CONNECTION, "connectFailed", nativeDetails(error), id)
    }

    fun servicesStarted(id: String) {
        write(DiagnosticLog.Level.INFO, "SERVICES", "started id=$id service=${CrystalGATT.SERVICE_UUID}")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.GATT, "servicesStarted", details("service" to CrystalGATT.SERVICE_UUID), id)
    }

    fun servicesFinished(id: String, services: List<String>, error: Throwable?) {
        val message = "id=$id services=${services.joinToString(separator = ",")}"
        val fields = nativeDetails(error) + details("services" to services)
        if (error != null) {
            write(DiagnosticLog.Level.ERROR, "SERVICES", "failed $message error=${describe(error)}")
            emit(DiagnosticLevel.ERROR, DiagnosticCategory.GATT, "servicesFailed", fields, id)
        } else {
            write(DiagnosticLog.Level.INFO, "SERVICES", "succeeded $message")
            emit(DiagnosticLevel.INFO, DiagnosticCategory.GATT, "servicesFinished", fields, id)
        }
    }

    fun characteristicsFinished(id: String, characteristics: List<String>, error: Throwable?) {
        val message = "id=$id characteristics=${characteristics.joinToString(separator = ",")}"
        val fields = nativeDetails(error) + details("characteristics" to characteristics)
        if (error != null) {
            write(DiagnosticLog.Level.ERROR, "CHARACTERISTICS", "failed $message error=${describe(error)}")
            emit(DiagnosticLevel.ERROR, DiagnosticCategory.GATT, "characteristicsFailed", fields, id)
        } else {
            write(DiagnosticLog.Level.INFO, "CHARACTERISTICS", "succeeded $message")
            emit(DiagnosticLevel.INFO, DiagnosticCategory.GATT, "characteristicsFinished", fields, id)
        }
    }

    fun validationFailed(id: String, reason: String) {
        write(DiagnosticLog.Level.ERROR, "VALIDATION", "failed id=$id reason=$reason")
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.GATT, "validationFailed", details("reason" to reason), id)
    }

    fun optionalCharacteristicMissing(id: String, characteristic: Characteristic) {
        write(DiagnosticLog.Level.WARNING, "CHARACTERISTICS", "optionalMissing id=$id characteristic=$characteristic uuid=${characteristic.uuid}")
        emit(DiagnosticLevel.WARN, DiagnosticCategory.GATT, "optionalCharacteristicMissing", details(
            "characteristic" to characteristic.name, "uuid" to characteristic.uuid,
        ), id)
    }

    fun disconnectRequested(id: String?) {
        write(DiagnosticLog.Level.INFO, "DISCONNECT", "requested device=${id ?: "none"}")
        emit(DiagnosticLevel.INFO, DiagnosticCategory.RELEASE, "releaseRequested", platformDeviceId = id)
    }

    fun disconnected(id: String, error: Throwable?) {
        if (error != null) {
            write(DiagnosticLog.Level.ERROR, "DISCONNECT", "received id=$id error=${describe(error)}")
            emit(DiagnosticLevel.ERROR, DiagnosticCategory.CONNECTION, "disconnected", nativeDetails(error), id)
        } else {
            write(DiagnosticLog.Level.INFO, "DISCONNECT", "received id=$id error=none")
            emit(DiagnosticLevel.INFO, DiagnosticCategory.CONNECTION, "disconnected", platformDeviceId = id)
        }
    }

    fun gattCallback(operation: String, characteristic: Characteristic, data: ByteArray?, error: Throwable?) {
        val bytes = data?.let { BleDiagnosticFormat.hex(it).take(2048) } ?: "none"
        val message = "operation=$operation characteristic=$characteristic uuid=${characteristic.uuid} bytes=$bytes"
        val fields = nativeDetails(error) + details(
            "characteristic" to characteristic.name, "uuid" to characteristic.uuid, "valueHex" to bytes,
        )
        val category = if (operation == "notify") DiagnosticCategory.NOTIFICATION else DiagnosticCategory.GATT
        if (error != null) {
            write(DiagnosticLog.Level.ERROR, "GATT_CALLBACK", "failed $message error=${describe(error)}")
            emit(DiagnosticLevel.ERROR, category, operation, fields)
        } else {
            write(DiagnosticLog.Level.DEBUG, "GATT_CALLBACK", "received $message")
            emit(DiagnosticLevel.DEBUG, category, operation, fields)
        }
    }

    fun permissionDenied(operation: String) {
        write(DiagnosticLog.Level.ERROR, "PERMISSION", "denied operation=$operation")
        emit(DiagnosticLevel.ERROR, DiagnosticCategory.PERMISSION, "permissionDenied", details("operation" to operation))
    }

    fun staleCallback(message: String) {
        write(DiagnosticLog.Level.DEBUG, "GATT_CALLBACK", "ignored stale $message")
        emit(DiagnosticLevel.DEBUG, DiagnosticCategory.GATT, "staleCallbackIgnored", details("cause" to message))
    }

    private fun nativeDetails(error: Throwable?): JsonObject {
        val code = when (error) {
            is TransportException.ScanFailed -> error.scanErrorCode
            is TransportException.OperationFailed -> error.status
            else -> null
        }
        return details(
            "nativeType" to error?.javaClass?.simpleName,
            "nativeCode" to code,
            "cause" to (error?.cause?.javaClass?.simpleName ?: (if (error == null) null else "none")),
        )
    }

    private fun describe(error: Throwable?): String = error?.let { BleDiagnosticFormat.describeError(it) } ?: "unspecified"

    private fun write(level: DiagnosticLog.Level, category: String, message: String) {
        log?.logSync(level, category, message)
    }

    private fun emit(
        level: DiagnosticLevel,
        category: DiagnosticCategory,
        event: String,
        details: JsonObject = JsonObject(emptyMap()),
        platformDeviceId: String? = null,
    ) {
        val currentSink = sink ?: return
        runCatching {
            currentSink.record(DiagnosticObservation(
                level = level, category = category, event = event, operationId = operationId(),
                connectionGeneration = connectionGeneration(),
                platformDeviceId = platformDeviceId, details = details,
            ))
        }
    }

    private fun details(vararg values: Pair<String, Any?>): JsonObject = JsonObject(values.associate { (key, value) ->
        key to when (value) {
            null -> JsonNull
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is List<*> -> strings(value.map { it.toString() })
            else -> JsonPrimitive(value.toString())
        }
    })

    private fun strings(values: List<String>): JsonArray = JsonArray(values.map { JsonPrimitive(it) })
    private fun String?.json(): JsonElement = this?.let { JsonPrimitive(it) } ?: JsonNull
    private operator fun JsonObject.plus(other: JsonObject): JsonObject {
        val merged = LinkedHashMap<String, JsonElement>()
        merged.putAll(this)
        merged.putAll(other)
        return JsonObject(merged)
    }
}
