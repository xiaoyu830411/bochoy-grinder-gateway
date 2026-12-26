package com.yanglinkui.bochoy.grinder.gateway

import android.content.Context
import com.yanglinkui.bochoy.grinder.core.ble.AndroidGattTransport
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.NoOpDiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.DiscoveredGrinder
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import com.yanglinkui.bochoy.grinder.core.ble.GATTTransport
import com.yanglinkui.bochoy.grinder.core.ble.TransportException
import com.yanglinkui.bochoy.grinder.core.gateway.ConnectionGenerations
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceDiscovery
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceException
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.ErrorCode
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnection
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnector
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Narrow native boundary; test fakes exist only in test source sets. */
internal interface NativeTransport : GATTTransport {
    suspend fun connect(address: String)
    fun scanDevices(): Flow<DiscoveredGrinder>
    fun close()
    fun setDiagnosticOperationId(operationId: String?) = Unit
}

/**
 * Bounds an active caller and interrupts its worker; a native call that ignores interruption may remain stuck.
 * Cancellation suppresses runInterruptible's body, so an already-cancelled finally makes one synchronous
 * best-effort close instead. That fallback cannot forcibly preempt an uncooperative Binder/native call.
 */
internal suspend fun closeNativeTransportBounded(transport: NativeTransport) {
    if (coroutineContext.isActive) {
        runInterruptible(Dispatchers.IO) { transport.close() }
    } else {
        transport.close()
    }
}

private class AndroidNativeTransport(context: Context, diagnostics: DiagnosticSink) : NativeTransport {
    private var operationId: String? = null
    private val delegate = AndroidGattTransport(context, diagnosticSink = diagnostics, operationId = { operationId })
    override val notifications: Flow<GATTNotification> = delegate.notifications
    override suspend fun connect(address: String) = delegate.connect(address)
    override fun scanDevices(): Flow<DiscoveredGrinder> = delegate.scanDevices()
    override suspend fun read(characteristic: Characteristic): ByteArray = delegate.read(characteristic)
    override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) = delegate.writeWithResponse(data, to)
    override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) =
        delegate.setNotify(enabled, forCharacteristic)
    override fun close() = delegate.close()
    override fun setDiagnosticOperationId(operationId: String?) {
        this.operationId = operationId
    }
}

/** The only production device adapter. It always uses Android's native Bluetooth APIs. */
class AndroidPhysicalConnector internal constructor(
    private val generations: ConnectionGenerations,
    private val diagnostics: DiagnosticSink = NoOpDiagnosticSink,
    private val collectionTimeout: Duration = COLLECTION_TIMEOUT,
    private val discoveryTimeout: Duration = DISCOVERY_TIMEOUT,
    private val closeTransport: suspend (NativeTransport) -> Unit = { it.close() },
    private val nativeFactory: () -> NativeTransport,
) : PhysicalConnector, DeviceDiscovery {
    constructor(context: Context, generations: ConnectionGenerations, diagnostics: DiagnosticSink = NoOpDiagnosticSink) : this(
        generations,
        diagnostics,
        closeTransport = ::closeNativeTransportBounded,
        nativeFactory = { AndroidNativeTransport(context, diagnostics) },
    )

    private val ownershipLock = Any()
    private var pendingRelease: NativeTransport? = null

    override suspend fun connect(platformDeviceId: String): PhysicalConnection = connectInternal(platformDeviceId, null)

    override suspend fun connect(platformDeviceId: String, operationId: String): PhysicalConnection =
        connectInternal(platformDeviceId, operationId)

    private suspend fun connectInternal(platformDeviceId: String, operationId: String?): PhysicalConnection {
        releaseFailedSetupBeforeNewConnection()
        val transport = nativeFactory()
        transport.setDiagnosticOperationId(operationId)
        try {
            transport.connect(platformDeviceId)
        } catch (error: Throwable) {
            try {
                transport.close()
            } catch (closeError: Throwable) {
                synchronized(ownershipLock) { pendingRelease = transport }
                throw releaseUnconfirmed(closeError)
            }
            throw error
        }
        return AndroidPhysicalConnection(transport, generations.begin())
    }

    private fun releaseFailedSetupBeforeNewConnection() {
        val pending = synchronized(ownershipLock) { pendingRelease } ?: return
        try {
            pending.close()
        } catch (error: Throwable) {
            throw releaseUnconfirmed(error)
        }
        synchronized(ownershipLock) {
            if (pendingRelease === pending) pendingRelease = null
        }
    }

    private fun releaseUnconfirmed(cause: Throwable) = DeviceException(
        ErrorCode.RELEASE_UNCONFIRMED,
        "Native GATT setup cleanup remains unconfirmed; no new connection is allowed",
        true,
        cause,
    )

    override suspend fun discover(): List<DiscoveryCandidate> = discoverInternal(null)

    override suspend fun discover(operationId: String): List<DiscoveryCandidate> = discoverInternal(operationId)

    private suspend fun discoverInternal(operationId: String?): List<DiscoveryCandidate> {
        val transport = nativeFactory()
        transport.setDiagnosticOperationId(operationId)
        val candidates = LinkedHashMap<String, DiscoveryCandidate>()
        try {
            withTimeout(discoveryTimeout) {
                try {
                    // Only this inner collection deadline is normal. It reserves time for mandatory close.
                    withTimeoutOrNull(collectionTimeout) {
                        transport.scanDevices().collect { grinder ->
                            candidates[grinder.transportAddress] = DiscoveryCandidate(
                                candidateId = UUID.nameUUIDFromBytes(grinder.transportAddress.toByteArray(Charsets.UTF_8)).toString(),
                                displayName = grinder.name,
                                platformDeviceId = grinder.transportAddress,
                            )
                        }
                    }
                } finally {
                    closeTransport(transport)
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            // Any overall-deadline timeout, including one during close, is abnormal.
            throw DeviceException(
                ErrorCode.BLUETOOTH_UNAVAILABLE,
                "Bluetooth permission or adapter unavailable; grant Nearby devices or Location permission and enable Bluetooth",
                true,
                timeout,
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            throw DeviceException(
                ErrorCode.BLUETOOTH_UNAVAILABLE,
                "Bluetooth permission or adapter unavailable; grant Nearby devices or Location permission and enable Bluetooth",
                true,
                error,
            )
        }
        runCatching {
            diagnostics.record(DiagnosticObservation(
                level = DiagnosticLevel.INFO,
                category = DiagnosticCategory.SCAN,
                event = "scanSnapshotCompleted",
                operationId = operationId,
                details = buildJsonObject { put("candidateCount", candidates.size) },
            ))
        }
        return candidates.values.toList()
    }

    private class AndroidPhysicalConnection(
        private val transport: NativeTransport,
        override val generation: Long,
    ) : PhysicalConnection {
        override val notifications: Flow<GATTNotification> = transport.notifications

        override suspend fun read(characteristic: Characteristic): ByteArray = transport.read(characteristic)

        override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) {
            try {
                transport.writeWithResponse(data, to)
            } catch (_: TransportException.Timeout) {
                throw TransportException.WriteResultUnknown
            } catch (_: TransportException.Disconnected) {
                // A response lost with the link is unknown; core recovery is read-only.
                throw TransportException.WriteResultUnknown
            }
        }

        override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) =
            transport.setNotify(enabled, forCharacteristic)

        override suspend fun release() {
            transport.close()
        }
    }

    private companion object {
        val DISCOVERY_TIMEOUT = 30.seconds
        val COLLECTION_TIMEOUT = 29.seconds
    }
}
