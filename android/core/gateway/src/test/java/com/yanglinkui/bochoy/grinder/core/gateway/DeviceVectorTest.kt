package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.FakeGattTransport
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import com.yanglinkui.bochoy.grinder.core.ble.GATTTransport
import com.yanglinkui.bochoy.grinder.core.ble.TransportException
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceVectorTest {
    private val json = Json

    private fun vector(name: String) = json.parseToJsonElement(
        File(System.getProperty("contractRoot"), "vectors/device/$name.json").readText(),
    ).jsonObject

    private fun characteristic(name: String): Characteristic = when (name) {
        "SYS_STATE" -> Characteristic.SYSTEM_STATE
        "SERVO_ANGLE" -> Characteristic.SERVO_ANGLE
        "MT_RPM" -> Characteristic.MOTOR_RPM
        "XD_RPM" -> Characteristic.FEED_RPM
        "TF_ANGLE" -> Characteristic.TARGET_ANGLE
        "BOOT3", "BOOT4", "BOOT5" -> Characteristic.BOOT_SIGN
        else -> error("Unknown characteristic $name")
    }

    private fun parameters(obj: kotlinx.serialization.json.JsonObject) = Parameters(
        obj.getValue("targetGrindSetting").jsonPrimitive.int,
        obj.getValue("motorSetting").jsonPrimitive.int,
        obj.getValue("feedSetting").jsonPrimitive.int,
    )

    private class FakeConnection(
        private val delegate: FakeGattTransport,
        override val generation: Long,
    ) : PhysicalConnection {
        var releases = 0
        var releaseFailure: Throwable? = null
        override val notifications: Flow<GATTNotification> get() = delegate.notifications
        override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) = delegate.writeWithResponse(data, to)
        override suspend fun read(characteristic: Characteristic): ByteArray = delegate.read(characteristic)
        override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) = delegate.setNotify(enabled, forCharacteristic)
        override suspend fun release() {
            currentCoroutineContext().ensureActive()
            releases++
            releaseFailure?.let { throw it }
            delegate.disconnect()
        }
    }

    private class FakeConnector(
        private val fake: FakeGattTransport,
        private val generations: ConnectionGenerations,
    ) : PhysicalConnector {
        var connections = 0
        var lastConnection: FakeConnection? = null
        var failure: Throwable? = null
        override suspend fun connect(platformDeviceId: String): PhysicalConnection {
            failure?.let { throw it }
            connections++
            return FakeConnection(fake, generations.begin()).also { lastConnection = it }
        }
    }

    private data class Fixture(
        val core: DeviceCore,
        val fake: FakeGattTransport,
        val connector: FakeConnector,
        val generations: ConnectionGenerations,
        val store: InMemoryGatewayStore,
    )

    private fun fixture(): Fixture {
        val fake = FakeGattTransport()
        val generations = ConnectionGenerations()
        val connector = FakeConnector(fake, generations)
        val store = InMemoryGatewayStore(PersistedGateway(binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB")))
        return Fixture(DeviceCore(connector, store, generations), fake, connector, generations, store)
    }

    @Test
    fun `shared stop notification gap uses bounded fresh read recovery`() = runTest {
        val vector = vector("stop-notification-read-fallback")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, given.getValue("freshState").jsonPrimitive.int)
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 4) {
                fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, given.getValue("recoveryReads").jsonArray.single().jsonPrimitive.int)
            }
        }
        var result: DeviceResult? = null
        backgroundScope.launch { result = fixture.core.stop() }
        runCurrent()
        advanceTimeBy(given.getValue("notificationGapSeconds").jsonPrimitive.int * 1000L)
        runCurrent()
        val expected = vector.getValue("expected").jsonObject
        assertNotNull(result)
        assertEquals(expected.getValue("state").jsonPrimitive.content, result?.outcome)
        assertEquals(1 + expected.getValue("activeRecoveryReads").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE })
        assertEquals(expected.getValue("boot4Retries").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.value == 4 } - 1)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `shared start confirmation gap uses one read then no active-grind polling`() = runTest {
        val vector = vector("start-confirmation-read-fallback")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val precheck = given.getValue("freshPrecheck").jsonObject
        val target = Parameters(
            precheck.getValue("servo").jsonPrimitive.int, precheck.getValue("motor").jsonPrimitive.int,
            precheck.getValue("feed").jsonPrimitive.int,
        )
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", target, "2026-12-23T00:00:00Z")) }
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to precheck.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to target.targetGrindSetting,
            Characteristic.MOTOR_RPM to target.motorSetting, Characteristic.FEED_RPM to target.feedSetting,
        ))
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) {
                fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, given.getValue("confirmationReads").jsonArray.single().jsonPrimitive.int)
            }
        }
        var result: DeviceResult? = null
        backgroundScope.launch { result = fixture.core.smartStart("revision-1") }
        runCurrent()
        advanceTimeBy(given.getValue("notificationGapSeconds").jsonPrimitive.int * 1000L)
        runCurrent()
        val expected = vector.getValue("expected").jsonObject
        assertEquals(1 + expected.getValue("activeSysReadsBeforeConfirmation").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE })
        assertNull(result)
        given.getValue("notificationsAfterConfirmation").jsonArray.forEach {
            fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, it.jsonPrimitive.int)
        }
        runCurrent()
        assertNotNull(result)
        assertEquals(expected.getValue("state").jsonPrimitive.content, result?.outcome)
        assertEquals(1 + expected.getValue("activeSysReadsBeforeConfirmation").jsonPrimitive.int + expected.getValue("activeSysReadsAfterConfirmation").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE })
        assertEquals(expected.getValue("boot3Retries").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.value == 3 } - 1)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `shared adjustment notification gap falls through to fresh verification`() = runTest {
        val vector = vector("adjustment-notification-timeout")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val preflight = given.getValue("preflight").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to preflight.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to preflight.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to preflight.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to preflight.getValue("feed").jsonPrimitive.int,
        ))
        val finalRead = given.getValue("finalReads").jsonArray.single().jsonObject
        fixture.fake.setOnWrite { characteristic, _ ->
            if (characteristic == Characteristic.FEED_RPM) fixture.fake.setReadValues(mapOf(
                Characteristic.SYSTEM_STATE to finalRead.getValue("sys").jsonPrimitive.int,
                Characteristic.SERVO_ANGLE to finalRead.getValue("servo").jsonPrimitive.int,
                Characteristic.MOTOR_RPM to finalRead.getValue("motor").jsonPrimitive.int,
                Characteristic.FEED_RPM to finalRead.getValue("feed").jsonPrimitive.int,
            ))
        }
        var result: DeviceResult? = null
        backgroundScope.launch { result = fixture.core.loadParameters(parameters(given.getValue("target").jsonObject)) }
        runCurrent()
        advanceTimeBy(given.getValue("notificationGapSeconds").jsonPrimitive.int * 1000L)
        runCurrent()
        assertNotNull(result)
        assertEquals(vector.getValue("expected").jsonObject.getValue("state").jsonPrimitive.content, result?.ready?.let { "succeeded" })
        assertEquals(vector.getValue("expected").jsonObject.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) },
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().map { it.characteristic })
        assertEquals(vector.getValue("expected").jsonObject.getValue("completeVerificationChecks").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().size / 4 - 1)
        assertEquals(vector.getValue("expected").jsonObject.getValue("replayWrites").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size - 4)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `Smart Start persists BOOT3 intent before an uncertain write`() = runTest {
        val fixture = fixture()
        val target = Parameters(0, 0, 0)
        val operation = Operation(
            operationId = "start-write-intent", kind = OperationKind.SMART_START,
            state = OperationState.RUNNING, phase = OperationPhase.STARTING,
            clientId = "test", clientRequestId = "start-write-intent",
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
        )
        fixture.store.transaction { it.copy(
            ready = ReadyRevision("ready-for-intent", target, "2026-12-23T00:00:00Z"),
            operations = it.operations + StoredOperation(operation, "request"),
        ) }
        fixture.fake.failNextWrite(Characteristic.BOOT_SIGN)
        try {
            fixture.core.smartStart("ready-for-intent", operation.operationId)
            org.junit.Assert.fail("expected start failure")
        } catch (_: Throwable) {
            // Assert durable intent below.
        }
        val stored = fixture.store.read().operations.single()
        assertTrue(stored.writeIntentRegistered)
        assertEquals("BOOT3", stored.writeStep)
    }

    @Test
    fun `Stop persists BOOT4 intent before an uncertain write`() = runTest {
        val fixture = fixture()
        val operation = Operation(
            operationId = "stop-write-intent", kind = OperationKind.STOP,
            state = OperationState.RUNNING, phase = OperationPhase.STOPPING,
            clientId = "test", clientRequestId = "stop-write-intent",
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
        )
        fixture.store.transaction { it.copy(operations = it.operations + StoredOperation(operation, "request")) }
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 1)
        fixture.fake.failNextWrite(Characteristic.BOOT_SIGN)
        try {
            fixture.core.stop(operation.operationId)
            org.junit.Assert.fail("expected stop failure")
        } catch (_: Throwable) {
            // Assert durable intent below.
        }
        val stored = fixture.store.read().operations.single()
        assertTrue(stored.writeIntentRegistered)
        assertEquals("BOOT4", stored.writeStep)
    }

    @Test
    fun `parameter write intent is durable before the first failed write`() = runTest {
        val fixture = fixture()
        val operation = Operation(
            operationId = "load-write-intent", kind = OperationKind.LOAD_PARAMETERS,
            state = OperationState.RUNNING, phase = OperationPhase.WRITING,
            clientId = "test", clientRequestId = "load-write-intent",
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
        )
        fixture.store.transaction { it.copy(operations = it.operations + StoredOperation(operation, "request")) }
        fixture.fake.failNextWrite(Characteristic.TARGET_ANGLE)
        try {
            fixture.core.loadParameters(Parameters(830, 1200, 100), operation.operationId)
            org.junit.Assert.fail("expected write failure")
        } catch (_: Throwable) {
            // The durable record, not the transport result, is under test.
        }
        val stored = fixture.store.read().operations.single()
        assertTrue(stored.writeIntentRegistered)
        assertEquals(Characteristic.TARGET_ANGLE.name, stored.writeStep)
    }

    @Test
    fun `connection cancellation remains cancellation for Stop preemption`() = runTest {
        val fixture = fixture()
        val cancellation = kotlinx.coroutines.CancellationException("preempted")
        fixture.connector.failure = cancellation
        val thrown = assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { fixture.core.loadParameters(Parameters(0, 0, 0)) }
        }
        assertEquals(cancellation, thrown)
    }

    @Test
    fun `connect failure invalidates last known observation`() = runTest {
        val fixture = fixture()
        fixture.core.loadParameters(Parameters(0, 0, 0))
        assertEquals(ObservationBasis.LAST_KNOWN, fixture.core.observation.value.basis)
        fixture.connector.failure = java.io.IOException("adapter unavailable")
        try {
            fixture.core.loadParameters(Parameters(0, 0, 0))
            org.junit.Assert.fail("expected unreachable device")
        } catch (error: DeviceException) {
            assertEquals(ErrorCode.DEVICE_UNREACHABLE, error.code)
        }
        assertEquals(ObservationBasis.NONE, fixture.core.observation.value.basis)
        assertEquals(DeviceState.UNKNOWN, fixture.core.observation.value.deviceState)
        assertNull(fixture.core.observation.value.observedAt)
    }

    @Test
    fun `shared zero write vector keeps actual servo observation and releases at operation end`() = runTest {
        val vector = vector("zero-write-within-servo-tolerance")
        val fixture = fixture()
        for (read in vector.getValue("given").jsonObject.getValue("reads").jsonArray) {
            val item = read.jsonObject
            fixture.fake.setReadValue(characteristic(item.getValue("characteristic").jsonPrimitive.content), item.getValue("value").jsonPrimitive.int)
        }
        val target = parameters(vector.getValue("given").jsonObject.getValue("target").jsonObject)
        val result = fixture.core.loadParameters(target)
        val expected = vector.getValue("expected").jsonObject
        val expectedReads = expected.getValue("reads").jsonArray.map { characteristic(it.jsonPrimitive.content) }
        assertEquals(expectedReads, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().map { it.characteristic })
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().isEmpty())
        assertNotNull(result.ready)
        assertEquals(expected.getValue("observedCurrentGrindSetting").jsonPrimitive.int, result.observation.currentGrindSetting)
        assertEquals("OPERATION_END", expected.getValue("releaseAfter").jsonPrimitive.content)
        assertEquals(1, fixture.connector.lastConnection?.releases)
        assertEquals(ObservationBasis.LAST_KNOWN, fixture.core.observation.value.basis)
    }

    @Test
    fun `shared four write vector uses TF Apply MT XD and waits for adjustment idle`() = runTest {
        val vector = vector("full-four-write-order")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val preflight = given.getValue("preflight").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to preflight.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to preflight.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to preflight.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to preflight.getValue("feed").jsonPrimitive.int,
        ))
        val finalRead = given.getValue("finalRead").jsonObject
        fixture.fake.setOnWrite { characteristic, _ ->
            if (characteristic == Characteristic.BOOT_SIGN) {
                fixture.fake.setReadValues(mapOf(
                    Characteristic.SYSTEM_STATE to finalRead.getValue("sys").jsonPrimitive.int,
                    Characteristic.SERVO_ANGLE to finalRead.getValue("servo").jsonPrimitive.int,
                    Characteristic.MOTOR_RPM to finalRead.getValue("motor").jsonPrimitive.int,
                    Characteristic.FEED_RPM to finalRead.getValue("feed").jsonPrimitive.int,
                ))
                for (notification in given.getValue("adjustmentNotifications").jsonArray) {
                    fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, notification.jsonPrimitive.int)
                }
            }
        }
        val result = fixture.core.loadParameters(parameters(given.getValue("target").jsonObject))
        val expected = vector.getValue("expected").jsonObject
        val writes = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(expected.getValue("writeValues").jsonArray.map { it.jsonPrimitive.int }, writes.map { it.value })
        assertEquals(
            expected.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) },
            writes.map { it.characteristic },
        )
        assertNotNull(result.ready)
        assertEquals(expected.getValue("observedCurrentGrindSetting").jsonPrimitive.int, result.observation.currentGrindSetting)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `shared final mismatch vector stops after eleven rounds and never replays writes`() = runTest {
        val vector = vector("mismatch-eleven-round-budget")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val preflight = given.getValue("preflight").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to preflight.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to preflight.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to preflight.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to preflight.getValue("feed").jsonPrimitive.int,
        ))
        fixture.fake.setOnWrite { characteristic, _ ->
            if (characteristic == Characteristic.BOOT_SIGN) {
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
            }
        }
        try {
            fixture.core.loadParameters(parameters(given.getValue("target").jsonObject))
            org.junit.Assert.fail("expected push_not_in_place")
        } catch (error: DeviceException) {
            assertEquals(vector.getValue("expected").jsonObject.getValue("code").jsonPrimitive.content, error.code.wireValue)
        }
        val operations = fixture.fake.operations()
        val reads = operations.filterIsInstance<FakeGattTransport.Operation.Read>()
        val writes = operations.filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(vector.getValue("expected").jsonObject.getValue("verificationAttempts").jsonPrimitive.int, reads.size / 4 - 1)
        assertEquals(300, vector.getValue("expected").jsonObject.getValue("delayMilliseconds").jsonPrimitive.int)
        assertEquals(3000, vector.getValue("expected").jsonObject.getValue("maximumMismatchWindowMilliseconds").jsonPrimitive.int)
        assertEquals(4 + vector.getValue("expected").jsonObject.getValue("additionalWritesAfterBudget").jsonPrimitive.int, writes.size)
        assertNull(fixture.store.read().ready)
    }

    @Test
    fun `shared transport failures consume one common three check budget`() = runTest {
        val vector = vector("transport-shared-three-check-budget")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val preflight = given.getValue("preflight").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to preflight.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to preflight.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to preflight.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to preflight.getValue("feed").jsonPrimitive.int,
        ))
        var verifying = false
        var failedChecks = 0
        fixture.fake.setOnRead { characteristic ->
            if (verifying && characteristic == Characteristic.SYSTEM_STATE) {
                failedChecks++
                when (given.getValue("verificationFailures").jsonArray[failedChecks - 1].jsonPrimitive.content) {
                    "connect" -> throw TransportException.NotConnected
                    "read" -> {
                        fixture.fake.setRawReadData(characteristic, byteArrayOf(0))
                        throw FakeGattTransport.FakeTransportException(FakeGattTransport.FakeTransportException.Kind.READ_FAILED, characteristic)
                    }
                    "decode" -> Unit
                }
            }
        }
        fixture.fake.setOnWrite { characteristic, _ ->
            if (characteristic == Characteristic.BOOT_SIGN) {
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
                verifying = true
            }
        }
        try {
            fixture.core.loadParameters(parameters(given.getValue("target").jsonObject))
            org.junit.Assert.fail("expected push_unconfirmed")
        } catch (error: DeviceException) {
            assertEquals(vector.getValue("expected").jsonObject.getValue("code").jsonPrimitive.content, error.code.wireValue)
        }
        assertEquals(vector.getValue("expected").jsonObject.getValue("completeFailedChecks").jsonPrimitive.int, failedChecks)
        assertEquals(false, vector.getValue("expected").jsonObject.getValue("separateBudgetPerFailureKind").jsonPrimitive.content.toBoolean())
        assertEquals(vector.getValue("expected").jsonObject.getValue("replayWrites").jsonPrimitive.int + 4, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size)
        assertNull(fixture.store.read().ready)
    }

    @Test
    fun `shared smart start is notification driven and releases only after known idle`() = runTest {
        val vector = vector("active-grind-notification-no-polling")
        val fixture = fixture()
        val target = Parameters(830, 1200, 100)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", target, "2026-12-23T00:00:00Z")) }
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 830,
            Characteristic.MOTOR_RPM to 1200, Characteristic.FEED_RPM to 100,
        ))
        val notifications = vector.getValue("given").jsonObject.getValue("notifications").jsonArray.map { it.jsonPrimitive.int }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) {
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, notifications.first())
            }
        }
        var result: DeviceResult? = null
        val job = launch { result = fixture.core.smartStart("revision-1") }
        runCurrent()
        val expected = vector.getValue("expected").jsonObject
        assertEquals("grinding", expected.getValue("stateDuringNotifications").jsonPrimitive.content)
        assertEquals(DeviceState.ACTIVE, fixture.core.observation.value.deviceState)
        assertEquals(ActivityOrigin.SMART_START, fixture.core.observation.value.activityOrigin)
        assertEquals(0, fixture.connector.lastConnection?.releases)
        val readsAfterBoot = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>()
            .count { it.characteristic == Characteristic.SYSTEM_STATE } - 1
        assertEquals(expected.getValue("activeSysReads").jsonPrimitive.int, readsAfterBoot)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(expected.getValue("activeSysReads").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE } - 1)
        for (notification in notifications.drop(1)) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, notification)
        job.join()
        assertEquals(expected.getValue("state").jsonPrimitive.content, result?.outcome)
        assertEquals(DeviceState.IDLE, result?.observation?.deviceState)
        assertEquals(1, fixture.connector.lastConnection?.releases)
        assertEquals(ObservationBasis.LAST_KNOWN, fixture.core.observation.value.basis)
    }

    @Test
    fun `shared unknown BOOT3 result uses read only recovery and is never replayed`() = runTest {
        val vector = vector("unknown-start-read-only-recovery")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val target = Parameters(830, 1200, 100)
        fixture.store.transaction { it.copy(ready = ReadyRevision(given.getValue("readyRevision").jsonPrimitive.content, target, "2026-12-23T00:00:00Z")) }
        val precheck = given.getValue("freshPrecheck").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to precheck.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to precheck.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to precheck.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to precheck.getValue("feed").jsonPrimitive.int,
        ))
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 1)
        }
        fixture.fake.failNextWriteUnknownAfterApplied(Characteristic.BOOT_SIGN)
        var result: DeviceResult? = null
        var failure: Throwable? = null
        val job = launch {
            try { result = fixture.core.smartStart(given.getValue("readyRevision").jsonPrimitive.content) } catch (error: Throwable) { failure = error }
        }
        runCurrent()
        assertNull(failure)
        assertEquals(DeviceState.ACTIVE, fixture.core.observation.value.deviceState)
        val expected = vector.getValue("expected").jsonObject
        val writes = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(expected.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) }, writes.map { it.characteristic })
        assertEquals(0, expected.getValue("boot3Retries").jsonPrimitive.int)
        assertEquals(1, writes.size)
        for (notification in given.getValue("notifications").jsonArray) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, notification.jsonPrimitive.int)
        job.join()
        assertNull(failure)
        assertEquals(expected.getValue("state").jsonPrimitive.content, result?.outcome)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `shared stop admission requires fresh state and writes BOOT4 only for active`() = runTest {
        val vector = vector("stop-state-admission")
        val cases = vector.getValue("given").jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        val expectedCases = vector.getValue("expected").jsonObject.getValue("cases").jsonArray.map { it.jsonObject }
        for (case in cases) {
            val fixture = fixture()
            val name = case.getValue("name").jsonPrimitive.content
            case["freshRead"]?.jsonPrimitive?.int?.let { fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, it) }
            case["bytes"]?.jsonArray?.let { bytes -> fixture.fake.setRawReadData(Characteristic.SYSTEM_STATE, bytes.map { it.jsonPrimitive.int.toByte() }.toByteArray()) }
            if (case.containsKey("error") || case.containsKey("cached")) fixture.fake.failNextRead(Characteristic.SYSTEM_STATE)
            fixture.fake.setOnWrite { characteristic, value ->
                if (characteristic == Characteristic.BOOT_SIGN && value == 4) {
                    fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)
                    fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
                }
            }
            val expected = expectedCases.single { it.getValue("name").jsonPrimitive.content == name }
            var result: DeviceResult? = null
            try {
                result = fixture.core.stop()
            } catch (error: DeviceException) {
                assertEquals(expected["code"]?.jsonPrimitive?.content, error.code.wireValue)
            }
            val expectedWrites = expected.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) }
            assertEquals(name, expectedWrites, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().map { it.characteristic })
            expected["outcome"]?.jsonPrimitive?.content?.let { assertEquals(it, result?.outcome) }
            if (expected.containsKey("code")) assertNull(result)
            assertEquals(1, fixture.connector.lastConnection?.releases)
        }
    }

    @Test
    fun `shared unknown BOOT4 result recovers with reads and no retry`() = runTest {
        val vector = vector("unknown-stop-read-only-recovery")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, given.getValue("initialRead").jsonPrimitive.int)
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 4) fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)
        }
        fixture.fake.failNextWriteUnknownAfterApplied(Characteristic.BOOT_SIGN)
        val result = fixture.core.stop()
        val expected = vector.getValue("expected").jsonObject
        val writes = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(expected.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) }, writes.map { it.characteristic })
        assertEquals(0, expected.getValue("boot4Retries").jsonPrimitive.int)
        assertEquals(1, writes.size)
        assertEquals(expected.getValue("state").jsonPrimitive.content, result.outcome)
        assertEquals(expected.getValue("knownIdle").jsonPrimitive.content.toBoolean(), result.observation.deviceState == DeviceState.IDLE)
        assertEquals(1, fixture.connector.lastConnection?.releases)
    }

    @Test
    fun `shared motor feed and servo mismatches each require the complete write sequence`() = runTest {
        for (name in listOf("feed-mismatch-requires-all-four", "motor-mismatch-requires-all-four", "servo-outside-tolerance")) {
            val vector = vector(name)
            val given = vector.getValue("given").jsonObject
            val fixture = fixture()
            val preflight = given.getValue("preflight").jsonObject
            fixture.fake.setReadValues(mapOf(
                Characteristic.SYSTEM_STATE to preflight.getValue("sys").jsonPrimitive.int,
                Characteristic.SERVO_ANGLE to preflight.getValue("servo").jsonPrimitive.int,
                Characteristic.MOTOR_RPM to preflight.getValue("motor").jsonPrimitive.int,
                Characteristic.FEED_RPM to preflight.getValue("feed").jsonPrimitive.int,
            ))
            val finalRead = given.getValue("finalRead").jsonObject
            fixture.fake.setOnWrite { characteristic, _ ->
                if (characteristic == Characteristic.BOOT_SIGN) {
                    fixture.fake.setReadValues(mapOf(
                        Characteristic.SYSTEM_STATE to finalRead.getValue("sys").jsonPrimitive.int,
                        Characteristic.SERVO_ANGLE to finalRead.getValue("servo").jsonPrimitive.int,
                        Characteristic.MOTOR_RPM to finalRead.getValue("motor").jsonPrimitive.int,
                        Characteristic.FEED_RPM to finalRead.getValue("feed").jsonPrimitive.int,
                    ))
                    fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                    fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
                }
            }
            fixture.core.loadParameters(parameters(given.getValue("target").jsonObject))
            val expected = vector.getValue("expected").jsonObject
            assertEquals(name, expected.getValue("writes").jsonArray.map { characteristic(it.jsonPrimitive.content) },
                fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().map { it.characteristic })
        }
    }

    @Test
    fun `shared preflight transport failure has zero writes and no four write fallback`() = runTest {
        val vector = vector("preflight-read-failure-zero-write")
        val fixture = fixture()
        for (read in vector.getValue("given").jsonObject.getValue("reads").jsonArray) {
            val item = read.jsonObject
            val characteristic = characteristic(item.getValue("characteristic").jsonPrimitive.content)
            item["value"]?.jsonPrimitive?.int?.let { fixture.fake.setReadValue(characteristic, it) }
            if (item.containsKey("error")) fixture.fake.failNextRead(characteristic)
        }
        try {
            fixture.core.loadParameters(parameters(vector.getValue("given").jsonObject.getValue("target").jsonObject))
            org.junit.Assert.fail("expected not_written")
        } catch (error: DeviceException) {
            assertEquals(vector.getValue("expected").jsonObject.getValue("code").jsonPrimitive.content, error.code.wireValue)
        }
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().isEmpty())
        assertNull(fixture.store.read().ready)
        assertEquals(false, vector.getValue("expected").jsonObject.getValue("fallbackFourWrite").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `shared late read from old generation cannot publish or become ready`() = runTest {
        val vector = vector("old-generation-cannot-ready")
        val fixture = fixture()
        val target = Parameters(830, 1200, 100)
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 830,
            Characteristic.MOTOR_RPM to 1200, Characteristic.FEED_RPM to 100,
        ))
        fixture.core.loadParameters(target)
        val existingObservation = fixture.core.observation.value
        fixture.store.transaction { it.copy(ready = null) }
        fixture.fake.reset()
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 830,
            Characteristic.MOTOR_RPM to 1200, Characteristic.FEED_RPM to 100,
        ))
        while (fixture.generations.current() < 3) fixture.generations.replace()
        fixture.fake.setOnRead { characteristic ->
            if (characteristic == Characteristic.SYSTEM_STATE && fixture.generations.current() == 4L) fixture.generations.replace()
        }
        try {
            fixture.core.loadParameters(target)
            org.junit.Assert.fail("expected result_unconfirmed")
        } catch (error: DeviceException) {
            assertEquals(vector.getValue("expected").jsonObject.getValue("code").jsonPrimitive.content, error.code.wireValue)
        }
        assertEquals(4L, fixture.connector.lastConnection?.generation)
        assertEquals(5L, fixture.generations.current())
        assertNull(fixture.store.read().ready)
        assertEquals(existingObservation, fixture.core.observation.value)
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().isEmpty())
        assertEquals(false, vector.getValue("expected").jsonObject.getValue("publishFromOldGeneration").jsonPrimitive.content.toBoolean())
        assertEquals(false, vector.getValue("expected").jsonObject.getValue("newGenerationObservationChanged").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `unknown final parameter write recovers with reads only and renews ready`() = runTest {
        val fixture = fixture()
        val target = Parameters(850, 1200, 100)
        fixture.store.transaction { it.copy(ready = ReadyRevision("old-ready", Parameters(1, 2, 3), "2026-12-23T00:00:00Z")) }
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 0,
            Characteristic.MOTOR_RPM to 0, Characteristic.FEED_RPM to 0,
        ))
        fixture.fake.setOnWrite { characteristic, value ->
            when (characteristic) {
                Characteristic.TARGET_ANGLE -> fixture.fake.setReadValue(Characteristic.SERVO_ANGLE, value)
                Characteristic.MOTOR_RPM -> fixture.fake.setReadValue(Characteristic.MOTOR_RPM, value)
                Characteristic.FEED_RPM -> fixture.fake.setReadValue(Characteristic.FEED_RPM, value)
                else -> Unit
            }
        }
        fixture.fake.failNextWriteUnknownAfterApplied(Characteristic.FEED_RPM)
        val result = fixture.core.loadParameters(target, "load-unknown")
        assertEquals("adjusted", result.outcome)
        assertEquals(target, result.ready?.parameters)
        assertTrue(result.ready?.parametersRevision != "old-ready")
        assertEquals(4, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size)
        assertEquals(8, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().size)
        assertEquals(ObservationBasis.LAST_KNOWN, fixture.core.observation.value.basis)
    }

    @Test
    fun `cancellation still releases the physical lease`() = runTest {
        val fixture = fixture()
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 850,
            Characteristic.MOTOR_RPM to 1200, Characteristic.FEED_RPM to 100,
        ))
        lateinit var job: Job
        fixture.fake.setOnRead { characteristic ->
            if (characteristic == Characteristic.FEED_RPM) job.cancel()
        }
        job = backgroundScope.launch { fixture.core.recheck() }
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(1, fixture.connector.lastConnection?.releases)
        assertEquals(PhysicalConnectionState.DISCONNECTED, fixture.core.physicalConnection.value.state)
    }

    @Test
    fun `shared release failure fences the next operation before connect generation or writes`() = runTest {
        val vector = vector("release-unconfirmed-fences-next-operation")
        val given = vector.getValue("given").jsonObject
        val fixture = fixture()
        val first = given.getValue("firstOperation").jsonObject
        val fresh = first.getValue("freshSnapshot").jsonObject
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to fresh.getValue("sys").jsonPrimitive.int,
            Characteristic.SERVO_ANGLE to fresh.getValue("servo").jsonPrimitive.int,
            Characteristic.MOTOR_RPM to fresh.getValue("motor").jsonPrimitive.int,
            Characteristic.FEED_RPM to fresh.getValue("feed").jsonPrimitive.int,
        ))
        val expected = vector.getValue("expected").jsonObject
        fixture.fake.setOnRead { characteristic ->
            if (characteristic == Characteristic.FEED_RPM) fixture.connector.lastConnection?.releaseFailure = TransportException.Disconnected
        }
        try {
            fixture.core.recheck(parameters(first.getValue("expectedParameters").jsonObject))
            org.junit.Assert.fail("expected release_unconfirmed")
        } catch (error: DeviceException) {
            assertEquals(expected.getValue("firstCode").jsonPrimitive.content, error.code.wireValue)
        }
        val connection = fixture.connector.lastConnection!!
        assertEquals(1, connection.releases)
        assertEquals(PhysicalConnectionState.RELEASE_UNCONFIRMED, fixture.core.physicalConnection.value.state)
        assertEquals(expected.getValue("observationAfterReleaseFailure").jsonPrimitive.content, fixture.core.observation.value.deviceState.name.lowercase())
        val generation = fixture.generations.current()
        val attempts = fixture.connector.connections
        fixture.fake.clearOperations()
        try {
            fixture.core.loadParameters(parameters(given.getValue("secondOperation").jsonObject.getValue("target").jsonObject))
            org.junit.Assert.fail("expected fenced release_unconfirmed")
        } catch (error: DeviceException) {
            assertEquals(expected.getValue("secondCode").jsonPrimitive.content, error.code.wireValue)
        }
        assertEquals(attempts + expected.getValue("connectAttemptsAfterReleaseFailure").jsonPrimitive.int, fixture.connector.connections)
        assertEquals(generation, fixture.generations.current())
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().isEmpty())
        assertFalse(expected.getValue("newGenerationBeforeReleaseResolved").jsonPrimitive.content.toBoolean())
    }
}
