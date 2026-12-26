package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticSink
import com.yanglinkui.bochoy.grinder.core.ble.NoOpDiagnosticSink
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

interface DeviceDiscovery {
    suspend fun discover(): List<DiscoveryCandidate>
    suspend fun discover(operationId: String): List<DiscoveryCandidate> = discover()
}

data class Submission(val httpStatus: Int, val operation: Operation)

class GatewayRuntime(
    private val scope: CoroutineScope,
    private val store: GatewayStore,
    private val device: DeviceCore,
    private val discovery: DeviceDiscovery,
    private val diagnostics: DiagnosticSink = NoOpDiagnosticSink,
    private val monotonicNanos: () -> Long = System::nanoTime,
) {
    private val submissionLock = Any()
    private val ordinaryExecution = Mutex()
    private val lifecycleExecution = Mutex()
    private val jobs = mutableMapOf<String, Job>()
    private val monotonicStarts = ConcurrentHashMap<String, Long>()
    @Volatile private var accepting = true
    @Volatile private var stopping = false
    private val json = Json { encodeDefaults = true }

    init {
        store.recoverAfterRestart()
        scheduleRecoveries()
    }

    /** Reopens submission after a service restart and schedules only persisted read-only recovery. */
    fun start() {
        synchronized(submissionLock) {
            accepting = true
            stopping = false
        }
        scheduleRecoveries()
    }

    /** Stops admission, joins device work (including release), and retains uncertain writes for recovery. */
    suspend fun shutdown() = lifecycleExecution.withLock {
        val active = synchronized(submissionLock) {
            accepting = false
            stopping = true
            jobs.values.toList()
        }
        active.forEach { it.cancel() }
        active.joinAll()
        store.recoverAfterRestart()
        stopping = false
    }

    private fun scheduleRecoveries() {
        val pending = synchronized(submissionLock) {
            store.read().operations.filter {
                it.operation.state == OperationState.RUNNING && it.operation.phase == OperationPhase.RECOVERING && !jobs.containsKey(it.operation.operationId)
            }
        }
        pending.forEach { stored ->
            val id = stored.operation.operationId
            val job = scope.launch {
                try {
                    ordinaryExecution.withLock { complete(id, device.recover(stored)) }
                } catch (error: Throwable) {
                    fail(id, error)
                } finally {
                    synchronized(submissionLock) { jobs.remove(id) }
                }
            }
            synchronized(submissionLock) { jobs[id] = job }
        }
    }

    fun submit(request: CreateOperationRequest): Submission {
        val problems = request.validate()
        if (problems.isNotEmpty()) throw DeviceException(ErrorCode.INVALID_REQUEST, problems.joinToString(), false)
        synchronized(submissionLock) {
            if (!accepting) throw DeviceException(ErrorCode.OPERATION_CONFLICT, "Gateway service is stopped", true)
            val state = store.read()
            val fingerprint = json.encodeToString(CreateOperationRequest.serializer(), request)
            val duplicate = state.operations.firstOrNull { stored ->
                (stored.operation.clientId == request.clientId && stored.operation.clientRequestId == request.clientRequestId) ||
                    stored.requestKeys.any { it.clientId == request.clientId && it.clientRequestId == request.clientRequestId }
            }
            if (duplicate != null) {
                val originalFingerprint = if (duplicate.operation.clientId == request.clientId &&
                    duplicate.operation.clientRequestId == request.clientRequestId
                ) duplicate.requestFingerprint else duplicate.requestKeys.first {
                    it.clientId == request.clientId && it.clientRequestId == request.clientRequestId
                }.requestFingerprint
                if (originalFingerprint != fingerprint) {
                    throw DeviceException(ErrorCode.REQUEST_ID_CONFLICT, "Request identity already has a different payload", false)
                }
                return Submission(200, duplicate.operation)
            }
            fun checkReady(current: PersistedGateway) {
                if (request.kind != OperationKind.SMART_START) return
                val ready = current.ready ?: throw DeviceException(
                    ErrorCode.PARAMETERS_NOT_READY, "No verified parameter revision", true,
                )
                if (ready.parametersRevision != request.parametersRevision) throw DeviceException(
                    ErrorCode.STALE_PARAMETERS, "Parameter revision is stale", true,
                )
            }
            fun checkBind(current: PersistedGateway) {
                if (request.kind != OperationKind.BIND) return
                val discoveryOperation = current.operations.firstOrNull {
                    it.operation.operationId == request.discoveryOperationId &&
                        it.operation.kind == OperationKind.DISCOVER && it.operation.state == OperationState.SUCCEEDED
                } ?: throw DeviceException(ErrorCode.INVALID_REQUEST, "Discovery operation is not successfully completed", false)
                val record = current.discoveries.firstOrNull {
                    it.discoveryOperationId == discoveryOperation.operation.operationId
                } ?: throw DeviceException(ErrorCode.INVALID_REQUEST, "Discovery results are unavailable", false)
                if (record.candidates.none { it.candidateId == request.candidateId }) throw DeviceException(
                    ErrorCode.INVALID_REQUEST, "Candidate was not issued by this discovery", false,
                )
            }
            checkReady(state)
            checkBind(state)
            if (request.kind == OperationKind.STOP) {
                state.operations.firstOrNull { it.operation.kind == OperationKind.STOP && !it.operation.state.isTerminal() }?.let { existing ->
                    val updated = store.transaction { current ->
                        current.copy(operations = current.operations.map { stored ->
                            if (stored.operation.operationId == existing.operation.operationId) stored.copy(
                                requestKeys = stored.requestKeys + StoredRequestKey(
                                    request.clientId, request.clientRequestId, fingerprint,
                                ),
                            ) else stored
                        })
                    }
                    return Submission(200, updated.operations.first {
                        it.operation.operationId == existing.operation.operationId
                    }.operation)
                }
            }
            if (request.kind != OperationKind.STOP && state.operations.any {
                    !it.operation.state.isTerminal() && it.operation.clientId != request.clientId
                }) {
                throw DeviceException(ErrorCode.OPERATION_CONFLICT, "Another client has unresolved work", false)
            }
            val now = Instant.now().toString()
            val operation = Operation(
                operationId = UUID.randomUUID().toString(), kind = request.kind,
                state = OperationState.QUEUED, phase = OperationPhase.QUEUED,
                clientId = request.clientId, clientRequestId = request.clientRequestId,
                createdAt = now, updatedAt = now,
                parameters = request.parameters ?: request.expectedParameters ?: state.ready?.parameters,
                parametersRevision = request.parametersRevision,
            )
            val toPreempt = if (request.kind == OperationKind.STOP) state.operations.filter { stored ->
                !stored.operation.state.isTerminal() && stored.operation.kind != OperationKind.STOP &&
                    (stored.operation.state == OperationState.QUEUED || !stored.writeIntentRegistered || stored.confirmedGrinding)
            } else emptyList()
            val cooperativeStopIds = if (request.kind == OperationKind.STOP) state.operations.filter { stored ->
                stored.operation.kind == OperationKind.LOAD_PARAMETERS && stored.operation.state == OperationState.RUNNING &&
                    stored.writeIntentRegistered && !stored.confirmedGrinding
            }.mapTo(mutableSetOf()) { it.operation.operationId } else emptySet()
            val immediatePreempt = toPreempt.filter { it.operation.state == OperationState.QUEUED || !it.writeIntentRegistered }
            val deferredPreempt = toPreempt.filterNot { immediatePreempt.contains(it) }.map { it.operation.operationId }
            store.transaction { current ->
                checkReady(current)
                checkBind(current)
                val pending = if (request.kind == OperationKind.LOAD_PARAMETERS) current.operations.map { stored ->
                    if (stored.operation.state == OperationState.QUEUED &&
                        stored.operation.clientId == request.clientId && stored.operation.kind == OperationKind.LOAD_PARAMETERS
                    ) stored.copy(operation = stored.operation.copy(
                        state = OperationState.SUPERSEDED, phase = OperationPhase.COMPLETED,
                        updatedAt = now, completedAt = now,
                    )) else stored
                } else current.operations
                val remaining = pending.map { stored ->
                    if (immediatePreempt.any { it.operation.operationId == stored.operation.operationId }) stored.copy(
                        operation = stored.operation.copy(
                            state = OperationState.CANCELLED, phase = OperationPhase.COMPLETED,
                            updatedAt = now, completedAt = now,
                            error = GatewayError(ErrorCode.CANCELLED_BY_STOP, "Cancelled by Stop", false, stored.operation.operationId),
                        ),
                    ) else stored
                }
                val cooperativelyStopped = remaining.map { stored ->
                    if (stored.operation.operationId in cooperativeStopIds && stored.operation.state == OperationState.RUNNING) {
                        stored.copy(stopRequested = true)
                    } else stored
                }
                current.copy(
                    operations = cooperativelyStopped + StoredOperation(
                        operation = operation,
                        requestFingerprint = fingerprint,
                        request = request,
                    ),
                    ready = if (cooperativeStopIds.isEmpty()) current.ready else null,
                )
            }
            immediatePreempt.forEach { jobs[it.operation.operationId]?.cancel() }
            recordOperation(operation.operationId, operation.kind, "operationAccepted", OperationPhase.QUEUED)
            val job = scope.launch {
                try { execute(operation.operationId, deferredPreempt) } finally {
                    synchronized(submissionLock) { jobs.remove(operation.operationId) }
                }
            }
            jobs[operation.operationId] = job
            return Submission(202, operation)
        }
    }

    fun operation(id: String): Operation? = store.read().operations.firstOrNull { it.operation.operationId == id }?.operation

    fun unbind(): GatewayStatus = synchronized(submissionLock) {
        if (store.read().operations.any { !it.operation.state.isTerminal() }) {
            throw DeviceException(ErrorCode.OPERATION_CONFLICT, "Cannot unbind during unresolved work", false)
        }
        store.transaction { it.copy(binding = Binding(), ready = null) }
        status()
    }

    fun status(): GatewayStatus {
        val state = store.read()
        return GatewayStatus(
            service = ServiceInfo(if (accepting) ServiceState.RUNNING else ServiceState.DEGRADED, "1.0.0"),
            binding = state.binding,
            physicalConnection = device.physicalConnection.value,
            activeOperations = state.operations.map { it.operation }.filterNot { it.state.isTerminal() },
            ready = state.ready,
            observation = device.observation.value,
            lastError = state.operations.map { it.operation }.lastOrNull {
                it.state == OperationState.SUCCEEDED || it.state == OperationState.FAILED || it.state == OperationState.CANCELLED
            }?.error,
        )
    }

    private suspend fun execute(id: String, preemptAfterLease: List<String> = emptyList()) {
        val kind = store.read().operations.firstOrNull { it.operation.operationId == id }?.operation?.kind ?: return
        if (kind == OperationKind.STOP) executeClaimed(id, preemptAfterLease)
        else ordinaryExecution.withLock { executeClaimed(id) }
    }

    private suspend fun executeClaimed(id: String, preemptAfterLease: List<String> = emptyList()) {
        val startedAt = Instant.now().toString()
        val stored = synchronized(submissionLock) {
            val candidate = store.read().operations.firstOrNull { it.operation.operationId == id }
            if (candidate?.operation?.state != OperationState.QUEUED) null
            else store.transaction { state -> state.update(id) { copy(
                state = OperationState.RUNNING, phase = OperationPhase.PREFLIGHT,
                startedAt = startedAt, updatedAt = startedAt,
            ) } }.operations.first { it.operation.operationId == id }
        } ?: return
        recordOperation(id, stored.operation.kind, "operationStarted", OperationPhase.PREFLIGHT)
        try {
            val result = when (stored.request?.kind) {
                OperationKind.LOAD_PARAMETERS -> device.loadParameters(stored.request.parameters!!, id)
                OperationKind.DISCOVER -> {
                    val candidates = discovery.discover(id)
                    store.transaction { state -> state.copy(discoveries = state.discoveries + DiscoveryRecord(id, candidates)) }
                    DeviceResult(
                        device.observation.value, outcome = "discovered",
                        details = JsonObject(mapOf("candidates" to JsonArray(candidates.map {
                            json.encodeToJsonElement(DiscoveryCandidate.serializer(), it)
                        }))),
                    )
                }
                OperationKind.SMART_START -> device.smartStart(stored.request.parametersRevision!!, id)
                OperationKind.STOP -> device.stop(id) { preemptConfirmedGrinding(preemptAfterLease) }
                OperationKind.RECHECK -> device.recheck(stored.request.expectedParameters, id)
                OperationKind.BIND -> bind(stored.request)
                else -> throw DeviceException(ErrorCode.INTERNAL_ERROR, "Operation executor is unavailable", false)
            }
            complete(id, result)
        } catch (error: Throwable) {
            fail(id, error)
        }
    }

    private fun bind(request: CreateOperationRequest): DeviceResult {
        val state = store.read()
        val discoveryOperation = state.operations.firstOrNull {
            it.operation.operationId == request.discoveryOperationId &&
                it.operation.kind == OperationKind.DISCOVER && it.operation.state == OperationState.SUCCEEDED
        } ?: throw DeviceException(ErrorCode.INVALID_REQUEST, "Discovery operation is not successfully completed", false)
        val record = state.discoveries.firstOrNull { it.discoveryOperationId == discoveryOperation.operation.operationId }
            ?: throw DeviceException(ErrorCode.INVALID_REQUEST, "Discovery results are unavailable", false)
        val candidate = record.candidates.firstOrNull { it.candidateId == request.candidateId }
            ?: throw DeviceException(ErrorCode.INVALID_REQUEST, "Candidate was not issued by this discovery", false)
        store.transaction { it.copy(binding = Binding(BindingState.BOUND, candidate.displayName, candidate.platformDeviceId), ready = null) }
        return DeviceResult(device.observation.value, outcome = "bound")
    }

    private fun preemptConfirmedGrinding(ids: List<String>) {
        val now = Instant.now().toString()
        val cancelledJobs = synchronized(submissionLock) {
            store.transaction { current ->
                current.copy(operations = current.operations.map { stored ->
                    if (stored.operation.operationId in ids && stored.operation.state == OperationState.RUNNING) stored.copy(
                        operation = stored.operation.copy(
                            state = OperationState.CANCELLED, phase = OperationPhase.COMPLETED,
                            updatedAt = now, completedAt = now,
                            error = GatewayError(ErrorCode.CANCELLED_BY_STOP, "Cancelled by Stop", false, stored.operation.operationId),
                        ),
                    ) else stored
                })
            }
            ids.mapNotNull { jobs[it] }
        }
        cancelledJobs.forEach { it.cancel() }
    }

    private fun complete(id: String, result: DeviceResult) {
        val now = Instant.now().toString()
        store.transaction { state ->
            val stored = state.operations.firstOrNull { it.operation.operationId == id }
            if (stored?.operation?.state != OperationState.RUNNING) state
            else if (stored.stopRequested) state.update(id) { copy(
                state = OperationState.CANCELLED, phase = OperationPhase.COMPLETED,
                updatedAt = now, completedAt = now,
                error = GatewayError(ErrorCode.CANCELLED_BY_STOP, "Cancelled by Stop", false, id),
            ) }.copy(ready = null)
            else state.update(id) { copy(
                state = OperationState.SUCCEEDED, phase = OperationPhase.COMPLETED,
                updatedAt = now, completedAt = now,
                parametersRevision = parametersRevision ?: result.ready?.parametersRevision,
                result = JsonObject(mapOf("outcome" to JsonPrimitive(result.outcome)) + result.details),
                error = null,
            ) }
        }
        store.trimTerminalOperations()
        store.read().operations.firstOrNull { it.operation.operationId == id }?.operation?.let { terminal ->
            recordOperation(id, terminal.kind, "operationCompleted", terminal.phase, terminal, result.outcome)
        }
    }

    private fun fail(id: String, throwable: Throwable) {
        val now = Instant.now().toString()
        val deviceError = throwable as? DeviceException
        val code = if (throwable is CancellationException) {
            if (stopping) ErrorCode.NOT_EXECUTED_REQUIRES_RETRY else ErrorCode.CANCELLED_BY_STOP
        } else deviceError?.code ?: ErrorCode.INTERNAL_ERROR
        val state = if (code == ErrorCode.CANCELLED_BY_STOP || code == ErrorCode.NOT_EXECUTED_REQUIRES_RETRY) OperationState.CANCELLED else OperationState.FAILED
        store.transaction { current ->
            val stored = current.operations.firstOrNull { it.operation.operationId == id }
            if (stored?.operation?.state != OperationState.RUNNING) current
            else if (stopping && stored.writeIntentRegistered) current
            else current.update(id) { copy(
            state = state, phase = OperationPhase.COMPLETED, updatedAt = now, completedAt = now,
            error = GatewayError(code, deviceError?.message ?: "Operation failed", deviceError?.retryable ?: false, id),
        ) } }
        store.trimTerminalOperations()
        store.read().operations.firstOrNull { it.operation.operationId == id }?.operation?.let { terminal ->
            recordOperation(id, terminal.kind, "operationFailed", terminal.phase, terminal, code.wireValue, DiagnosticLevel.ERROR)
        }
    }

    private fun recordOperation(
        id: String,
        kind: OperationKind,
        event: String,
        phase: OperationPhase,
        operation: Operation? = null,
        outcome: String? = null,
        level: DiagnosticLevel = DiagnosticLevel.INFO,
    ) {
        if (event == "operationStarted") monotonicStarts[id] = monotonicNanos()
        val elapsed = monotonicStarts[id]?.let { started ->
            ((monotonicNanos() - started) / 1_000_000L).coerceAtLeast(0L)
        }
        val clientRequestId = operation?.clientRequestId ?: store.read().operations.firstOrNull {
            it.operation.operationId == id
        }?.operation?.clientRequestId
        runCatching {
            diagnostics.record(DiagnosticObservation(
                level = level,
                category = DiagnosticCategory.OPERATION,
                event = event,
                operationId = id,
                elapsedMillis = elapsed,
                details = buildJsonObject {
                    put("kind", kind.name.lowercase())
                    clientRequestId?.let { put("clientRequestId", it) }
                    put("phase", phase.name.lowercase())
                    operation?.state?.let { put("state", it.name.lowercase()) }
                    outcome?.let { put("outcome", it) }
                },
            ))
        }
        if (event == "operationCompleted" || event == "operationFailed") monotonicStarts.remove(id)
    }

    private fun PersistedGateway.update(id: String, transform: Operation.() -> Operation): PersistedGateway = copy(
        operations = operations.map { if (it.operation.operationId == id) it.copy(operation = it.operation.transform()) else it },
    )
}
