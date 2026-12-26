package com.yanglinkui.bochoy.grinder.core.gateway

import java.io.File
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistenceTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun operation(
        id: String,
        state: OperationState = OperationState.QUEUED,
        phase: OperationPhase = OperationPhase.QUEUED,
    ) = Operation(
        operationId = id,
        kind = OperationKind.LOAD_PARAMETERS,
        state = state,
        phase = phase,
        clientId = "client-a",
        clientRequestId = "request-$id",
        createdAt = "2026-12-23T00:00:00Z",
        updatedAt = "2026-12-23T00:00:00Z",
        parameters = Parameters(830, 1200, 100),
    )

    private fun stored(id: String, writeIntent: Boolean = false) = StoredOperation(
        operation = operation(id),
        requestFingerprint = "fingerprint-$id",
        writeIntentRegistered = writeIntent,
    )

    @Test
    fun `file transaction is durable across independent repository instances`() {
        val file = File(temporary.root, "gateway.json")
        val first = FileGatewayStore(file)
        first.transaction { state ->
            state.copy(
                operations = listOf(stored("operation-1")),
                ready = ReadyRevision("revision-1", Parameters(830, 1200, 100), "2026-12-23T00:00:00Z"),
                binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB"),
            )
        }
        val reopened = FileGatewayStore(file)
        assertEquals("operation-1", reopened.read().operations.single().operation.operationId)
        assertEquals("revision-1", reopened.read().ready?.parametersRevision)
        assertEquals("AA:BB", reopened.read().binding.platformDeviceId)
    }

    @Test
    fun `restart cancels only work known not to have registered write intent`() {
        val store = FileGatewayStore(File(temporary.root, "restart.json"))
        store.transaction { it.copy(operations = listOf(stored("never-written"), stored("write-unknown", writeIntent = true))) }
        store.recoverAfterRestart()
        val recovered = store.read().operations.associateBy { it.operation.operationId }
        assertEquals(OperationState.CANCELLED, recovered.getValue("never-written").operation.state)
        assertEquals(ErrorCode.NOT_EXECUTED_REQUIRES_RETRY, recovered.getValue("never-written").operation.error?.code)
        assertEquals(OperationState.RUNNING, recovered.getValue("write-unknown").operation.state)
        assertEquals(OperationPhase.RECOVERING, recovered.getValue("write-unknown").operation.phase)
        assertTrue(recovered.getValue("write-unknown").writeIntentRegistered)
    }

    @Test
    fun `terminal retention keeps one hundred newest and all unresolved operations`() {
        val store = FileGatewayStore(File(temporary.root, "retention.json"))
        val terminal = (1..105).map { index ->
            StoredOperation(operation("terminal-$index", OperationState.SUCCEEDED, OperationPhase.COMPLETED), "fp-$index")
        }
        store.transaction { it.copy(operations = terminal + stored("active")) }
        store.trimTerminalOperations()
        val operations = store.read().operations
        assertEquals(101, operations.size)
        assertNull(operations.firstOrNull { it.operation.operationId == "terminal-1" })
        assertNotNull(operations.firstOrNull { it.operation.operationId == "terminal-6" })
        assertNotNull(operations.firstOrNull { it.operation.operationId == "active" })
    }

    @Test
    fun `failed disk commit is reported instead of acknowledging new state`() {
        val directoryAsFile = temporary.newFolder("not-a-state-file")
        val store = FileGatewayStore(directoryAsFile)
        try {
            store.transaction { it.copy(operations = listOf(stored("must-not-accept"))) }
            fail("expected persistence failure")
        } catch (_: PersistenceException) {
        }
        assertTrue(store.read().operations.isEmpty())
    }
}
