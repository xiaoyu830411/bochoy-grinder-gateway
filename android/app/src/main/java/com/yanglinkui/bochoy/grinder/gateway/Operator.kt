package com.yanglinkui.bochoy.grinder.gateway

import com.yanglinkui.bochoy.grinder.core.gateway.CreateOperationRequest
import com.yanglinkui.bochoy.grinder.core.gateway.BindingState
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceException
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticsService
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticsStatus
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayRuntime
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayStatus
import com.yanglinkui.bochoy.grinder.core.gateway.Operation
import com.yanglinkui.bochoy.grinder.core.gateway.OperationKind
import com.yanglinkui.bochoy.grinder.core.gateway.OperationState
import com.yanglinkui.bochoy.grinder.core.gateway.Parameters
import com.yanglinkui.bochoy.grinder.core.gateway.Submission
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

/** The Activity's only gateway boundary; production delegates to the service-owned runtime. */
interface OperatorFacade {
    suspend fun status(): GatewayStatus
    suspend fun submit(request: CreateOperationRequest): Submission
    suspend fun operation(id: String): Operation?
    suspend fun unbind(): GatewayStatus
    suspend fun diagnosticsStatus(): DiagnosticsStatus
    suspend fun setDiagnosticsEnabled(enabled: Boolean): DiagnosticsStatus
    suspend fun clearDiagnostics(): DiagnosticsStatus
    suspend fun exportDiagnostics(): ByteArray
}

class RuntimeOperatorFacade(
    private val runtime: GatewayRuntime,
    private val diagnostics: DiagnosticsService,
) : OperatorFacade {
    override suspend fun status(): GatewayStatus = withContext(Dispatchers.IO) { runtime.status() }
    override suspend fun submit(request: CreateOperationRequest): Submission = withContext(Dispatchers.IO) { runtime.submit(request) }
    override suspend fun operation(id: String): Operation? = withContext(Dispatchers.IO) { runtime.operation(id) }
    override suspend fun unbind(): GatewayStatus = withContext(Dispatchers.IO) { runtime.unbind() }
    override suspend fun diagnosticsStatus(): DiagnosticsStatus = withContext(Dispatchers.IO) { diagnostics.status() }
    override suspend fun setDiagnosticsEnabled(enabled: Boolean): DiagnosticsStatus = withContext(Dispatchers.IO) {
        diagnostics.setEnabled(enabled)
    }
    override suspend fun clearDiagnostics(): DiagnosticsStatus = withContext(Dispatchers.IO) { diagnostics.clear() }
    override suspend fun exportDiagnostics(): ByteArray = withContext(Dispatchers.IO) { diagnostics.exportZip() }
}

data class SmartStartConfirmation(
    val displayName: String,
    val platformDeviceId: String?,
    val parametersRevision: String,
    val parameters: Parameters,
)

data class OperatorUiState(
    val status: GatewayStatus? = null,
    val scanning: Boolean = false,
    val candidates: List<DiscoveryCandidate> = emptyList(),
    val selectedCandidate: DiscoveryCandidate? = null,
    val discoveryOperationId: String? = null,
    val operation: Operation? = null,
    val notice: String? = null,
    val error: String? = null,
    val diagnostics: DiagnosticsStatus? = null,
    val diagnosticsClearRequested: Boolean = false,
)

class OperatorController(private val facade: OperatorFacade) {
    private val mutableState = MutableStateFlow(OperatorUiState())
    val state: StateFlow<OperatorUiState> = mutableState.asStateFlow()
    private val clientId = "android-ui-${UUID.randomUUID()}"

    suspend fun refreshStatus(): Boolean {
        return try {
            val status = facade.status()
            val trackedId = mutableState.value.operation?.takeIf { !it.state.isTerminal() }?.operationId
            val operationId = trackedId ?: status.activeOperations.firstOrNull()?.operationId
            val operation = operationId?.let { facade.operation(it) }
            mutableState.value = mutableState.value.copy(
                status = status,
                operation = operation ?: mutableState.value.operation ?: status.activeOperations.firstOrNull(),
            )
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(error = displayError(error))
            false
        }
    }

    suspend fun refreshDiagnostics() {
        try {
            mutableState.value = mutableState.value.copy(diagnostics = facade.diagnosticsStatus())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(error = displayError(error))
        }
    }

    suspend fun setDiagnosticsEnabled(enabled: Boolean) {
        try {
            mutableState.value = mutableState.value.copy(
                diagnostics = facade.setDiagnosticsEnabled(enabled),
                notice = if (enabled) "Passive diagnostics enabled for up to 24 hours" else "Passive diagnostics disabled; events retained",
                error = null,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Diagnostics update failed", error = displayError(error))
        }
    }

    fun requestDiagnosticsClear() {
        mutableState.value = mutableState.value.copy(diagnosticsClearRequested = true)
    }

    fun cancelDiagnosticsClear() {
        mutableState.value = mutableState.value.copy(diagnosticsClearRequested = false)
    }

    suspend fun confirmDiagnosticsClear() {
        if (!mutableState.value.diagnosticsClearRequested) return
        mutableState.value = mutableState.value.copy(diagnosticsClearRequested = false)
        try {
            mutableState.value = mutableState.value.copy(
                diagnostics = facade.clearDiagnostics(),
                notice = "Diagnostic events cleared; recording switch preserved",
                error = null,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Diagnostic clear failed", error = displayError(error))
        }
    }

    suspend fun exportDiagnostics(): ByteArray? {
        return try {
            facade.exportDiagnostics().also {
                mutableState.value = mutableState.value.copy(notice = "Diagnostic ZIP prepared for private staging", error = null)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Diagnostic export failed", error = displayError(error))
            null
        }
    }

    suspend fun discover() {
        mutableState.value = mutableState.value.copy(
            scanning = true, candidates = emptyList(), selectedCandidate = null, discoveryOperationId = null,
            notice = "Scanning for CRYSTAL candidates", error = null,
        )
        try {
            val accepted = facade.submit(CreateOperationRequest(clientId, UUID.randomUUID().toString(), OperationKind.DISCOVER))
            val terminal = track(accepted.operation)
            if (terminal.state != OperationState.SUCCEEDED) {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    scanning = false,
                    notice = "Scan failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Discovery did not succeed",
                )
                return
            }
            val candidates = terminal.result?.get("candidates")?.let {
                Json.decodeFromJsonElement<List<DiscoveryCandidate>>(it)
            }.orEmpty()
            mutableState.value = mutableState.value.copy(
                scanning = false,
                candidates = candidates,
                discoveryOperationId = terminal.operationId,
                notice = if (candidates.isEmpty()) "No CRYSTAL candidates found" else "Found ${candidates.size} candidate(s); select one to bind",
            )
            refreshStatus()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(scanning = false, notice = "Scan failed", error = displayError(error))
        }
    }

    fun selectCandidate(candidate: DiscoveryCandidate) {
        if (candidate in mutableState.value.candidates) {
            mutableState.value = mutableState.value.copy(selectedCandidate = candidate, notice = "Selected ${candidate.displayName}")
        }
    }

    suspend fun bindSelected() {
        val selected = mutableState.value.selectedCandidate ?: return
        val discoveryId = mutableState.value.discoveryOperationId ?: return
        try {
            val accepted = facade.submit(CreateOperationRequest(
                clientId = clientId,
                clientRequestId = UUID.randomUUID().toString(),
                kind = OperationKind.BIND,
                discoveryOperationId = discoveryId,
                candidateId = selected.candidateId,
            ))
            val terminal = track(accepted.operation)
            refreshStatus()
            if (terminal.state == OperationState.SUCCEEDED) {
                mutableState.value = mutableState.value.copy(notice = "Bound ${selected.displayName}", error = null)
            } else {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    notice = "Bind failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Bind did not succeed",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Bind failed", error = displayError(error))
        }
    }

    suspend fun stopGrinder() {
        mutableState.value = mutableState.value.copy(notice = "Stop grinder accepted; waiting for terminal result", error = null)
        try {
            val accepted = facade.submit(CreateOperationRequest(clientId, UUID.randomUUID().toString(), OperationKind.STOP))
            val terminal = track(accepted.operation)
            if (terminal.state == OperationState.SUCCEEDED) {
                mutableState.value = mutableState.value.copy(notice = "Grinder Stop succeeded", error = null)
            } else {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    notice = "Grinder Stop failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Grinder Stop did not succeed",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Grinder Stop failed", error = displayError(error))
        }
    }

    suspend fun prepareSmartStart(): SmartStartConfirmation? {
        if (!refreshStatus()) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable")
            return null
        }
        val status = mutableState.value.status!!
        val ready = status.ready
        if (ready == null) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable", error = "parameters_not_ready: No current Ready revision")
            return null
        }
        if (status.binding.state != BindingState.BOUND) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable", error = "not_bound: Bind a grinder before Smart Start")
            return null
        }
        mutableState.value = mutableState.value.copy(error = null)
        return SmartStartConfirmation(
            displayName = status.binding.displayName ?: "Bound grinder",
            platformDeviceId = status.binding.platformDeviceId,
            parametersRevision = ready.parametersRevision,
            parameters = ready.parameters,
        )
    }

    suspend fun confirmSmartStart(confirmation: SmartStartConfirmation) {
        if (!refreshStatus()) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable")
            return
        }
        val current = mutableState.value.status!!
        if (current.binding.state != BindingState.BOUND || current.binding.platformDeviceId != confirmation.platformDeviceId) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable", error = "not_bound: Confirm the currently bound grinder")
            return
        }
        val ready = current.ready
        if (ready == null) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start unavailable", error = "parameters_not_ready: No current Ready revision")
            return
        }
        if (ready.parametersRevision != confirmation.parametersRevision) {
            mutableState.value = mutableState.value.copy(
                notice = "Smart Start unavailable",
                error = "stale_parameters: Ready revision changed; confirm the current target again",
            )
            return
        }
        mutableState.value = mutableState.value.copy(notice = "Smart Start accepted; waiting for terminal result", error = null)
        try {
            val accepted = facade.submit(CreateOperationRequest(
                clientId, UUID.randomUUID().toString(), OperationKind.SMART_START,
                parametersRevision = confirmation.parametersRevision,
            ))
            val terminal = track(accepted.operation)
            refreshStatus()
            if (terminal.state == OperationState.SUCCEEDED) {
                mutableState.value = mutableState.value.copy(notice = "Smart Start completed after confirmed return to idle", error = null)
            } else {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    notice = "Smart Start failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Smart Start did not succeed",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Smart Start failed", error = displayError(error))
        }
    }

    suspend fun loadParameters(target: String, motor: String, feed: String) {
        val targetValue = target.toIntOrNull()
        val motorValue = motor.toIntOrNull()
        val feedValue = feed.toIntOrNull()
        val problem = when {
            targetValue == null || targetValue !in 0..1500 -> "Target grind must be an integer from 0 to 1500"
            motorValue == null || motorValue !in 0..1500 -> "Motor setting must be an integer from 0 to 1500"
            feedValue == null || feedValue !in 0..150 -> "Feed setting must be an integer from 0 to 150"
            else -> null
        }
        if (problem != null) {
            mutableState.value = mutableState.value.copy(notice = "Parameters not submitted", error = problem)
            return
        }
        val parameters = Parameters(targetValue!!, motorValue!!, feedValue!!)
        mutableState.value = mutableState.value.copy(notice = "Parameter load accepted; waiting for terminal result", error = null)
        try {
            val accepted = facade.submit(CreateOperationRequest(
                clientId, UUID.randomUUID().toString(), OperationKind.LOAD_PARAMETERS, parameters = parameters,
            ))
            val terminal = track(accepted.operation)
            refreshStatus()
            if (terminal.state == OperationState.SUCCEEDED) {
                val revision = terminal.parametersRevision ?: mutableState.value.status?.ready?.parametersRevision ?: "unavailable"
                mutableState.value = mutableState.value.copy(notice = "Parameters synchronized; Ready revision $revision", error = null)
            } else {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    notice = "Parameter load failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Parameter load did not succeed",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Parameter load failed", error = displayError(error))
        }
    }

    suspend fun recheck() {
        mutableState.value = mutableState.value.copy(notice = "Connection test accepted; waiting for terminal result", error = null)
        try {
            val accepted = facade.submit(CreateOperationRequest(clientId, UUID.randomUUID().toString(), OperationKind.RECHECK))
            val terminal = track(accepted.operation)
            refreshStatus()
            if (terminal.state == OperationState.SUCCEEDED) {
                mutableState.value = mutableState.value.copy(notice = "Connection test succeeded", error = null)
            } else {
                val failure = terminal.error
                mutableState.value = mutableState.value.copy(
                    notice = "Connection test failed",
                    error = failure?.let { "${it.code.wireValue}: ${it.message}" } ?: "Connection test did not succeed",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Connection test failed", error = displayError(error))
        }
    }

    suspend fun unbind() {
        try {
            val status = mutableState.value.status ?: facade.status().also { refreshed ->
                mutableState.value = mutableState.value.copy(status = refreshed)
            }
            if (status.activeOperations.isNotEmpty()) {
                mutableState.value = mutableState.value.copy(notice = "Unbind failed", error = "Cannot unbind while an operation is active")
                return
            }
            if (status.physicalConnection.state != com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionState.DISCONNECTED) {
                mutableState.value = mutableState.value.copy(notice = "Unbind failed", error = "Cannot unbind until physical release is confirmed")
                return
            }
            val updated = facade.unbind()
            mutableState.value = mutableState.value.copy(
                status = updated, selectedCandidate = null, notice = "Binding cleared", error = null,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            mutableState.value = mutableState.value.copy(notice = "Unbind failed", error = displayError(error))
        }
    }

    private fun displayError(error: Throwable): String = if (error is DeviceException) {
        "${error.code.wireValue}: ${error.message}"
    } else {
        "internal_error: Operation failed"
    }

    private suspend fun track(accepted: Operation): Operation {
        mutableState.value = mutableState.value.copy(operation = accepted)
        var current = accepted
        while (!current.state.isTerminal()) {
            delay(100)
            current = facade.operation(current.operationId) ?: current
            mutableState.value = mutableState.value.copy(operation = current)
        }
        return current
    }
}
