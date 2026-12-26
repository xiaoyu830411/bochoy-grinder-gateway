package com.yanglinkui.bochoy.grinder.gateway

import com.yanglinkui.bochoy.grinder.core.gateway.ActivityOrigin
import com.yanglinkui.bochoy.grinder.core.gateway.Binding
import com.yanglinkui.bochoy.grinder.core.gateway.BindingState
import com.yanglinkui.bochoy.grinder.core.gateway.CreateOperationRequest
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticStorageState
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticsStatus
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceState
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceException
import com.yanglinkui.bochoy.grinder.core.gateway.ErrorCode
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayError
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayStatus
import com.yanglinkui.bochoy.grinder.core.gateway.Observation
import com.yanglinkui.bochoy.grinder.core.gateway.ObservationBasis
import com.yanglinkui.bochoy.grinder.core.gateway.Operation
import com.yanglinkui.bochoy.grinder.core.gateway.OperationKind
import com.yanglinkui.bochoy.grinder.core.gateway.OperationPhase
import com.yanglinkui.bochoy.grinder.core.gateway.OperationState
import com.yanglinkui.bochoy.grinder.core.gateway.Parameters
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionInfo
import com.yanglinkui.bochoy.grinder.core.gateway.ReadyRevision
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionState
import com.yanglinkui.bochoy.grinder.core.gateway.ServiceInfo
import com.yanglinkui.bochoy.grinder.core.gateway.ServiceState
import com.yanglinkui.bochoy.grinder.core.gateway.Submission
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OperatorControllerTest {
    @Test
    fun `diagnostics status enable and disable remain separate from device operations`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)

        controller.refreshDiagnostics()
        assertEquals(false, controller.state.value.diagnostics?.enabled)
        controller.setDiagnosticsEnabled(true)
        assertEquals(true, controller.state.value.diagnostics?.enabled)
        controller.setDiagnosticsEnabled(false)

        assertEquals(listOf(true, false), facade.diagnosticEnableChanges)
        assertEquals(false, controller.state.value.diagnostics?.enabled)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `diagnostics clear needs separate confirmation and preserves the switch`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        controller.setDiagnosticsEnabled(true)

        controller.confirmDiagnosticsClear()
        assertEquals(0, facade.diagnosticClearCalls)
        controller.requestDiagnosticsClear()
        assertTrue(controller.state.value.diagnosticsClearRequested)
        assertEquals(0, facade.diagnosticClearCalls)
        assertEquals(true, controller.state.value.diagnostics?.enabled)

        controller.confirmDiagnosticsClear()
        assertEquals(1, facade.diagnosticClearCalls)
        assertEquals(true, controller.state.value.diagnostics?.enabled)
        assertEquals(false, controller.state.value.diagnosticsClearRequested)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `cancelled diagnostics clear cannot later clear without another request`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        controller.requestDiagnosticsClear()
        controller.cancelDiagnosticsClear()
        assertEquals(false, controller.state.value.diagnosticsClearRequested)

        controller.confirmDiagnosticsClear()
        assertEquals(0, facade.diagnosticClearCalls)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `diagnostics export returns bytes without submitting device work`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        facade.diagnosticExport = byteArrayOf(1, 2, 3)

        assertEquals(byteArrayOf(1, 2, 3).toList(), controller.exportDiagnostics()?.toList())
        assertEquals(1, facade.diagnosticExportCalls)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `passive status refresh submits no operation`() = runTest {
        val expected = status()
        val facade = FakeOperatorFacade(expected)
        val controller = OperatorController(facade)

        assertNull(controller.state.value.status)
        controller.refreshStatus()

        assertEquals(expected, controller.state.value.status)
        assertEquals(1, facade.statusCalls)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `discovery exposes scan progress and an explicit zero candidate result`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)

        val scan = launch { controller.discover() }
        runCurrent()

        assertEquals(OperationKind.DISCOVER, facade.requests.single().kind)
        assertEquals("Scanning for CRYSTAL candidates", controller.state.value.notice)
        assertTrue(controller.state.value.scanning)
        val operationId = controller.state.value.operation!!.operationId

        facade.completeDiscovery(operationId, emptyList())
        advanceUntilIdle()

        assertTrue(scan.isCompleted)
        assertEquals("No CRYSTAL candidates found", controller.state.value.notice)
        assertTrue(controller.state.value.candidates.isEmpty())
        assertEquals(OperationState.SUCCEEDED, controller.state.value.operation!!.state)
    }

    @Test
    fun `selected candidate binds with its original discovery and candidate identifiers`() = runTest {
        val candidate = DiscoveryCandidate("candidate-opaque", "Kitchen grinder", "AA:BB:CC:DD:EE:FF")
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        val scan = launch { controller.discover() }
        runCurrent()
        facade.completeDiscovery(controller.state.value.operation!!.operationId, listOf(candidate))
        advanceUntilIdle()

        controller.selectCandidate(candidate)
        assertEquals(candidate, controller.state.value.selectedCandidate)
        val binding = launch { controller.bindSelected() }
        runCurrent()

        val request = facade.requests.last()
        assertEquals(OperationKind.BIND, request.kind)
        assertEquals("operation-1", request.discoveryOperationId)
        assertEquals("candidate-opaque", request.candidateId)
        val bindId = controller.state.value.operation!!.operationId
        facade.succeed(bindId, "bound")
        facade.currentStatus = status().copy(binding = Binding(
            com.yanglinkui.bochoy.grinder.core.gateway.BindingState.BOUND,
            candidate.displayName,
            candidate.platformDeviceId,
        ))
        advanceUntilIdle()

        assertTrue(binding.isCompleted)
        assertEquals("Bound Kitchen grinder", controller.state.value.notice)
        assertEquals(candidate.displayName, controller.state.value.status!!.binding.displayName)
    }

    @Test
    fun `passive refresh reassociates an active operation without resubmitting it`() = runTest {
        val active = Operation(
            operationId = "existing-operation", kind = OperationKind.SMART_START,
            state = OperationState.RUNNING, phase = OperationPhase.GRINDING,
            clientId = "previous-ui", clientRequestId = "previous-request",
            createdAt = "2026-12-24T00:00:00Z", updatedAt = "2026-12-24T00:00:00Z",
        )
        val facade = FakeOperatorFacade(status().copy(activeOperations = listOf(active)))
        facade.operations[active.operationId] = active
        val controller = OperatorController(facade)

        controller.refreshStatus()
        assertEquals("existing-operation", controller.state.value.operation!!.operationId)
        assertEquals(OperationPhase.GRINDING, controller.state.value.operation!!.phase)

        facade.succeed(active.operationId, "grindingCompleted")
        facade.currentStatus = facade.currentStatus.copy(activeOperations = emptyList())
        controller.refreshStatus()

        assertEquals(OperationState.SUCCEEDED, controller.state.value.operation!!.state)
        assertTrue(facade.requests.isEmpty())
    }

    @Test
    fun `passive refresh failure is visible and retains the last status`() = runTest {
        val expected = status()
        val facade = FakeOperatorFacade(expected)
        val controller = OperatorController(facade)
        controller.refreshStatus()
        facade.statusError = DeviceException(ErrorCode.INTERNAL_ERROR, "Store unavailable", true)

        controller.refreshStatus()

        assertEquals(expected, controller.state.value.status)
        assertEquals("internal_error: Store unavailable", controller.state.value.error)
    }

    @Test
    fun `unknown facade failures expose only a stable UI classification`() = runTest {
        val facade = FakeOperatorFacade(status()).apply {
            statusError = IllegalStateException("private-facade-parser-detail")
        }
        val controller = OperatorController(facade)

        controller.refreshStatus()

        assertEquals("internal_error: Operation failed", controller.state.value.error)
        assertFalse(controller.state.value.error.orEmpty().contains("private-facade-parser-detail"))
    }

    @Test
    fun `grinder stop submits independently during active work and status failure`() = runTest {
        val active = Operation(
            operationId = "active-start", kind = OperationKind.SMART_START,
            state = OperationState.RUNNING, phase = OperationPhase.GRINDING,
            clientId = "other", clientRequestId = "other-request",
            createdAt = "2026-12-24T00:00:00Z", updatedAt = "2026-12-24T00:00:00Z",
        )
        val facade = FakeOperatorFacade(status().copy(activeOperations = listOf(active))).apply {
            statusError = DeviceException(ErrorCode.INTERNAL_ERROR, "Status unavailable", true)
        }
        val controller = OperatorController(facade)

        val stopping = launch { controller.stopGrinder() }
        runCurrent()

        val request = facade.requests.single()
        assertEquals(OperationKind.STOP, request.kind)
        assertEquals("Stop grinder accepted; waiting for terminal result", controller.state.value.notice)
        assertEquals(OperationKind.STOP, controller.state.value.operation!!.kind)
        val id = controller.state.value.operation!!.operationId
        facade.succeed(id, "stopped")
        advanceUntilIdle()

        assertTrue(stopping.isCompleted)
        assertEquals("Grinder Stop succeeded", controller.state.value.notice)
        assertNull(controller.state.value.error)
    }

    @Test
    fun `smart start is unavailable without current ready`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)

        assertNull(controller.prepareSmartStart())

        assertTrue(facade.requests.isEmpty())
        assertEquals("Smart Start unavailable", controller.state.value.notice)
        assertEquals("parameters_not_ready: No current Ready revision", controller.state.value.error)
    }

    @Test
    fun `smart start sends nothing before confirmation then uses the confirmed ready revision`() = runTest {
        val ready = ReadyRevision("ready-revision-1", Parameters(830, 1200, 100), "2026-12-24T01:02:03Z")
        val bound = status().copy(
            binding = Binding(BindingState.BOUND, "Kitchen grinder", "device-id"), ready = ready,
        )
        val facade = FakeOperatorFacade(bound)
        val controller = OperatorController(facade)

        val confirmation = controller.prepareSmartStart()!!
        assertEquals("Kitchen grinder", confirmation.displayName)
        assertEquals("ready-revision-1", confirmation.parametersRevision)
        assertEquals(ready.parameters, confirmation.parameters)
        assertTrue(facade.requests.isEmpty())

        val starting = launch { controller.confirmSmartStart(confirmation) }
        runCurrent()
        val request = facade.requests.single()
        assertEquals(OperationKind.SMART_START, request.kind)
        assertEquals("ready-revision-1", request.parametersRevision)
        assertEquals("Smart Start accepted; waiting for terminal result", controller.state.value.notice)
        val id = controller.state.value.operation!!.operationId
        facade.succeed(id, "grindingCompleted")
        advanceUntilIdle()

        assertTrue(starting.isCompleted)
        assertEquals("Smart Start completed after confirmed return to idle", controller.state.value.notice)
        assertNull(controller.state.value.error)
    }

    @Test
    fun `smart start does not submit when ready changes after confirmation display`() = runTest {
        val original = ReadyRevision("ready-revision-1", Parameters(830, 1200, 100), "2026-12-24T01:02:03Z")
        val replacement = original.copy(parametersRevision = "ready-revision-2")
        val facade = FakeOperatorFacade(status().copy(
            binding = Binding(BindingState.BOUND, "Kitchen grinder", "device-id"), ready = original,
        ))
        val controller = OperatorController(facade)
        val confirmation = controller.prepareSmartStart()!!
        facade.currentStatus = facade.currentStatus.copy(ready = replacement)

        controller.confirmSmartStart(confirmation)

        assertTrue(facade.requests.isEmpty())
        assertEquals("Smart Start unavailable", controller.state.value.notice)
        assertEquals("stale_parameters: Ready revision changed; confirm the current target again", controller.state.value.error)
    }

    @Test
    fun `incomplete non integer or out of range parameters are never submitted`() = runTest {
        val invalid = listOf(
            arrayOf("", "1200", "100"),
            arrayOf("830", "", "100"),
            arrayOf("830", "1200", ""),
            arrayOf("83.0", "1200", "100"),
            arrayOf("830", "1e3", "100"),
            arrayOf("-1", "1200", "100"),
            arrayOf("1501", "1200", "100"),
            arrayOf("830", "1501", "100"),
            arrayOf("830", "1200", "151"),
        )
        invalid.forEach { input ->
            val facade = FakeOperatorFacade(status())
            val controller = OperatorController(facade)

            controller.loadParameters(input[0], input[1], input[2])

            assertTrue("input=${input.joinToString()}", facade.requests.isEmpty())
            assertEquals("Parameters not submitted", controller.state.value.notice)
            assertTrue(controller.state.value.error!!.isNotBlank())
        }
    }

    @Test
    fun `valid load submits all parameters and exposes ready without starting`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)

        val loading = launch { controller.loadParameters("830", "1200", "100") }
        runCurrent()

        val request = facade.requests.single()
        assertEquals(OperationKind.LOAD_PARAMETERS, request.kind)
        assertEquals(Parameters(830, 1200, 100), request.parameters)
        assertEquals("Parameter load accepted; waiting for terminal result", controller.state.value.notice)
        val id = controller.state.value.operation!!.operationId
        val ready = ReadyRevision("ready-revision-1", Parameters(830, 1200, 100), "2026-12-24T01:02:03Z")
        facade.succeedLoad(id, ready)
        facade.currentStatus = status().copy(ready = ready)
        advanceUntilIdle()

        assertTrue(loading.isCompleted)
        assertEquals(1, facade.requests.size)
        assertEquals("Parameters synchronized; Ready revision ready-revision-1", controller.state.value.notice)
        assertEquals(ready, controller.state.value.status!!.ready)
        assertEquals("ready-revision-1", controller.state.value.operation!!.parametersRevision)
    }

    @Test
    fun `connection test rejection is visible`() = runTest {
        val facade = FakeOperatorFacade(status()).apply {
            submitError = DeviceException(ErrorCode.NOT_BOUND, "Bind a grinder before connection test", false)
        }
        val controller = OperatorController(facade)

        controller.recheck()

        assertEquals("Connection test failed", controller.state.value.notice)
        assertEquals("not_bound: Bind a grinder before connection test", controller.state.value.error)
    }

    @Test
    fun `connection test submits read only recheck and waits for terminal observation`() = runTest {
        val bound = status().copy(binding = Binding(BindingState.BOUND, "Kitchen grinder", "device-id"))
        val facade = FakeOperatorFacade(bound)
        val controller = OperatorController(facade)
        controller.refreshStatus()

        val test = launch { controller.recheck() }
        runCurrent()

        val request = facade.requests.single()
        assertEquals(OperationKind.RECHECK, request.kind)
        assertNull(request.parameters)
        assertNull(request.expectedParameters)
        assertEquals("Connection test accepted; waiting for terminal result", controller.state.value.notice)
        assertEquals(OperationState.QUEUED, controller.state.value.operation!!.state)

        val observed = Observation(
            basis = ObservationBasis.ACTIVE_READ,
            observedAt = "2026-12-24T01:02:03Z",
            connectionGeneration = 7,
            deviceState = DeviceState.IDLE,
            activityOrigin = ActivityOrigin.NONE,
            currentGrindSetting = 830,
            motorSetting = 1200,
            feedSetting = 100,
        )
        facade.currentStatus = bound.copy(observation = observed)
        facade.succeed(request.let { controller.state.value.operation!!.operationId }, "checked")
        advanceUntilIdle()

        assertTrue(test.isCompleted)
        assertEquals("Connection test succeeded", controller.state.value.notice)
        assertEquals(observed, controller.state.value.status!!.observation)
        assertEquals("checked", controller.state.value.operation!!.result!!.getValue("outcome").toString().trim('"'))
    }

    @Test
    fun `unbind status failure is visible and never clears binding`() = runTest {
        val facade = FakeOperatorFacade(status()).apply {
            statusError = DeviceException(ErrorCode.INTERNAL_ERROR, "Status unavailable", true)
        }
        val controller = OperatorController(facade)

        controller.unbind()

        assertEquals(0, facade.unbindCalls)
        assertEquals("Unbind failed", controller.state.value.notice)
        assertEquals("internal_error: Status unavailable", controller.state.value.error)
    }

    @Test
    fun `unbind conflict is visible`() = runTest {
        val bound = status().copy(binding = Binding(
            com.yanglinkui.bochoy.grinder.core.gateway.BindingState.BOUND, "Kitchen grinder", "device-id",
        ))
        val facade = FakeOperatorFacade(bound).apply {
            unbindError = DeviceException(ErrorCode.OPERATION_CONFLICT, "Cannot unbind during unresolved work", false)
        }
        val controller = OperatorController(facade)
        controller.refreshStatus()

        controller.unbind()

        assertEquals(1, facade.unbindCalls)
        assertEquals("Unbind failed", controller.state.value.notice)
        assertEquals("operation_conflict: Cannot unbind during unresolved work", controller.state.value.error)
    }

    @Test
    fun `unbind is withheld for active work or unconfirmed release`() = runTest {
        val active = Operation(
            operationId = "active-operation", kind = OperationKind.RECHECK,
            state = OperationState.RUNNING, phase = OperationPhase.PREFLIGHT,
            clientId = "other", clientRequestId = "other-request",
            createdAt = "2026-12-24T00:00:00Z", updatedAt = "2026-12-24T00:00:00Z",
        )
        val facade = FakeOperatorFacade(status().copy(activeOperations = listOf(active)))
        val controller = OperatorController(facade)
        controller.refreshStatus()
        controller.unbind()
        assertEquals(0, facade.unbindCalls)
        assertEquals("Cannot unbind while an operation is active", controller.state.value.error)

        facade.currentStatus = status().copy(physicalConnection = PhysicalConnectionInfo(
            PhysicalConnectionState.RELEASE_UNCONFIRMED, 4,
        ))
        controller.refreshStatus()
        controller.unbind()
        assertEquals(0, facade.unbindCalls)
        assertEquals("Cannot unbind until physical release is confirmed", controller.state.value.error)
    }

    @Test
    fun `bind submission rejection is visible`() = runTest {
        val candidate = DiscoveryCandidate("candidate-opaque", "Kitchen grinder", "AA:BB:CC:DD:EE:FF")
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        val scan = launch { controller.discover() }
        runCurrent()
        facade.completeDiscovery(controller.state.value.operation!!.operationId, listOf(candidate))
        advanceUntilIdle()
        controller.selectCandidate(candidate)
        facade.submitError = DeviceException(ErrorCode.OPERATION_CONFLICT, "Discovery expired", false)

        controller.bindSelected()

        assertEquals("Bind failed", controller.state.value.notice)
        assertEquals("operation_conflict: Discovery expired", controller.state.value.error)
    }

    @Test
    fun `terminal bind failure shows its stable code and detail`() = runTest {
        val candidate = DiscoveryCandidate("candidate-opaque", "Kitchen grinder", "AA:BB:CC:DD:EE:FF")
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        val scan = launch { controller.discover() }
        runCurrent()
        facade.completeDiscovery(controller.state.value.operation!!.operationId, listOf(candidate))
        advanceUntilIdle()
        controller.selectCandidate(candidate)

        val binding = launch { controller.bindSelected() }
        runCurrent()
        val bindId = controller.state.value.operation!!.operationId
        facade.fail(bindId, GatewayError(ErrorCode.DEVICE_UNREACHABLE, "Could not connect", true, bindId))
        advanceUntilIdle()

        assertTrue(binding.isCompleted)
        assertEquals("Bind failed", controller.state.value.notice)
        assertEquals("device_unreachable: Could not connect", controller.state.value.error)
    }

    @Test
    fun `terminal discovery failure is not presented as zero candidates`() = runTest {
        val facade = FakeOperatorFacade(status())
        val controller = OperatorController(facade)
        val scan = launch { controller.discover() }
        runCurrent()
        val id = controller.state.value.operation!!.operationId

        facade.fail(id, GatewayError(ErrorCode.BLUETOOTH_UNAVAILABLE, "Bluetooth is unavailable", true, id))
        advanceUntilIdle()

        assertTrue(scan.isCompleted)
        assertEquals("Scan failed", controller.state.value.notice)
        assertEquals("bluetooth_unavailable: Bluetooth is unavailable", controller.state.value.error)
        assertEquals(false, controller.state.value.scanning)
        assertTrue(controller.state.value.candidates.isEmpty())
        assertNull(controller.state.value.discoveryOperationId)
    }

    @Test
    fun `discovery rejection is visible instead of disappearing`() = runTest {
        val facade = FakeOperatorFacade(status()).apply {
            submitError = DeviceException(ErrorCode.BLUETOOTH_UNAVAILABLE, "Bluetooth is unavailable", true)
        }
        val controller = OperatorController(facade)

        controller.discover()

        assertEquals("Scan failed", controller.state.value.notice)
        assertEquals("bluetooth_unavailable: Bluetooth is unavailable", controller.state.value.error)
        assertEquals(false, controller.state.value.scanning)
    }

    private fun diagnostics(enabled: Boolean) = DiagnosticsStatus(
        enabled = enabled,
        enabledAt = if (enabled) "2026-12-25T00:00:00Z" else null,
        recordingUntil = if (enabled) "2026-12-26T00:00:00Z" else null,
        storageState = DiagnosticStorageState.OK,
        eventCount = 0,
        retainedBytes = 0,
        oldestEventAt = null,
        newestEventAt = null,
        storageError = null,
    )

    private fun status(): GatewayStatus = GatewayStatus(
        service = ServiceInfo(ServiceState.RUNNING, "1.0.0"),
        binding = Binding(),
        physicalConnection = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, 0),
        activeOperations = emptyList(),
        ready = null,
        observation = Observation(),
        lastError = null,
    )

    private inner class FakeOperatorFacade(initialStatus: GatewayStatus) : OperatorFacade {
        var currentStatus = initialStatus
        var statusCalls = 0
        var statusError: Throwable? = null
        var submitError: Throwable? = null
        var unbindError: Throwable? = null
        var unbindCalls = 0
        var currentDiagnostics = diagnostics(false)
        val diagnosticEnableChanges = mutableListOf<Boolean>()
        var diagnosticClearCalls = 0
        var diagnosticExport = byteArrayOf()
        var diagnosticExportCalls = 0
        val requests = mutableListOf<CreateOperationRequest>()
        val operations = mutableMapOf<String, Operation>()

        override suspend fun status(): GatewayStatus {
            statusCalls += 1
            statusError?.let { throw it }
            return currentStatus
        }

        override suspend fun submit(request: CreateOperationRequest): Submission {
            submitError?.let { throw it }
            requests += request
            val operation = Operation(
                operationId = "operation-${requests.size}",
                kind = request.kind,
                state = com.yanglinkui.bochoy.grinder.core.gateway.OperationState.QUEUED,
                phase = com.yanglinkui.bochoy.grinder.core.gateway.OperationPhase.QUEUED,
                clientId = request.clientId,
                clientRequestId = request.clientRequestId,
                createdAt = "2026-12-24T00:00:00Z",
                updatedAt = "2026-12-24T00:00:00Z",
                parameters = request.parameters,
                parametersRevision = request.parametersRevision,
            )
            operations[operation.operationId] = operation
            return Submission(202, operation)
        }

        override suspend fun operation(id: String): Operation? = operations[id]

        override suspend fun diagnosticsStatus(): DiagnosticsStatus = currentDiagnostics

        override suspend fun setDiagnosticsEnabled(enabled: Boolean): DiagnosticsStatus {
            diagnosticEnableChanges += enabled
            currentDiagnostics = diagnostics(enabled)
            return currentDiagnostics
        }

        override suspend fun clearDiagnostics(): DiagnosticsStatus {
            diagnosticClearCalls++
            return currentDiagnostics
        }

        override suspend fun exportDiagnostics(): ByteArray {
            diagnosticExportCalls++
            return diagnosticExport
        }

        override suspend fun unbind(): GatewayStatus {
            unbindCalls += 1
            unbindError?.let { throw it }
            return currentStatus
        }

        fun succeedLoad(id: String, ready: ReadyRevision) {
            val existing = operations.getValue(id)
            operations[id] = existing.copy(
                state = OperationState.SUCCEEDED,
                phase = OperationPhase.COMPLETED,
                parametersRevision = ready.parametersRevision,
                result = JsonObject(mapOf("outcome" to JsonPrimitive("loaded"))),
            )
        }

        fun fail(id: String, error: GatewayError) {
            val existing = operations.getValue(id)
            operations[id] = existing.copy(
                state = OperationState.FAILED,
                phase = OperationPhase.COMPLETED,
                error = error,
            )
        }

        fun succeed(id: String, outcome: String) {
            val existing = operations.getValue(id)
            operations[id] = existing.copy(
                state = OperationState.SUCCEEDED,
                phase = OperationPhase.COMPLETED,
                result = JsonObject(mapOf("outcome" to JsonPrimitive(outcome))),
            )
        }

        fun completeDiscovery(id: String, candidates: List<DiscoveryCandidate>) {
            val existing = operations.getValue(id)
            operations[id] = existing.copy(
                state = OperationState.SUCCEEDED,
                phase = OperationPhase.COMPLETED,
                result = JsonObject(mapOf(
                    "outcome" to JsonPrimitive("discovered"),
                    "candidates" to Json.encodeToJsonElement(candidates),
                )),
            )
        }
    }
}
