package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.CrystalCodec
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.NoOpDiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import com.yanglinkui.bochoy.grinder.core.ble.GATTTransport
import com.yanglinkui.bochoy.grinder.core.ble.TransportException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

interface PhysicalConnection : GATTTransport {
    val generation: Long
    suspend fun release()
}

interface PhysicalConnector {
    suspend fun connect(platformDeviceId: String): PhysicalConnection
    suspend fun connect(platformDeviceId: String, operationId: String): PhysicalConnection = connect(platformDeviceId)
}

class ConnectionGenerations {
    private val generation = AtomicLong(0)
    fun begin(): Long = generation.incrementAndGet()
    fun replace(): Long = generation.incrementAndGet()
    fun current(): Long = generation.get()
    fun requireCurrent(expected: Long) {
        if (generation.get() != expected) throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Connection generation changed during read", true)
    }
}

@Serializable
enum class ObservationBasis {
    @SerialName("liveNotification") LIVE_NOTIFICATION,
    @SerialName("activeRead") ACTIVE_READ,
    @SerialName("lastKnown") LAST_KNOWN,
    @SerialName("none") NONE,
}

@Serializable
enum class DeviceState { @SerialName("idle") IDLE, @SerialName("active") ACTIVE, @SerialName("unknown") UNKNOWN }

@Serializable
enum class ActivityOrigin {
    @SerialName("none") NONE,
    @SerialName("parameterAdjustment") PARAMETER_ADJUSTMENT,
    @SerialName("smartStart") SMART_START,
    @SerialName("unknownOrigin") UNKNOWN_ORIGIN,
}

@Serializable
data class Observation(
    val basis: ObservationBasis = ObservationBasis.NONE,
    val observedAt: String? = null,
    val connectionGeneration: Long? = null,
    val deviceState: DeviceState = DeviceState.UNKNOWN,
    val activityOrigin: ActivityOrigin = ActivityOrigin.NONE,
    val currentGrindSetting: Int? = null,
    val motorSetting: Int? = null,
    val feedSetting: Int? = null,
)

data class DeviceResult(
    val observation: Observation,
    val ready: ReadyRevision? = null,
    val outcome: String,
    val details: JsonObject = JsonObject(emptyMap()),
)

class DeviceException(
    val code: ErrorCode,
    message: String,
    val retryable: Boolean,
    cause: Throwable? = null,
) : Exception(message, cause)

internal data class DeviceSnapshot(val systemRaw: Int, val servo: Int, val motor: Int, val feed: Int, val generation: Long) {
    fun matches(target: Parameters): Boolean =
        kotlin.math.abs(servo - target.targetGrindSetting) <= 1 && motor == target.motorSetting && feed == target.feedSetting

    fun observation(origin: ActivityOrigin, basis: ObservationBasis): Observation = Observation(
        basis = basis,
        observedAt = Instant.now().toString(),
        connectionGeneration = generation,
        deviceState = when (systemRaw) { 0 -> DeviceState.IDLE; 1 -> DeviceState.ACTIVE; else -> DeviceState.UNKNOWN },
        activityOrigin = origin,
        currentGrindSetting = servo,
        motorSetting = motor,
        feedSetting = feed,
    )
}

class DeviceCore(
    private val connector: PhysicalConnector,
    private val store: GatewayStore,
    private val generations: ConnectionGenerations,
    private val notificationGapMillis: Long = 5_000,
    private val diagnostics: DiagnosticSink = NoOpDiagnosticSink,
) {
    private val mutableObservation = MutableStateFlow(Observation())
    val observation: StateFlow<Observation> = mutableObservation
    private val mutablePhysicalConnection = MutableStateFlow(PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, 0))
    val physicalConnection: StateFlow<PhysicalConnectionInfo> = mutablePhysicalConnection
    private val leaseMutex = Mutex()
    private var activeLease: Lease? = null

    private class Lease(val connection: PhysicalConnection, var users: Int)

    suspend fun loadParameters(target: Parameters, operationId: String? = null): DeviceResult {
        if (!target.isValid()) throw DeviceException(ErrorCode.INVALID_REQUEST, "Invalid complete parameters", false)
        val connection = connectBound(operationId)
        var succeeded = false
        return try {
            coroutineScope {
                connection.setNotify(true, Characteristic.SYSTEM_STATE)
                val events = Channel<GATTNotification>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { connection.notifications.collect { events.trySend(it) } }
                try {
                    var snapshot = readSnapshot(connection, ErrorCode.NOT_WRITTEN)
                    if (snapshot.systemRaw != 0) throw DeviceException(ErrorCode.DEVICE_BUSY, "Parameter writes require fresh Known Idle", true)
                    mutableObservation.value = snapshot.observation(ActivityOrigin.NONE, ObservationBasis.ACTIVE_READ)
                    var outcome = "alreadyInPlace"
                    if (!snapshot.matches(target)) {
                        val writes = listOf(
                            Triple(Characteristic.TARGET_ANGLE, target.targetGrindSetting, "TARGET_ANGLE"),
                            Triple(Characteristic.BOOT_SIGN, 5, "BOOT5"),
                            Triple(Characteristic.MOTOR_RPM, target.motorSetting, "MT_RPM"),
                            Triple(Characteristic.FEED_RPM, target.feedSetting, "XD_RPM"),
                        )
                        for ((characteristic, value, step) in writes) {
                            try {
                                write(connection, characteristic, value, operationId, step)
                            } catch (_: TransportException.WriteResultUnknown) {
                                store.transaction { it.copy(ready = null) }
                                var recovered = readSnapshot(connection, ErrorCode.PUSH_UNCONFIRMED)
                                if (recovered.systemRaw == 1) {
                                    mutableObservation.value = recovered.observation(ActivityOrigin.PARAMETER_ADJUSTMENT, ObservationBasis.ACTIVE_READ)
                                    awaitAdjustmentIdle(connection, events)
                                    recovered = readSnapshot(connection, ErrorCode.PUSH_UNCONFIRMED)
                                }
                                if (recovered.systemRaw != 0) {
                                    throw DeviceException(ErrorCode.PUSH_UNCONFIRMED, "Unknown write did not reach a verified idle state", true)
                                }
                                throwIfStopRequested(operationId)
                                if (!recovered.matches(target)) {
                                    throw DeviceException(ErrorCode.PUSH_NOT_IN_PLACE, "Unknown write recovery found different parameters; nothing was replayed", true)
                                }
                                val observation = recovered.observation(ActivityOrigin.NONE, ObservationBasis.ACTIVE_READ)
                                val ready = ReadyRevision(UUID.randomUUID().toString(), target, Instant.now().toString())
                                store.transaction { it.copy(ready = ready) }
                                mutableObservation.value = observation
                                succeeded = true
                                return@coroutineScope DeviceResult(observation, ready, "adjusted")
                            }
                        }
                        outcome = "adjusted"
                        awaitAdjustmentIdle(connection, events)
                        var verified: DeviceSnapshot? = null
                        var mismatchAttempts = 0
                        var transportFailures = 0
                        while (verified == null) {
                            throwIfStopRequested(operationId)
                            val candidate = try {
                                readSnapshot(connection, ErrorCode.PUSH_UNCONFIRMED)
                            } catch (error: DeviceException) {
                                if (error.code == ErrorCode.RESULT_UNCONFIRMED) throw error
                                transportFailures++
                                if (transportFailures >= 3) {
                                    throw DeviceException(ErrorCode.PUSH_UNCONFIRMED, "Three complete verification checks failed", true, error)
                                }
                                null
                            }
                            if (candidate != null) {
                                if (candidate.systemRaw == 0 && candidate.matches(target)) {
                                    verified = candidate
                                } else {
                                    mismatchAttempts++
                                    if (mismatchAttempts >= 11) {
                                        throw DeviceException(ErrorCode.PUSH_NOT_IN_PLACE, "Final parameters do not match after 11 checks", true)
                                    }
                                    delay(300)
                                }
                            }
                        }
                        snapshot = verified
                        mutableObservation.value = snapshot.observation(ActivityOrigin.NONE, ObservationBasis.ACTIVE_READ)
                    }
                    val ready = ReadyRevision(UUID.randomUUID().toString(), target, Instant.now().toString())
                    store.transaction { it.copy(ready = ready) }
                    succeeded = true
                    DeviceResult(snapshot.observation(ActivityOrigin.NONE, ObservationBasis.ACTIVE_READ), ready, outcome)
                } finally {
                    collector.cancel()
                    events.close()
                }
            }
        } finally {
            release(connection, succeeded, operationId)
        }
    }

    suspend fun recover(stored: StoredOperation): DeviceResult {
        if (!stored.writeIntentRegistered) throw DeviceException(ErrorCode.NOT_EXECUTED_REQUIRES_RETRY, "No write intent to recover", true)
        return when (stored.operation.kind) {
            OperationKind.STOP -> {
                var last: DeviceResult? = null
                repeat(3) {
                    try {
                        val result = recheck(operationId = stored.operation.operationId)
                        last = result
                        if (result.observation.deviceState == DeviceState.IDLE) return result.copy(outcome = "succeeded")
                    } catch (_: DeviceException) {
                        // A bounded fresh read is the only recovery action.
                    }
                }
                throw DeviceException(ErrorCode.STOP_UNCONFIRMED, "BOOT4 result remains unconfirmed after restart", true)
            }
            OperationKind.LOAD_PARAMETERS -> {
                val result = recheck(stored.request?.parameters, stored.operation.operationId)
                if (stored.stopRequested) {
                    store.transaction { it.copy(ready = null) }
                    throw DeviceException(ErrorCode.CANCELLED_BY_STOP, "Cancelled by Stop", false)
                }
                if (result.ready != null) result.copy(outcome = "recovered")
                else throw DeviceException(ErrorCode.WRITE_UNKNOWN, "Parameter writes remain unconfirmed after restart", true)
            }
            OperationKind.SMART_START -> recoverSmartStart(stored)
            else -> throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Recovery requires an explicit read-only retry", true)
        }
    }

    private suspend fun recoverSmartStart(stored: StoredOperation): DeviceResult {
        val connection = connectBound(stored.operation.operationId)
        var succeeded = false
        return try {
            coroutineScope {
                connection.setNotify(true, Characteristic.SYSTEM_STATE)
                val events = Channel<GATTNotification>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { connection.notifications.collect { events.trySend(it) } }
                try {
                    var raw: Int? = null
                    repeat(3) {
                        if (raw != null) return@repeat
                        try {
                            raw = readSystemState(connection, ErrorCode.RESULT_UNCONFIRMED).takeIf { it == 0 || it == 1 }
                        } catch (_: DeviceException) {
                            generations.requireCurrent(connection.generation)
                        }
                    }
                    when (raw) {
                        0 -> {
                            if (!stored.confirmedGrinding) {
                                store.transaction { it.copy(ready = null) }
                                throw DeviceException(ErrorCode.START_UNCONFIRMED, "BOOT3 result is unknown and fresh state is idle", true)
                            }
                            val observation = Observation(ObservationBasis.ACTIVE_READ, Instant.now().toString(), connection.generation, DeviceState.IDLE, ActivityOrigin.SMART_START)
                            mutableObservation.value = observation
                            succeeded = true
                            return@coroutineScope DeviceResult(observation, store.read().ready, "succeeded")
                        }
                        1 -> {
                            markConfirmedGrinding(stored.operation.operationId)
                            mutableObservation.value = Observation(ObservationBasis.ACTIVE_READ, Instant.now().toString(), connection.generation, DeviceState.ACTIVE, ActivityOrigin.SMART_START)
                        }
                        else -> throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "BOOT3 result could not be recovered by bounded reads", true)
                    }
                    var finalObservation: Observation? = null
                    while (finalObservation == null) {
                        val event = events.receiveCatching().getOrNull()
                            ?: throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Recovered grind notifications ended", true)
                        if (event.characteristic != Characteristic.SYSTEM_STATE) continue
                        generations.requireCurrent(connection.generation)
                        when (CrystalCodec.decode(event.data)) {
                            1 -> Unit
                            0 -> finalObservation = Observation(ObservationBasis.LIVE_NOTIFICATION, Instant.now().toString(), connection.generation, DeviceState.IDLE, ActivityOrigin.SMART_START)
                            else -> throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Unknown recovered grind notification", true)
                        }
                    }
                    mutableObservation.value = finalObservation!!
                    succeeded = true
                    DeviceResult(finalObservation!!, store.read().ready, "succeeded")
                } finally {
                    collector.cancel()
                    events.close()
                }
            }
        } finally {
            release(connection, succeeded, stored.operation.operationId)
        }
    }

    suspend fun recheck(expected: Parameters? = null, operationId: String? = null): DeviceResult {
        if (expected != null && !expected.isValid()) throw DeviceException(ErrorCode.INVALID_REQUEST, "Invalid expected parameters", false)
        val connection = connectBound(operationId)
        var succeeded = false
        return try {
            val snapshot = readSnapshot(connection, ErrorCode.RESULT_UNCONFIRMED)
            val origin = if (snapshot.systemRaw == 1) ActivityOrigin.UNKNOWN_ORIGIN else ActivityOrigin.NONE
            val observation = snapshot.observation(origin, ObservationBasis.ACTIVE_READ)
            mutableObservation.value = observation
            val ready = if (snapshot.systemRaw == 0 && expected != null && snapshot.matches(expected)) {
                ReadyRevision(UUID.randomUUID().toString(), expected, Instant.now().toString())
            } else store.read().ready?.takeIf { snapshot.systemRaw == 0 && snapshot.matches(it.parameters) }
            store.transaction { it.copy(ready = ready) }
            succeeded = true
            DeviceResult(observation, ready, if (snapshot.systemRaw == 0) "idle" else "observed")
        } finally {
            release(connection, succeeded, operationId)
        }
    }

    suspend fun stop(operationId: String? = null, onLeaseAcquired: suspend () -> Unit = {}): DeviceResult {
        val connection = connectBound(operationId)
        onLeaseAcquired()
        var succeeded = false
        return try {
            coroutineScope {
                connection.setNotify(true, Characteristic.SYSTEM_STATE)
                val events = Channel<GATTNotification>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { connection.notifications.collect { events.trySend(it) } }
                try {
                    when (readSystemState(connection, ErrorCode.NOT_WRITTEN)) {
                        0 -> {
                            val observation = Observation(ObservationBasis.ACTIVE_READ, Instant.now().toString(), connection.generation, DeviceState.IDLE)
                            mutableObservation.value = observation
                            succeeded = true
                            DeviceResult(observation, outcome = "alreadyIdle")
                        }
                        1 -> {
                            try {
                                write(connection, Characteristic.BOOT_SIGN, 4, operationId, "BOOT4")
                            } catch (error: Throwable) {
                                if (error is CancellationException) throw error
                                if (error is DeviceException && error.code == ErrorCode.RESULT_UNCONFIRMED) throw error
                                var recovered = false
                                repeat(3) {
                                    if (recovered) return@repeat
                                    try {
                                        when (readSystemState(connection, ErrorCode.STOP_UNCONFIRMED)) {
                                            0 -> {
                                                val observation = Observation(ObservationBasis.ACTIVE_READ, Instant.now().toString(), connection.generation, DeviceState.IDLE)
                                                mutableObservation.value = observation
                                                succeeded = true
                                                return@coroutineScope DeviceResult(observation, outcome = "succeeded")
                                            }
                                            else -> Unit
                                        }
                                    } catch (readError: DeviceException) {
                                        generations.requireCurrent(connection.generation)
                                    }
                                }
                                throw DeviceException(ErrorCode.STOP_UNCONFIRMED, "BOOT4 result could not be confirmed by read-only recovery", true, error)
                            }
                            var recoveryFailures = 0
                            while (true) {
                                val event = withTimeoutOrNull(notificationGapMillis) { events.receiveCatching().getOrNull() }
                                if (event == null) {
                                    try {
                                        if (readSystemState(connection, ErrorCode.STOP_UNCONFIRMED) == 0) {
                                            val observation = Observation(ObservationBasis.ACTIVE_READ, Instant.now().toString(), connection.generation, DeviceState.IDLE)
                                            mutableObservation.value = observation
                                            succeeded = true
                                            return@coroutineScope DeviceResult(observation, outcome = "succeeded")
                                        }
                                        recoveryFailures++
                                    } catch (readError: DeviceException) {
                                        generations.requireCurrent(connection.generation)
                                        recoveryFailures++
                                    }
                                    if (recoveryFailures >= 3) throw DeviceException(ErrorCode.STOP_UNCONFIRMED, "Stop remains unconfirmed after bounded read recovery", true)
                                    continue
                                }
                                if (event.characteristic != Characteristic.SYSTEM_STATE) continue
                                generations.requireCurrent(connection.generation)
                                when (CrystalCodec.decode(event.data)) {
                                    0 -> {
                                        val observation = Observation(ObservationBasis.LIVE_NOTIFICATION, Instant.now().toString(), connection.generation, DeviceState.IDLE)
                                        mutableObservation.value = observation
                                        succeeded = true
                                        return@coroutineScope DeviceResult(observation, outcome = "succeeded")
                                    }
                                    1 -> Unit
                                    else -> throw DeviceException(ErrorCode.STOP_UNCONFIRMED, "Unknown stop notification", true)
                                }
                            }
                            @Suppress("UNREACHABLE_CODE")
                            DeviceResult(Observation(), outcome = "succeeded")
                        }
                        else -> throw DeviceException(ErrorCode.NOT_WRITTEN, "BOOT4 requires fresh SYS_STATE=1", true)
                    }
                } finally {
                    collector.cancel()
                    events.close()
                }
            }
        } finally {
            release(connection, succeeded, operationId)
        }
    }

    suspend fun smartStart(parametersRevision: String, operationId: String? = null): DeviceResult {
        val ready = store.read().ready
            ?: throw DeviceException(ErrorCode.PARAMETERS_NOT_READY, "No verified parameter revision", true)
        if (ready.parametersRevision != parametersRevision) {
            throw DeviceException(ErrorCode.STALE_PARAMETERS, "Parameter revision is stale", true)
        }
        val connection = connectBound(operationId)
        var succeeded = false
        return try {
            coroutineScope {
                connection.setNotify(true, Characteristic.SYSTEM_STATE)
                val events = Channel<GATTNotification>(Channel.UNLIMITED)
                val collector = launch(start = CoroutineStart.UNDISPATCHED) { connection.notifications.collect { events.trySend(it) } }
                try {
                    val snapshot = readSnapshot(connection, ErrorCode.NOT_WRITTEN)
                    if (snapshot.systemRaw != 0) throw DeviceException(ErrorCode.DEVICE_BUSY, "Smart Start requires fresh Known Idle", true)
                    if (!snapshot.matches(ready.parameters)) throw DeviceException(ErrorCode.STALE_PARAMETERS, "Device parameters changed", true)
                    mutableObservation.value = snapshot.observation(ActivityOrigin.NONE, ObservationBasis.ACTIVE_READ)
                    var confirmed = false
                    try {
                        write(connection, Characteristic.BOOT_SIGN, 3, operationId, "BOOT3")
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        if (error is DeviceException && error.code == ErrorCode.RESULT_UNCONFIRMED) throw error
                        store.transaction { it.copy(ready = null) }
                        var recoveredState: Int? = null
                        repeat(3) {
                            if (recoveredState != null) return@repeat
                            try {
                                val raw = readSystemState(connection, ErrorCode.RESULT_UNCONFIRMED)
                                if (raw == 0) throw DeviceException(ErrorCode.START_UNCONFIRMED, "BOOT3 result is unknown and fresh state is idle", true)
                                if (raw == 1) recoveredState = raw
                            } catch (readError: DeviceException) {
                                if (readError.code == ErrorCode.START_UNCONFIRMED) throw readError
                                generations.requireCurrent(connection.generation)
                            }
                        }
                        if (recoveredState != 1) throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "BOOT3 result could not be confirmed", true)
                        confirmed = true
                        mutableObservation.value = snapshot.observation(ActivityOrigin.SMART_START, ObservationBasis.ACTIVE_READ).copy(deviceState = DeviceState.ACTIVE)
                    }
                    var finalObservation: Observation? = null
                    var failedStartChecks = 0
                    while (finalObservation == null) {
                        val event = if (confirmed) {
                            events.receiveCatching().getOrNull()
                                ?: throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Grind notifications ended", true)
                        } else {
                            val notification = withTimeoutOrNull(notificationGapMillis) { events.receiveCatching().getOrNull() }
                            if (notification == null) {
                                try {
                                    when (readSystemState(connection, ErrorCode.RESULT_UNCONFIRMED)) {
                                        1 -> {
                                            confirmed = true
                                            markConfirmedGrinding(operationId)
                                            mutableObservation.value = snapshot.observation(ActivityOrigin.SMART_START, ObservationBasis.ACTIVE_READ).copy(deviceState = DeviceState.ACTIVE)
                                        }
                                        0 -> {
                                            store.transaction { it.copy(ready = null) }
                                            throw DeviceException(ErrorCode.START_UNCONFIRMED, "BOOT3 succeeded but fresh confirmation is idle", true)
                                        }
                                        else -> throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Unknown start confirmation state", true)
                                    }
                                } catch (error: DeviceException) {
                                    if (error.code == ErrorCode.START_UNCONFIRMED) throw error
                                    failedStartChecks++
                                    if (failedStartChecks >= 3) throw error
                                }
                                continue
                            }
                            notification
                        }
                        if (event.characteristic != Characteristic.SYSTEM_STATE) continue
                        generations.requireCurrent(connection.generation)
                        val raw = CrystalCodec.decode(event.data)
                            ?: throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Malformed grind notification", true)
                        when (raw) {
                            1 -> {
                                confirmed = true
                                markConfirmedGrinding(operationId)
                                mutableObservation.value = snapshot.observation(ActivityOrigin.SMART_START, ObservationBasis.LIVE_NOTIFICATION).copy(deviceState = DeviceState.ACTIVE)
                            }
                            0 -> if (confirmed) {
                                finalObservation = snapshot.observation(ActivityOrigin.SMART_START, ObservationBasis.LIVE_NOTIFICATION).copy(deviceState = DeviceState.IDLE)
                                mutableObservation.value = finalObservation!!
                            }
                            else -> throw DeviceException(ErrorCode.RESULT_UNCONFIRMED, "Unknown grind state", true)
                        }
                    }
                    succeeded = true
                    DeviceResult(finalObservation!!, ready, "succeeded")
                } finally {
                    collector.cancel()
                    events.close()
                }
            }
        } finally {
            release(connection, succeeded, operationId)
        }
    }

    private fun markConfirmedGrinding(operationId: String?) {
        if (operationId == null) return
        store.transaction { state ->
            state.copy(operations = state.operations.map { stored ->
                if (stored.operation.operationId == operationId && stored.operation.state == OperationState.RUNNING) stored.copy(
                    confirmedGrinding = true,
                    operation = stored.operation.copy(phase = OperationPhase.GRINDING),
                ) else stored
            })
        }
    }

    private fun throwIfStopRequested(operationId: String?) {
        if (operationId == null) return
        val requested = store.read().operations.firstOrNull {
            it.operation.operationId == operationId
        }?.stopRequested == true
        if (requested) {
            store.transaction { it.copy(ready = null) }
            throw DeviceException(ErrorCode.CANCELLED_BY_STOP, "Cancelled by Stop", false)
        }
    }

    private suspend fun write(
        connection: PhysicalConnection,
        characteristic: Characteristic,
        value: Int,
        operationId: String? = null,
        step: String = characteristic.name,
    ) {
        if (!com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.validate(value, characteristic)) {
            throw DeviceException(ErrorCode.INVALID_REQUEST, "Invalid device value", false)
        }
        throwIfStopRequested(operationId)
        generations.requireCurrent(connection.generation)
        if (operationId != null) {
            store.transaction { state ->
                state.copy(operations = state.operations.map { stored ->
                    if (stored.operation.operationId == operationId) stored.copy(writeIntentRegistered = true, writeStep = step) else stored
                })
            }
        }
        connection.writeWithResponse(CrystalCodec.encode(value), characteristic)
        generations.requireCurrent(connection.generation)
        throwIfStopRequested(operationId)
    }

    private suspend fun awaitAdjustmentIdle(connection: PhysicalConnection, events: Channel<GATTNotification>) {
        while (true) {
            val event = withTimeoutOrNull(notificationGapMillis) { events.receiveCatching().getOrNull() } ?: return
            if (event.characteristic != Characteristic.SYSTEM_STATE) continue
            generations.requireCurrent(connection.generation)
            val raw = CrystalCodec.decode(event.data)
                ?: throw DeviceException(ErrorCode.PUSH_UNCONFIRMED, "Malformed adjustment notification", true)
            when (raw) {
                1 -> mutableObservation.value = mutableObservation.value.copy(
                    basis = ObservationBasis.LIVE_NOTIFICATION, deviceState = DeviceState.ACTIVE,
                    activityOrigin = ActivityOrigin.PARAMETER_ADJUSTMENT, observedAt = Instant.now().toString(),
                    connectionGeneration = connection.generation,
                )
                0 -> {
                    mutableObservation.value = mutableObservation.value.copy(
                        basis = ObservationBasis.LIVE_NOTIFICATION, deviceState = DeviceState.IDLE,
                        activityOrigin = ActivityOrigin.PARAMETER_ADJUSTMENT, observedAt = Instant.now().toString(),
                        connectionGeneration = connection.generation,
                    )
                    return
                }
                else -> throw DeviceException(ErrorCode.PUSH_UNCONFIRMED, "Unknown adjustment state", true)
            }
        }
    }

    private suspend fun connectBound(operationId: String? = null): PhysicalConnection {
        val deviceId = store.read().binding.takeIf { it.state == BindingState.BOUND }?.platformDeviceId
            ?: throw DeviceException(ErrorCode.NOT_BOUND, "No grinder is bound", true)
        return leaseMutex.withLock {
            activeLease?.let { lease ->
                if (lease.users == 0) {
                    if (mutablePhysicalConnection.value.state != PhysicalConnectionState.RELEASE_UNCONFIRMED) {
                        throw DeviceException(ErrorCode.DEVICE_BUSY, "Physical connection release is still in progress", true)
                    }
                    try {
                        lease.connection.release()
                        activeLease = null
                        mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, lease.connection.generation)
                    } catch (error: Throwable) {
                        mutableObservation.value = Observation()
                        mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.RELEASE_UNCONFIRMED, lease.connection.generation)
                        throw DeviceException(ErrorCode.RELEASE_UNCONFIRMED, "Previous physical connection release remains unconfirmed", true, error)
                    }
                } else {
                    generations.requireCurrent(lease.connection.generation)
                    lease.users++
                    recordDiagnostic("connectionReady", DiagnosticCategory.CONNECTION, operationId, lease.connection.generation, deviceId)
                    return@withLock lease.connection
                }
            }
            mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.CONNECTING, generations.current())
            try {
                val connected = if (operationId == null) connector.connect(deviceId) else connector.connect(deviceId, operationId)
                connected.also { connection ->
                    activeLease = Lease(connection, 1)
                    mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.CONNECTED, connection.generation)
                    recordDiagnostic("connectionReady", DiagnosticCategory.CONNECTION, operationId, connection.generation, deviceId)
                }
            } catch (error: CancellationException) {
                mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, generations.current())
                throw error
            } catch (error: Throwable) {
                mutableObservation.value = Observation()
                if (error is DeviceException && error.code == ErrorCode.RELEASE_UNCONFIRMED) {
                    mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.RELEASE_UNCONFIRMED, generations.current())
                    throw error
                }
                mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, generations.current())
                throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "Cannot connect to bound grinder", true, error)
            }
        }
    }

    private suspend fun release(connection: PhysicalConnection, succeeded: Boolean, operationId: String? = null) = withContext(NonCancellable) {
        val finalUser = leaseMutex.withLock {
            val lease = activeLease
            if (lease == null || lease.connection !== connection) false
            else {
                lease.users--
                if (lease.users == 0) {
                    true
                } else false
            }
        }
        if (!finalUser) return@withContext
        if (mutablePhysicalConnection.value.generation == connection.generation) {
            mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTING, connection.generation)
        }
        try {
            connection.release()
            leaseMutex.withLock {
                if (activeLease?.connection === connection && activeLease?.users == 0) activeLease = null
            }
            if (mutablePhysicalConnection.value.generation == connection.generation) {
                mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, connection.generation)
            }
            if (mutableObservation.value.connectionGeneration == null || mutableObservation.value.connectionGeneration == connection.generation) {
                mutableObservation.value = if (succeeded) mutableObservation.value.copy(basis = ObservationBasis.LAST_KNOWN) else Observation()
            }
            recordDiagnostic("releaseCompleted", DiagnosticCategory.RELEASE, operationId, connection.generation)
        } catch (error: Throwable) {
            if (mutablePhysicalConnection.value.generation == connection.generation) {
                mutablePhysicalConnection.value = PhysicalConnectionInfo(PhysicalConnectionState.RELEASE_UNCONFIRMED, connection.generation)
            }
            if (mutableObservation.value.connectionGeneration == null || mutableObservation.value.connectionGeneration == connection.generation) {
                mutableObservation.value = Observation()
            }
            throw DeviceException(ErrorCode.RELEASE_UNCONFIRMED, "Physical connection release is unconfirmed", true, error)
        }
    }

    private fun recordDiagnostic(
        event: String,
        category: DiagnosticCategory,
        operationId: String?,
        generation: Long,
        platformDeviceId: String? = null,
    ) {
        runCatching {
            diagnostics.record(DiagnosticObservation(
                level = DiagnosticLevel.INFO,
                category = category,
                event = event,
                operationId = operationId,
                connectionGeneration = generation,
                platformDeviceId = platformDeviceId,
            ))
        }
    }

    private suspend fun readSystemState(connection: PhysicalConnection, failureCode: ErrorCode): Int {
        generations.requireCurrent(connection.generation)
        val bytes = try {
            connection.read(Characteristic.SYSTEM_STATE)
        } catch (error: Throwable) {
            throw DeviceException(failureCode, "SYS_STATE transport read failed", true, error)
        }
        generations.requireCurrent(connection.generation)
        return CrystalCodec.decode(bytes) ?: throw DeviceException(failureCode, "Malformed SYS_STATE", true)
    }

    private suspend fun readSnapshot(connection: PhysicalConnection, failureCode: ErrorCode): DeviceSnapshot {
        suspend fun read(characteristic: Characteristic): Int {
            generations.requireCurrent(connection.generation)
            val bytes = try {
                connection.read(characteristic)
            } catch (error: DeviceException) {
                throw error
            } catch (error: Throwable) {
                throw DeviceException(failureCode, "Transport read failed for ${characteristic.name}", true, error)
            }
            generations.requireCurrent(connection.generation)
            return CrystalCodec.decode(bytes) ?: throw DeviceException(failureCode, "Malformed value for ${characteristic.name}", true)
        }
        return DeviceSnapshot(
            read(Characteristic.SYSTEM_STATE), read(Characteristic.SERVO_ANGLE),
            read(Characteristic.MOTOR_RPM), read(Characteristic.FEED_RPM), connection.generation,
        )
    }
}
