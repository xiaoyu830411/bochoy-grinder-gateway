package com.yanglinkui.bochoy.grinder.core.gateway

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json

class PersistenceException(message: String, cause: Throwable? = null) : Exception(message, cause)

interface GatewayStore {
    fun read(): PersistedGateway
    fun transaction(transform: (PersistedGateway) -> PersistedGateway): PersistedGateway
}

class InMemoryGatewayStore(initial: PersistedGateway = PersistedGateway()) : GatewayStore {
    private val lock = Any()
    private var state = initial
    override fun read(): PersistedGateway = synchronized(lock) { state }
    override fun transaction(transform: (PersistedGateway) -> PersistedGateway): PersistedGateway = synchronized(lock) {
        transform(state).also { state = it }
    }
}

/** Atomic JSON-file store for operations, revisions, binding and recovery metadata. */
class FileGatewayStore(private val file: File) : GatewayStore {
    private val json = Json { prettyPrint = false; encodeDefaults = true }
    private val lock = Any()
    private var state: PersistedGateway = readInitial()

    private fun readInitial(): PersistedGateway {
        if (!file.exists()) return PersistedGateway()
        if (!file.isFile) return PersistedGateway()
        return try {
            json.decodeFromString(PersistedGateway.serializer(), file.readText(Charsets.UTF_8))
        } catch (error: Throwable) {
            throw PersistenceException("Cannot load gateway state", error)
        }
    }

    override fun read(): PersistedGateway = synchronized(lock) { state }

    override fun transaction(transform: (PersistedGateway) -> PersistedGateway): PersistedGateway = synchronized(lock) {
        val updated = transform(state)
        val parent = file.absoluteFile.parentFile
            ?: throw PersistenceException("Gateway state has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) throw PersistenceException("Cannot create gateway state directory")
        val temporary = File(parent, "${file.name}.tmp")
        try {
            FileOutputStream(temporary, false).use { output ->
                output.write(json.encodeToString(PersistedGateway.serializer(), updated).toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            state = updated
            updated
        } catch (error: Throwable) {
            temporary.delete()
            throw if (error is PersistenceException) error else PersistenceException("Cannot commit gateway state", error)
        }
    }
}

fun GatewayStore.recoverAfterRestart() {
    transaction { state ->
        state.copy(operations = state.operations.map { stored ->
            val operation = stored.operation
            when {
                operation.state.isTerminal() -> stored
                stored.writeIntentRegistered -> stored.copy(operation = operation.copy(
                    state = OperationState.RUNNING,
                    phase = OperationPhase.RECOVERING,
                    error = GatewayError(ErrorCode.WRITE_UNKNOWN, "Restart requires read-only recovery", true, operation.operationId),
                ))
                else -> stored.copy(operation = operation.copy(
                    state = OperationState.CANCELLED,
                    phase = OperationPhase.COMPLETED,
                    completedAt = operation.updatedAt,
                    error = GatewayError(ErrorCode.NOT_EXECUTED_REQUIRES_RETRY, "Operation was not executed; submit a new explicit request", true, operation.operationId),
                ))
            }
        })
    }
}

fun GatewayStore.trimTerminalOperations() {
    transaction { state ->
        val retainedTerminalIds = state.operations.filter { it.operation.state.isTerminal() }
            .takeLast(100).mapTo(mutableSetOf()) { it.operation.operationId }
        // Retention must not reorder operations: status derives the latest result from this chronology.
        state.copy(operations = state.operations.filter {
            !it.operation.state.isTerminal() || it.operation.operationId in retainedTerminalIds
        })
    }
}
