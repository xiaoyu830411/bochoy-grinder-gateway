package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.NoOpDiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.FakeGattTransport
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test

class GatewayRuntimeVectorTest {
    private val json = Json
    private fun vector(name: String) = json.parseToJsonElement(
        File(System.getProperty("contractRoot"), "vectors/http/$name.json").readText(),
    ).jsonObject

    private class Connection(
        private val fake: FakeGattTransport,
        override val generation: Long,
    ) : PhysicalConnection {
        override val notifications: Flow<GATTNotification> get() = fake.notifications
        override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) = fake.writeWithResponse(data, to)
        override suspend fun read(characteristic: Characteristic) = fake.read(characteristic)
        override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) = fake.setNotify(enabled, forCharacteristic)
        var releaseFailure: Throwable? = null
        var releases = 0
        override suspend fun release() {
            releases++
            releaseFailure?.let { throw it }
        }
    }

    private class Connector(private val fake: FakeGattTransport, private val generations: ConnectionGenerations) : PhysicalConnector, DeviceDiscovery {
        var scanCount = 0
        var connectionCount = 0
        var discovered = listOf<DiscoveryCandidate>()
        var discoveryFailure: Throwable? = null
        var duringDiscovery: (() -> Unit)? = null
        var discoveryOperationIds = mutableListOf<String>()
        var connectionOperationIds = mutableListOf<String>()
        var releaseFailure: Throwable? = null
        var lastConnection: Connection? = null
        override suspend fun connect(platformDeviceId: String): PhysicalConnection {
            connectionCount++
            return Connection(fake, generations.begin()).also {
                it.releaseFailure = releaseFailure
                lastConnection = it
            }
        }
        override suspend fun connect(platformDeviceId: String, operationId: String): PhysicalConnection {
            connectionOperationIds += operationId
            return connect(platformDeviceId)
        }
        override suspend fun discover(): List<DiscoveryCandidate> {
            scanCount++
            duringDiscovery?.invoke()
            discoveryFailure?.let { throw it }
            return discovered
        }
        override suspend fun discover(operationId: String): List<DiscoveryCandidate> {
            discoveryOperationIds += operationId
            return discover()
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        val store: GatewayStore = InMemoryGatewayStore(PersistedGateway(binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"))),
        diagnostics: DiagnosticSink = NoOpDiagnosticSink,
    ) {
        val fake = FakeGattTransport()
        val generations = ConnectionGenerations()
        val connector = Connector(fake, generations)
        val core = DeviceCore(connector, store, generations, diagnostics = diagnostics)
        val runtime = GatewayRuntime(scope, store, core, connector, diagnostics = diagnostics)
    }

    private fun request(vectorName: String): CreateOperationRequest {
        val body = vector(vectorName).getValue("request").jsonObject.getValue("body").jsonObject
        return json.decodeFromJsonElement(CreateOperationRequest.serializer(), body)
    }

    @Test
    fun `shared load is durable accepted work without synchronous BLE or mechanical completion`() = runTest {
        val vector = vector("load-accepted")
        val fixture = Fixture(backgroundScope)
        val submission = fixture.runtime.submit(request("load-accepted"))
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("status").jsonPrimitive.int, submission.httpStatus)
        assertEquals(expected.getValue("state").jsonPrimitive.content, submission.operation.state.name.lowercase())
        assertEquals(expected.getValue("bleInteractionsBeforeResponse").jsonPrimitive.int, fixture.fake.operations().size)
        assertNotNull(fixture.store.read().operations.singleOrNull())
        assertFalse(expected.getValue("mechanicallyComplete").jsonPrimitive.content.toBoolean())
        assertEquals(OperationState.QUEUED, submission.operation.state)
    }

    @Test
    fun `service version identifies the stable build`() = runTest {
        val fixture = Fixture(backgroundScope)
        assertEquals("1.0.0", fixture.runtime.status().service.version)
    }

    @Test
    fun `shared passive status never scans connects reads or writes`() = runTest {
        val vector = vector("status-passive")
        val fixture = Fixture(backgroundScope)
        repeat(vector.getValue("request").jsonObject.getValue("repeat").jsonPrimitive.int) {
            fixture.runtime.status()
        }
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("bleInteractions").jsonPrimitive.int, fixture.fake.operations().size)
        assertEquals(expected.getValue("scanCount").jsonPrimitive.int, fixture.connector.scanCount)
        assertEquals(expected.getValue("connectionCount").jsonPrimitive.int, fixture.connector.connectionCount)
        assertEquals(1, fixture.runtime.status().contractVersion)
    }

    @Test
    fun `shared request identity rejects a different payload without another operation`() = runTest {
        val vector = vector("request-id-conflict")
        val fixture = Fixture(backgroundScope)
        val requestObject = vector.getValue("request").jsonObject
        fixture.runtime.submit(json.decodeFromJsonElement(CreateOperationRequest.serializer(), requestObject.getValue("previousBody")!!))
        val conflict = assertThrows(DeviceException::class.java) {
            fixture.runtime.submit(request("request-id-conflict"))
        }
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("code").jsonPrimitive.content, conflict.code.wireValue)
        assertEquals(expected.getValue("newOperation").jsonPrimitive.content.toBoolean(), fixture.store.read().operations.size != 1)
    }

    @Test
    fun `shared active client conflict does not replace or append ordinary work`() = runTest {
        val vector = vector("cross-client-conflict")
        val fixture = Fixture(backgroundScope)
        val active = request("cross-client-conflict").copy(
            clientId = vector.getValue("request").jsonObject.getValue("activeClientId").jsonPrimitive.content,
            clientRequestId = "active-load",
        )
        fixture.runtime.submit(active)
        val conflict = assertThrows(DeviceException::class.java) { fixture.runtime.submit(request("cross-client-conflict")) }
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("code").jsonPrimitive.content, conflict.code.wireValue)
        assertEquals(1, fixture.store.read().operations.size)
        assertEquals(OperationState.QUEUED, fixture.store.read().operations.single().operation.state)
        assertFalse(expected.getValue("replacedActiveOperation").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `shared pending parameter request is superseded before any BLE write`() = runTest {
        val vector = vector("pending-superseded")
        val fixture = Fixture(backgroundScope)
        val oldRequest = json.decodeFromJsonElement(CreateOperationRequest.serializer(), vector.getValue("request").jsonObject.getValue("existingPending")!!)
        val old = fixture.runtime.submit(oldRequest)
        val accepted = fixture.runtime.submit(request("pending-superseded"))
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("status").jsonPrimitive.int, accepted.httpStatus)
        assertEquals(expected.getValue("oldState").jsonPrimitive.content, fixture.runtime.operation(old.operation.operationId)?.state?.name?.lowercase())
        assertEquals(expected.getValue("newState").jsonPrimitive.content, accepted.operation.state.name.lowercase())
        assertEquals(expected.getValue("oldBleWrites").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size)
    }

    @Test
    fun `shared concurrent Stop requests coalesce across clients without replaying BOOT4`() = runTest {
        val vector = vector("stop-coalesced")
        val fixture = Fixture(backgroundScope)
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, vector.getValue("request").jsonObject.getValue("freshSysState").jsonPrimitive.int)
        val first = fixture.runtime.submit(request("stop-coalesced"))
        runCurrent()
        val secondClient = vector.getValue("request").jsonObject.getValue("repeatFromClients")!!.jsonArray[1].jsonPrimitive.content
        val secondRequest = request("stop-coalesced").copy(clientId = secondClient, clientRequestId = "stop-other-client")
        val second = fixture.runtime.submit(secondRequest)
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("statuses").jsonArray.map { it.jsonPrimitive.int }, listOf(first.httpStatus, second.httpStatus))
        assertEquals(expected.getValue("sameOperation").jsonPrimitive.content.toBoolean(), first.operation.operationId == second.operation.operationId)
        assertEquals(1, fixture.store.read().operations.size)
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(expected.getValue("boot4Writes").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(first.operation.operationId)?.state)
        assertFalse(expected.getValue("automaticReplay").jsonPrimitive.content.toBoolean())
        val replayAfterCompletion = fixture.runtime.submit(secondRequest)
        assertEquals(200, replayAfterCompletion.httpStatus)
        assertEquals(first.operation.operationId, replayAfterCompletion.operation.operationId)
        assertEquals(OperationState.SUCCEEDED, replayAfterCompletion.operation.state)
        assertEquals(1, fixture.store.read().operations.size)
        assertEquals(1,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
    }

    @Test
    fun `shared restart cancels queued work that had no write intent`() = runTest {
        val vector = vector("restart-not-executed")
        val id = vector.getValue("request").jsonObject.getValue("path").jsonPrimitive.content.substringAfterLast('/')
        val stored = StoredOperation(
            operation = Operation(
                operationId = id, kind = OperationKind.LOAD_PARAMETERS, state = OperationState.QUEUED,
                phase = OperationPhase.QUEUED, clientId = "decaid-a", clientRequestId = "before-restart",
                createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
            ),
            requestFingerprint = "persisted-request", writeIntentRegistered = false,
        )
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"), operations = listOf(stored),
        )))
        val operation = fixture.runtime.operation(id)
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("state").jsonPrimitive.content, operation?.state?.name?.lowercase())
        assertEquals(expected.getValue("code").jsonPrimitive.content, operation?.error?.code?.wireValue)
        assertEquals(expected.getValue("newBleWrites").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size)
    }

    @Test
    fun `Stop preempts confirmed grinding and cancels queued work on the same lease`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("preempt-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) {
                fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
            }
        }
        val start = fixture.runtime.submit(CreateOperationRequest("test", "preempt-start", OperationKind.SMART_START, parametersRevision = "preempt-ready"))
        runCurrent()
        val load = fixture.runtime.submit(CreateOperationRequest("test", "preempt-load", OperationKind.LOAD_PARAMETERS, parameters = Parameters(50, 60, 70)))
        runCurrent()
        assertEquals(OperationState.QUEUED, fixture.runtime.operation(load.operation.operationId)?.state)
        val stop = fixture.runtime.submit(CreateOperationRequest("other", "preempt-stop", OperationKind.STOP))
        runCurrent()
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(load.operation.operationId)?.error?.code)
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(start.operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(start.operation.operationId)?.error?.code)
        assertEquals(1, fixture.connector.connectionCount)
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(stop.operation.operationId)?.state)
        assertEquals(null, fixture.runtime.status().lastError)
        assertEquals(1, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any { it.characteristic == Characteristic.TARGET_ANGLE })
    }

    @Test
    fun `Stop during BOOT5 prevents all remaining parameter writes`() = runTest {
        val fixture = Fixture(backgroundScope)
        val target = Parameters(50, 60, 70)
        fixture.store.transaction {
            it.copy(ready = ReadyRevision("old-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"))
        }
        val boot5Started = CompletableDeferred<Unit>()
        val resumeBoot5 = CompletableDeferred<Unit>()
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 5) {
                boot5Started.complete(Unit)
                resumeBoot5.await()
                fixture.fake.setReadValues(mapOf(
                    Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 50,
                    Characteristic.MOTOR_RPM to 60, Characteristic.FEED_RPM to 70,
                ))
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
            }
        }
        val load = fixture.runtime.submit(CreateOperationRequest(
            "test", "stop-during-boot5", OperationKind.LOAD_PARAMETERS, parameters = target,
        ))
        runCurrent()
        assertTrue(boot5Started.isCompleted)
        val stop = fixture.runtime.submit(CreateOperationRequest("other", "stop-boot5", OperationKind.STOP))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(stop.operation.operationId)?.state)
        resumeBoot5.complete(Unit)
        runCurrent()

        val writes = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(listOf(Characteristic.TARGET_ANGLE, Characteristic.BOOT_SIGN), writes.map { it.characteristic })
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(load.operation.operationId)?.error?.code)
        assertEquals(null, fixture.store.read().ready)
        assertEquals(0, writes.count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
        assertEquals(1, fixture.connector.connectionCount)
    }

    @Test
    fun `Stop after an unknown BOOT5 result requires read-only recovery and no Ready`() = runTest {
        val fixture = Fixture(backgroundScope)
        val target = Parameters(50, 60, 70)
        fixture.store.transaction {
            it.copy(ready = ReadyRevision("old-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"))
        }
        val boot5Started = CompletableDeferred<Unit>()
        val resumeBoot5 = CompletableDeferred<Unit>()
        fixture.fake.failNextWriteUnknownAfterApplied(Characteristic.BOOT_SIGN)
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 5) {
                boot5Started.complete(Unit)
                resumeBoot5.await()
                fixture.fake.setReadValues(mapOf(
                    Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 50,
                    Characteristic.MOTOR_RPM to 60, Characteristic.FEED_RPM to 70,
                ))
            }
        }
        val load = fixture.runtime.submit(CreateOperationRequest(
            "test", "stop-unknown-boot5", OperationKind.LOAD_PARAMETERS, parameters = target,
        ))
        runCurrent()
        assertTrue(boot5Started.isCompleted)
        val stop = fixture.runtime.submit(CreateOperationRequest("other", "stop-unknown", OperationKind.STOP))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(stop.operation.operationId)?.state)
        val readsBeforeRecovery = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().size
        resumeBoot5.complete(Unit)
        runCurrent()

        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().size > readsBeforeRecovery)
        val writes = fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>()
        assertEquals(listOf(Characteristic.TARGET_ANGLE, Characteristic.BOOT_SIGN), writes.map { it.characteristic })
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(load.operation.operationId)?.error?.code)
        assertEquals(null, fixture.store.read().ready)
        assertEquals(0, writes.count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
    }

    @Test
    fun `Stop during the final parameter read cancels completion and cannot resurrect Ready`() = runTest {
        val fixture = Fixture(backgroundScope)
        val target = Parameters(50, 60, 70)
        fixture.store.transaction {
            it.copy(ready = ReadyRevision("old-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"))
        }
        var finalWriteCompleted = false
        var stopSubmitted = false
        fixture.fake.setOnWrite { characteristic, _ ->
            if (characteristic == Characteristic.FEED_RPM) {
                finalWriteCompleted = true
                fixture.fake.setReadValues(mapOf(
                    Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 50,
                    Characteristic.MOTOR_RPM to 60, Characteristic.FEED_RPM to 70,
                ))
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
            }
        }
        fixture.fake.setOnRead { characteristic ->
            if (characteristic == Characteristic.FEED_RPM && finalWriteCompleted && !stopSubmitted) {
                stopSubmitted = true
                fixture.runtime.submit(CreateOperationRequest("other", "stop-at-completion", OperationKind.STOP))
            }
        }
        val load = fixture.runtime.submit(CreateOperationRequest(
            "test", "stop-at-final-read", OperationKind.LOAD_PARAMETERS, parameters = target,
        ))
        runCurrent()

        assertTrue(stopSubmitted)
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(load.operation.operationId)?.error?.code)
        assertEquals(null, fixture.store.read().ready)
        assertEquals(0, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count {
            it.characteristic == Characteristic.BOOT_SIGN && it.value == 4
        })
    }

    @Test
    fun `a newer successful Stop clears the previous terminal status error`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.fake.failNextRead(Characteristic.SYSTEM_STATE)
        val failed = fixture.runtime.submit(CreateOperationRequest("test", "failed-stop", OperationKind.STOP))
        runCurrent()
        assertEquals(ErrorCode.NOT_WRITTEN, fixture.runtime.operation(failed.operation.operationId)?.error?.code)
        assertEquals(ErrorCode.NOT_WRITTEN, fixture.runtime.status().lastError?.code)
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)
        val recovered = fixture.runtime.submit(CreateOperationRequest("test", "successful-stop", OperationKind.STOP))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(recovered.operation.operationId)?.state)
        assertEquals(null, fixture.runtime.status().lastError)
    }

    @Test
    fun `ordinary operations wait for the active lease instead of connecting concurrently`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("serial-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
            if (characteristic == Characteristic.BOOT_SIGN && value == 5) {
                fixture.fake.setReadValues(mapOf(Characteristic.SERVO_ANGLE to 50, Characteristic.MOTOR_RPM to 60, Characteristic.FEED_RPM to 70))
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
            }
        }
        val start = fixture.runtime.submit(CreateOperationRequest("test", "serial-start", OperationKind.SMART_START, parametersRevision = "serial-ready"))
        runCurrent()
        val load = fixture.runtime.submit(CreateOperationRequest("test", "serial-load", OperationKind.LOAD_PARAMETERS, parameters = Parameters(50, 60, 70)))
        runCurrent()
        assertEquals(OperationState.QUEUED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(1, fixture.connector.connectionCount)
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any { it.characteristic == Characteristic.TARGET_ANGLE })
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(start.operation.operationId)?.state)
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(load.operation.operationId)?.state)
        assertEquals(2, fixture.connector.connectionCount)
    }

    @Test
    fun `status reports the live Smart Start lease and its generation without BLE polling`() = runTest {
        val fixture = Fixture(backgroundScope)
        val target = Parameters(0, 0, 0)
        fixture.store.transaction { it.copy(ready = ReadyRevision("live-revision", target, "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
        }
        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "live-start", OperationKind.SMART_START, parametersRevision = "live-revision"))
        runCurrent()
        val active = fixture.runtime.status()
        assertEquals(PhysicalConnectionState.CONNECTED, active.physicalConnection.state)
        assertEquals(1L, active.physicalConnection.generation)
        assertEquals(OperationPhase.GRINDING, fixture.runtime.operation(accepted.operation.operationId)?.phase)
        val interactions = fixture.fake.operations().size
        fixture.runtime.status()
        assertEquals(interactions, fixture.fake.operations().size)
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(PhysicalConnectionState.DISCONNECTED, fixture.runtime.status().physicalConnection.state)
        assertEquals(1L, fixture.runtime.status().physicalConnection.generation)
    }

    @Test
    fun `unbind is passive and is rejected while an operation owns the lease`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("unbind-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
        }
        fixture.runtime.submit(CreateOperationRequest("test", "unbind-start", OperationKind.SMART_START, parametersRevision = "unbind-ready"))
        runCurrent()
        val conflict = assertThrows(DeviceException::class.java) { fixture.runtime.unbind() }
        assertEquals(ErrorCode.OPERATION_CONFLICT, conflict.code)
        assertEquals(BindingState.BOUND, fixture.runtime.status().binding.state)
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        fixture.runtime.unbind()
        assertEquals(BindingState.UNBOUND, fixture.runtime.status().binding.state)
        assertEquals(null, fixture.runtime.status().ready)
        assertEquals(1, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().size)
    }

    @Test
    fun `restart resumes confirmed grinding by notification without another BOOT3 or SYS poll`() = runTest {
        val request = CreateOperationRequest("test", "restart-start", OperationKind.SMART_START, parametersRevision = "restart-ready")
        val operation = Operation(
            operationId = "restart-start-id", kind = OperationKind.SMART_START, state = OperationState.RUNNING,
            phase = OperationPhase.GRINDING, clientId = request.clientId, clientRequestId = request.clientRequestId,
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z", parametersRevision = "restart-ready",
        )
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            ready = ReadyRevision("restart-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"),
            operations = listOf(StoredOperation(operation, "persisted", request, writeIntentRegistered = true, writeStep = "BOOT3", confirmedGrinding = true)),
        )))
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 1)
        runCurrent()
        assertEquals(OperationState.RUNNING, fixture.runtime.operation(operation.operationId)?.state)
        assertEquals(OperationPhase.GRINDING, fixture.runtime.operation(operation.operationId)?.phase)
        assertEquals(1, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE })
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any())
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(operation.operationId)?.state)
        assertEquals(1, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().count { it.characteristic == Characteristic.SYSTEM_STATE })
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any())
    }

    @Test
    fun `restart recovers a Stop-interrupted parameter write as cancelled without writes or Ready`() = runTest {
        val request = CreateOperationRequest(
            "test", "restart-stopped-load", OperationKind.LOAD_PARAMETERS, parameters = Parameters(50, 60, 70),
        )
        val operation = Operation(
            operationId = "restart-stopped-load-id", kind = OperationKind.LOAD_PARAMETERS,
            state = OperationState.RUNNING, phase = OperationPhase.RECOVERING,
            clientId = request.clientId, clientRequestId = request.clientRequestId,
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
        )
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            ready = ReadyRevision("old-ready", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"),
            operations = listOf(StoredOperation(
                operation, "persisted", request, writeIntentRegistered = true, writeStep = "BOOT5", stopRequested = true,
            )),
        )))
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 50,
            Characteristic.MOTOR_RPM to 60, Characteristic.FEED_RPM to 70,
        ))
        runCurrent()
        assertEquals(OperationState.CANCELLED, fixture.runtime.operation(operation.operationId)?.state)
        assertEquals(ErrorCode.CANCELLED_BY_STOP, fixture.runtime.operation(operation.operationId)?.error?.code)
        assertEquals(null, fixture.store.read().ready)
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().isNotEmpty())
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any())
    }

    @Test
    fun `restart recovers a BOOT4 intent with reads and never replays the write`() = runTest {
        val request = CreateOperationRequest("test", "restart-stop", OperationKind.STOP)
        val operation = Operation(
            operationId = "restart-stop-id", kind = OperationKind.STOP, state = OperationState.RUNNING,
            phase = OperationPhase.STOPPING, clientId = request.clientId, clientRequestId = request.clientRequestId,
            createdAt = "2026-12-23T00:00:00Z", updatedAt = "2026-12-23T00:00:00Z",
        )
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            operations = listOf(StoredOperation(operation, "persisted", request, writeIntentRegistered = true, writeStep = "BOOT4")),
        )))
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(operation.operationId)?.state)
        assertEquals("succeeded", fixture.runtime.operation(operation.operationId)?.result?.getValue("outcome")?.jsonPrimitive?.content)
        assertTrue(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Read>().any { it.characteristic == Characteristic.SYSTEM_STATE })
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any())
    }

    @Test
    fun `discover returns candidates and bind consumes only the issued candidate identity`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.connector.discovered = listOf(DiscoveryCandidate("candidate-1", "CRYSTAL-selected", "selected-address"))
        val discovery = fixture.runtime.submit(CreateOperationRequest("test", "discover-flow", OperationKind.DISCOVER))
        runCurrent()
        val candidates = fixture.runtime.operation(discovery.operation.operationId)?.result?.getValue("candidates")?.jsonArray
        assertNotNull(candidates)
        val candidateId = candidates!!.single().jsonObject.getValue("candidateId").jsonPrimitive.content
        val bind = fixture.runtime.submit(CreateOperationRequest(
            "test", "bind-flow", OperationKind.BIND,
            discoveryOperationId = discovery.operation.operationId, candidateId = candidateId,
        ))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(bind.operation.operationId)?.state)
        assertEquals(Binding(BindingState.BOUND, "CRYSTAL-selected", "selected-address"), fixture.runtime.status().binding)
        assertEquals(1, fixture.connector.scanCount)
        assertFalse(fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().any())
    }

    @Test
    fun `operation diagnostics carry identity phases timing and cannot change terminal results`() = runTest {
        val observations = mutableListOf<DiagnosticObservation>()
        val fixture = Fixture(backgroundScope, diagnostics = { observations += it })
        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "diagnostic-operation", OperationKind.DISCOVER))
        runCurrent()

        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(accepted.operation.operationId)?.state)
        val associated = observations.filter { it.operationId == accepted.operation.operationId }
        assertEquals(listOf("operationAccepted", "operationStarted", "operationCompleted"), associated.map { it.event })
        assertTrue(associated.all { it.details.getValue("kind").jsonPrimitive.content == "discover" })
        assertTrue(associated.all { it.details.getValue("clientRequestId").jsonPrimitive.content == "diagnostic-operation" })
        assertTrue(associated.last().elapsedMillis != null && associated.last().elapsedMillis!! >= 0)
        assertEquals("completed", associated.last().details.getValue("phase").jsonPrimitive.content)

        val isolated = Fixture(backgroundScope, diagnostics = { error("injected sink failure") })
        val isolatedAccepted = isolated.runtime.submit(CreateOperationRequest("test", "diagnostic-isolated", OperationKind.DISCOVER))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, isolated.runtime.operation(isolatedAccepted.operation.operationId)?.state)
    }

    @Test
    fun `real rejected diagnostic recording cannot change a successful terminal operation`() = runTest {
        val diagnostics = FileDiagnosticsStore(
            Files.createTempDirectory("runtime-rejected-diagnostics").toFile(),
            recordExecutor = DiagnosticsRecordExecutor { false },
        )
        diagnostics.setEnabled(true)
        val fixture = Fixture(backgroundScope, diagnostics = diagnostics)

        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "real-rejected-diagnostics", OperationKind.DISCOVER))
        runCurrent()

        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(accepted.operation.operationId)?.state)
        val status = diagnostics.status()
        assertTrue(status.enabled)
        assertEquals(DiagnosticStorageState.DEGRADED, status.storageState)
        assertEquals(0, status.eventCount)
    }

    @Test
    fun `operation elapsed diagnostics use monotonic time when persisted UTC moves`() = runTest {
        val observations = mutableListOf<DiagnosticObservation>()
        val fixture = Fixture(backgroundScope, diagnostics = { observations += it })
        fixture.connector.duringDiscovery = {
            fixture.store.transaction { state ->
                state.copy(operations = state.operations.map { stored ->
                    stored.copy(operation = stored.operation.copy(startedAt = "1970-01-01T00:00:00Z"))
                })
            }
        }

        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "monotonic-operation", OperationKind.DISCOVER))
        runCurrent()

        val terminal = fixture.runtime.operation(accepted.operation.operationId)
        assertEquals(OperationState.SUCCEEDED, terminal?.state)
        val completed = observations.single { it.event == "operationCompleted" }
        assertTrue("wall-clock duration leaked into diagnostics: ${completed.elapsedMillis}", completed.elapsedMillis in 0L..60_000L)
        assertEquals("1970-01-01T00:00:00Z", terminal?.startedAt)
        assertTrue(terminal?.createdAt?.let(Instant::parse) != null)
    }

    @Test
    fun `recovered operation without an in-memory baseline omits elapsed diagnostics`() = runTest {
        val observations = mutableListOf<DiagnosticObservation>()
        val request = CreateOperationRequest(
            "test", "recovered-monotonic", OperationKind.SMART_START, parametersRevision = "recovered-ready",
        )
        val operation = Operation(
            operationId = "recovered-monotonic-id", kind = OperationKind.SMART_START,
            state = OperationState.RUNNING, phase = OperationPhase.RECOVERING,
            clientId = request.clientId, clientRequestId = request.clientRequestId,
            createdAt = "2020-01-01T00:00:00Z", updatedAt = "2020-01-01T00:00:00Z",
            startedAt = "2020-01-01T00:00:00Z", parametersRevision = "recovered-ready",
        )
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            ready = ReadyRevision("recovered-ready", Parameters(0, 0, 0), "2020-01-01T00:00:00Z"),
            operations = listOf(StoredOperation(
                operation, "persisted", request,
                writeIntentRegistered = true, writeStep = "BOOT3", confirmedGrinding = true,
            )),
        )), diagnostics = { observations += it })
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)

        runCurrent()

        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(operation.operationId)?.state)
        assertEquals(null, observations.single { it.event == "operationCompleted" }.elapsedMillis)
        assertEquals("2020-01-01T00:00:00Z", fixture.runtime.operation(operation.operationId)?.startedAt)
    }

    @Test
    fun `unknown operation failures expose only a stable public classification`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.connector.discoveryFailure = IllegalStateException("private-native-parser-detail")
        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "unknown-operation-failure", OperationKind.DISCOVER))
        runCurrent()

        val terminal = fixture.runtime.operation(accepted.operation.operationId)
        assertEquals(OperationState.FAILED, terminal?.state)
        assertEquals(ErrorCode.INTERNAL_ERROR, terminal?.error?.code)
        assertEquals("Operation failed", terminal?.error?.message)
        assertFalse(terminal?.error?.message.orEmpty().contains("private-native-parser-detail"))
    }

    @Test
    fun `connection and release evidence shares operation identity and connection generation`() = runTest {
        val observations = mutableListOf<DiagnosticObservation>()
        val fixture = Fixture(backgroundScope, diagnostics = { observations += it })
        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "recheck-diagnostic-generation", OperationKind.RECHECK))
        runCurrent()

        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(accepted.operation.operationId)?.state)
        val ready = observations.single { it.event == "connectionReady" }
        val released = observations.single { it.event == "releaseCompleted" }
        assertEquals(accepted.operation.operationId, ready.operationId)
        assertEquals(accepted.operation.operationId, released.operationId)
        assertEquals(1L, ready.connectionGeneration)
        assertEquals(ready.connectionGeneration, released.connectionGeneration)
        assertEquals("AA:BB", ready.platformDeviceId)
    }

    @Test
    fun `read only operation identity reaches physical connection acquisition`() = runTest {
        val fixture = Fixture(backgroundScope)
        val accepted = fixture.runtime.submit(CreateOperationRequest("test", "recheck-operation-id", OperationKind.RECHECK))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(accepted.operation.operationId)?.state)
        assertEquals(listOf(accepted.operation.operationId), fixture.connector.connectionOperationIds)
    }

    @Test
    fun `discovery receives the persisted operation identity for passive evidence`() = runTest {
        val fixture = Fixture(backgroundScope)
        val submission = fixture.runtime.submit(CreateOperationRequest("test", "discover-operation-id", OperationKind.DISCOVER))
        runCurrent()
        assertEquals(listOf(submission.operation.operationId), fixture.connector.discoveryOperationIds)
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(submission.operation.operationId)?.state)
    }

    @Test
    fun `bind rejects an unknown discovery before durable acceptance`() = runTest {
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore())
        val error = assertThrows(DeviceException::class.java) {
            fixture.runtime.submit(CreateOperationRequest(
                "test", "bind-unknown-discovery", OperationKind.BIND,
                discoveryOperationId = "not-a-discovery", candidateId = "candidate-1",
            ))
        }
        assertEquals(ErrorCode.INVALID_REQUEST, error.code)
        assertTrue(fixture.store.read().operations.isEmpty())
        assertEquals(BindingState.UNBOUND, fixture.runtime.status().binding.state)
        assertEquals(0, fixture.connector.connectionCount)
    }

    @Test
    fun `bind rejects a candidate not issued by the referenced discovery before acceptance`() = runTest {
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore())
        fixture.connector.discovered = listOf(DiscoveryCandidate("candidate-1", "CRYSTAL-selected", "selected-address"))
        val discovery = fixture.runtime.submit(CreateOperationRequest("test", "discover-valid", OperationKind.DISCOVER))
        runCurrent()
        val error = assertThrows(DeviceException::class.java) {
            fixture.runtime.submit(CreateOperationRequest(
                "test", "bind-invalid-candidate", OperationKind.BIND,
                discoveryOperationId = discovery.operation.operationId, candidateId = "not-issued",
            ))
        }
        assertEquals(ErrorCode.INVALID_REQUEST, error.code)
        assertEquals(listOf(discovery.operation.operationId), fixture.store.read().operations.map { it.operation.operationId })
        assertEquals(BindingState.UNBOUND, fixture.runtime.status().binding.state)
        assertEquals(0, fixture.connector.connectionCount)
    }

    @Test
    fun `Smart Start admission rejects missing or stale Ready before durable acceptance`() = runTest {
        val missing = Fixture(backgroundScope)
        val missingRequest = CreateOperationRequest(
            "test", "missing-ready", OperationKind.SMART_START, parametersRevision = "revision-a",
        )
        assertEquals(ErrorCode.PARAMETERS_NOT_READY, assertThrows(DeviceException::class.java) {
            missing.runtime.submit(missingRequest)
        }.code)
        assertTrue(missing.store.read().operations.isEmpty())
        assertEquals(0, missing.connector.connectionCount)

        val staleStore = InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            ready = ReadyRevision("revision-current", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"),
        ))
        val stale = Fixture(backgroundScope, staleStore)
        assertEquals(ErrorCode.STALE_PARAMETERS, assertThrows(DeviceException::class.java) {
            stale.runtime.submit(missingRequest.copy(clientRequestId = "stale-ready", parametersRevision = "revision-old"))
        }.code)
        assertTrue(stale.store.read().operations.isEmpty())
        assertEquals(0, stale.connector.connectionCount)
    }

    @Test
    fun `Smart Start rechecks Ready inside the durable acceptance transaction`() = runTest {
        val delegate = InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            ready = ReadyRevision("revision-a", Parameters(0, 0, 0), "2026-12-23T00:00:00Z"),
        ))
        val store = object : GatewayStore {
            var replaceReadyOnNextTransaction = false
            override fun read(): PersistedGateway = delegate.read()
            override fun transaction(transform: (PersistedGateway) -> PersistedGateway): PersistedGateway =
                delegate.transaction { current ->
                    val changed = if (replaceReadyOnNextTransaction) {
                        replaceReadyOnNextTransaction = false
                        current.copy(ready = ReadyRevision("revision-b", Parameters(1, 1, 1), "2026-12-23T00:00:01Z"))
                    } else current
                    transform(changed)
                }
        }
        val fixture = Fixture(backgroundScope, store = store)
        store.replaceReadyOnNextTransaction = true
        assertEquals(ErrorCode.STALE_PARAMETERS, assertThrows(DeviceException::class.java) {
            fixture.runtime.submit(CreateOperationRequest(
                "test", "transaction-ready", OperationKind.SMART_START, parametersRevision = "revision-a",
            ))
        }.code)
        assertTrue(store.read().operations.isEmpty())
        assertEquals(0, fixture.connector.connectionCount)
    }

    @Test
    fun `shared identical Smart Start retry stays inert after Ready revision changes`() = runTest {
        val vector = vector("same-request-id-after-ready-change")
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
        }
        val first = fixture.runtime.submit(request("same-request-id-after-ready-change"))
        runCurrent()
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(first.operation.operationId)?.state)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-2", Parameters(1, 1, 1), "2026-12-23T00:00:01Z")) }
        val second = fixture.runtime.submit(request("same-request-id-after-ready-change"))
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("statuses").jsonArray.map { it.jsonPrimitive.int }, listOf(first.httpStatus, second.httpStatus))
        assertEquals(first.operation.operationId, second.operation.operationId)
        assertEquals(expected.getValue("operationCount").jsonPrimitive.int, fixture.store.read().operations.size)
        assertEquals(expected.getValue("boot3Writes").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 3 })
        assertFalse(expected.getValue("automaticReplay").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `shared completed Stop retry is inert and a following explicit recheck succeeds`() = runTest {
        val vector = vector("completed-stop-retry-is-inert")
        val fixture = Fixture(backgroundScope)
        fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 0)
        val first = fixture.runtime.submit(request("completed-stop-retry-is-inert"))
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(first.operation.operationId)?.state)
        val second = fixture.runtime.submit(request("completed-stop-retry-is-inert"))
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("statuses").jsonArray.map { it.jsonPrimitive.int }, listOf(first.httpStatus, second.httpStatus))
        assertEquals(first.operation.operationId, second.operation.operationId)
        assertEquals(expected.getValue("operationCountBeforeFollowingOperation").jsonPrimitive.int, fixture.store.read().operations.size)
        assertEquals(expected.getValue("boot4Writes").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 4 })
        val following = fixture.runtime.submit(CreateOperationRequest(
            "decaid-a", "explicit-recheck", OperationKind.RECHECK, expectedParameters = Parameters(0, 0, 0),
        ))
        assertEquals(expected.getValue("followingOperationAccepted").jsonPrimitive.content.toBoolean(), following.httpStatus == 202)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(following.operation.operationId)?.state)
        assertFalse(expected.getValue("automaticReplay").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `shared ordered terminal outcomes clear status error without status BLE`() = runTest {
        val vector = vector("status-error-recovery")
        val outcomes = vector.getValue("given").jsonObject.getValue("terminalOutcomesOldestFirst").jsonArray
        val operations = outcomes.mapIndexed { index, element ->
            val outcome = element.jsonObject
            val kind = if (outcome.getValue("kind").jsonPrimitive.content == "smartStart") OperationKind.SMART_START else OperationKind.RECHECK
            val state = if (outcome.getValue("state").jsonPrimitive.content == "failed") OperationState.FAILED else OperationState.SUCCEEDED
            val id = "terminal-$index"
            StoredOperation(Operation(
                operationId = id, kind = kind, state = state, phase = OperationPhase.COMPLETED,
                clientId = "test", clientRequestId = id,
                createdAt = "2026-12-23T00:00:0${index}Z", updatedAt = "2026-12-23T00:00:0${index}Z",
                error = outcome.getValue("errorCode").jsonPrimitive.content.let { code ->
                    if (code == "null" || code.isEmpty()) null else GatewayError(ErrorCode.START_UNCONFIRMED, "failed", true, id)
                },
            ), "persisted")
        }
        val fixture = Fixture(backgroundScope, InMemoryGatewayStore(PersistedGateway(operations = operations)))
        val status = fixture.runtime.status()
        assertEquals(vector.getValue("expected").jsonObject.getValue("lastError").toString(), status.lastError.toString())
        assertEquals(vector.getValue("expected").jsonObject.getValue("bleInteractionsForStatus").jsonPrimitive.int, fixture.fake.operations().size)
    }

    @Test
    fun `shared request retry returns the same accepted Smart Start and writes BOOT3 once`() = runTest {
        val vector = vector("same-request-id")
        val fixture = Fixture(backgroundScope)
        val target = Parameters(830, 1200, 100)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", target, "2026-12-23T00:00:00Z")) }
        fixture.fake.setReadValues(mapOf(
            Characteristic.SYSTEM_STATE to 0, Characteristic.SERVO_ANGLE to 830,
            Characteristic.MOTOR_RPM to 1200, Characteristic.FEED_RPM to 100,
        ))
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
        }
        val request = request("same-request-id")
        val first = fixture.runtime.submit(request)
        runCurrent()
        val second = fixture.runtime.submit(request)
        val expected = vector.getValue("expected").jsonObject
        assertEquals(expected.getValue("statuses").jsonArray.map { it.jsonPrimitive.int }, listOf(first.httpStatus, second.httpStatus))
        assertEquals(first.operation.operationId, second.operation.operationId)
        assertEquals(expected.getValue("operationCount").jsonPrimitive.int, fixture.store.read().operations.size)
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(expected.getValue("boot3Writes").jsonPrimitive.int,
            fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.characteristic == Characteristic.BOOT_SIGN && it.value == 3 })
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(first.operation.operationId)?.state)
        assertEquals(false, expected.getValue("automaticReplay").jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `service shutdown releases active work and restart performs read-only recovery`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) {
                fixture.fake.setReadValue(Characteristic.SYSTEM_STATE, 1)
                fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
            }
        }
        val start = fixture.runtime.submit(CreateOperationRequest("test", "shutdown-start", OperationKind.SMART_START, parametersRevision = "revision-1"))
        runCurrent()
        assertEquals(OperationPhase.GRINDING, fixture.runtime.operation(start.operation.operationId)?.phase)
        fixture.runtime.shutdown()
        assertEquals(1, fixture.connector.lastConnection?.releases)
        assertEquals(PhysicalConnectionState.DISCONNECTED, fixture.core.physicalConnection.value.state)
        assertEquals(OperationState.RUNNING, fixture.runtime.operation(start.operation.operationId)?.state)
        assertEquals(OperationPhase.RECOVERING, fixture.runtime.operation(start.operation.operationId)?.phase)
        assertThrows(DeviceException::class.java) {
            fixture.runtime.submit(CreateOperationRequest("test", "after-shutdown", OperationKind.RECHECK))
        }
        fixture.runtime.start()
        runCurrent()
        fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
        runCurrent()
        assertEquals(OperationState.SUCCEEDED, fixture.runtime.operation(start.operation.operationId)?.state)
        assertEquals(1, fixture.fake.operations().filterIsInstance<FakeGattTransport.Operation.Write>().count { it.value == 3 })
    }

    @Test
    fun `service shutdown release failure retains recovering work and unknown observation`() = runTest {
        val fixture = Fixture(backgroundScope)
        fixture.store.transaction { it.copy(ready = ReadyRevision("revision-1", Parameters(0, 0, 0), "2026-12-23T00:00:00Z")) }
        fixture.fake.setOnWrite { characteristic, value ->
            if (characteristic == Characteristic.BOOT_SIGN && value == 3) fixture.fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
        }
        val start = fixture.runtime.submit(CreateOperationRequest("test", "failed-release", OperationKind.SMART_START, parametersRevision = "revision-1"))
        runCurrent()
        fixture.connector.lastConnection?.releaseFailure = IllegalStateException("release unknown")
        fixture.runtime.shutdown()
        assertEquals(1, fixture.connector.lastConnection?.releases)
        assertEquals(PhysicalConnectionState.RELEASE_UNCONFIRMED, fixture.core.physicalConnection.value.state)
        assertEquals(ObservationBasis.NONE, fixture.core.observation.value.basis)
        assertEquals(OperationState.RUNNING, fixture.runtime.operation(start.operation.operationId)?.state)
        assertEquals(OperationPhase.RECOVERING, fixture.runtime.operation(start.operation.operationId)?.phase)
    }
}
