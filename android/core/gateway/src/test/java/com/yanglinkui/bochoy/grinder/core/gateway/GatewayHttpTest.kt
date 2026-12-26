package com.yanglinkui.bochoy.grinder.core.gateway

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GatewayHttpTest {
    private val json = Json

    private class TogglePersistenceStore : GatewayStore {
        private val delegate = InMemoryGatewayStore()
        var failWrites = false
        override fun read(): PersistedGateway = delegate.read()
        override fun transaction(transform: (PersistedGateway) -> PersistedGateway): PersistedGateway {
            if (failWrites) throw PersistenceException("Injected durable write failure")
            return delegate.transaction(transform)
        }
    }

    private class Fixture(scope: CoroutineScope, val store: GatewayStore = InMemoryGatewayStore()) {
        val generations = ConnectionGenerations()
        val core = DeviceCore(object : PhysicalConnector {
            override suspend fun connect(platformDeviceId: String): PhysicalConnection =
                throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "No test peripheral", true)
        }, store, generations)
        val runtime = GatewayRuntime(scope, store, core, object : DeviceDiscovery {
            override suspend fun discover(): List<DiscoveryCandidate> = listOf(
                DiscoveryCandidate("candidate-1", "CRYSTAL Test", "emulated-platform-id"),
            )
        })
        val credentials = InMemoryGatewayCredentials("test-token-with-at-least-32-characters-123456789")
        val server = GatewayHttpServer(runtime, credentials, port = 0)
    }

    @Test
    fun `all routes enforce Bearer auth and expose stable contract JSON`() = runTest {
        val fixture = Fixture(backgroundScope)
        val defaultServer = GatewayHttpServer(fixture.runtime, fixture.credentials)
        assertEquals("127.0.0.1", defaultServer.host)
        assertEquals(18080, defaultServer.port)
        val port = fixture.server.start()
        val client = HttpClient(CIO)
        try {
            val base = "http://127.0.0.1:$port"
            val health = client.get("$base/health")
            assertEquals(HttpStatusCode.OK, health.status)
            assertEquals(setOf("contractVersion", "state"), json.parseToJsonElement(health.bodyAsText()).jsonObject.keys)
            assertEquals("running", json.parseToJsonElement(health.bodyAsText()).jsonObject.getValue("state").jsonPrimitive.content)

            val unauthorized = client.get("$base/v1/status")
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
            assertEquals("unauthorized", json.parseToJsonElement(unauthorized.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse(json.parseToJsonElement(unauthorized.bodyAsText()).jsonObject.getValue("retryable").jsonPrimitive.content.toBooleanStrict())

            val status = client.get("$base/v1/status") { header("Authorization", "Bearer ${fixture.credentials.currentToken()}") }
            assertEquals(HttpStatusCode.OK, status.status)
            assertEquals(1, json.parseToJsonElement(status.bodyAsText()).jsonObject.getValue("contractVersion").jsonPrimitive.content.toInt())

            val malformed = client.post("$base/v1/operations") {
                header("Authorization", "Bearer ${fixture.credentials.currentToken()}")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, malformed.status)
            assertEquals("invalid_request", json.parseToJsonElement(malformed.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)

            val missing = client.get("$base/v1/operations/not-present") { header("Authorization", "Bearer ${fixture.credentials.currentToken()}") }
            assertEquals(HttpStatusCode.NotFound, missing.status)
            assertEquals("not_found", json.parseToJsonElement(missing.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)

            val rotated = client.post("$base/v1/credential/rotate") { header("Authorization", "Bearer ${fixture.credentials.currentToken()}") }
            assertEquals(HttpStatusCode.OK, rotated.status)
            val newToken = json.parseToJsonElement(rotated.bodyAsText()).jsonObject.getValue("token").jsonPrimitive.content
            assertTrue(newToken.length >= 32)
            assertFalse(newToken.contains("test-token"))
            assertEquals(HttpStatusCode.Unauthorized, client.get("$base/v1/status").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("$base/v1/status") { header("Authorization", "Bearer test-token-with-at-least-32-characters-123456789") }.status)
            assertEquals(HttpStatusCode.OK, client.get("$base/v1/status") { header("Authorization", "Bearer $newToken") }.status)

            val unbound = client.delete("$base/v1/binding") { header("Authorization", "Bearer $newToken") }
            assertEquals(HttpStatusCode.OK, unbound.status)
            assertEquals("unbound", json.parseToJsonElement(unbound.bodyAsText()).jsonObject.getValue("binding").jsonObject.getValue("state").jsonPrimitive.content)
        } finally {
            client.close()
            fixture.server.stop()
        }
    }

    @Test
    fun `transport errors contain required retryability and preserve runtime retryability`() = runBlocking {
        val fixtureScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fixture = Fixture(fixtureScope)
        fixture.runtime.shutdown()
        val port = fixture.server.start()
        val client = HttpClient(CIO)
        try {
            val base = "http://127.0.0.1:$port"
            val unauthorized = client.get("$base/v1/status")
            assertFalse(json.parseToJsonElement(unauthorized.bodyAsText()).jsonObject.getValue("retryable").jsonPrimitive.content.toBooleanStrict())
            val stopped = client.post("$base/v1/operations") {
                header("Authorization", "Bearer ${fixture.credentials.currentToken()}")
                contentType(ContentType.Application.Json)
                setBody("""{"clientId":"http-client","clientRequestId":"after-stop","kind":"stop"}""")
            }
            assertEquals(HttpStatusCode.Conflict, stopped.status)
            assertTrue(json.parseToJsonElement(stopped.bodyAsText()).jsonObject.getValue("retryable").jsonPrimitive.content.toBooleanStrict())
        } finally {
            client.close()
            fixture.server.stop()
            fixtureScope.cancel()
        }
    }

    @Test
    fun `durable admission failure is a stable retryable persistence error`() = runBlocking {
        val fixtureScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = TogglePersistenceStore()
        val fixture = Fixture(fixtureScope, store)
        val port = fixture.server.start()
        val client = HttpClient(CIO)
        try {
            store.failWrites = true
            val response = client.post("http://127.0.0.1:$port/v1/operations") {
                header("Authorization", "Bearer ${fixture.credentials.currentToken()}")
                contentType(ContentType.Application.Json)
                setBody("""{"clientId":"http-client","clientRequestId":"durable-failure","kind":"stop"}""")
            }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
            val error = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("persistence_unavailable", error.getValue("code").jsonPrimitive.content)
            assertTrue(error.getValue("retryable").jsonPrimitive.content.toBooleanStrict())
            assertTrue(store.read().operations.isEmpty())
            val unbind = client.delete("http://127.0.0.1:$port/v1/binding") {
                header("Authorization", "Bearer ${fixture.credentials.currentToken()}")
            }
            assertEquals(HttpStatusCode.InternalServerError, unbind.status)
            assertEquals("persistence_unavailable", json.parseToJsonElement(unbind.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)
        } finally {
            client.close()
            fixture.server.stop()
            fixtureScope.cancel()
        }
    }

    @Test
    fun `real HTTP discover bind query and strict input limits follow the contract`() = runBlocking {
        val fixtureScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val fixture = Fixture(fixtureScope)
        val port = fixture.server.start()
        val client = HttpClient(CIO)
        try {
            val base = "http://127.0.0.1:$port"
            val token = fixture.credentials.currentToken()
            suspend fun submit(request: CreateOperationRequest): Operation {
                val response = client.post("$base/v1/operations") {
                    header("Authorization", "Bearer $token")
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(CreateOperationRequest.serializer(), request))
                }
                assertEquals(HttpStatusCode.Accepted, response.status)
                return json.decodeFromString(Operation.serializer(), response.bodyAsText())
            }
            suspend fun awaitTerminal(id: String): Operation = withTimeout(2_000) {
                while (true) {
                    val response = client.get("$base/v1/operations/$id") {
                        header("Authorization", "Bearer $token")
                    }
                    assertEquals(HttpStatusCode.OK, response.status)
                    val operation = json.decodeFromString(Operation.serializer(), response.bodyAsText())
                    if (operation.state.isTerminal()) return@withTimeout operation
                    delay(10)
                }
                error("unreachable")
            }

            val discovered = awaitTerminal(submit(CreateOperationRequest("http-client", "discover-1", OperationKind.DISCOVER)).operationId)
            assertEquals(OperationState.SUCCEEDED, discovered.state)
            val candidates = discovered.result!!.getValue("candidates")
            assertTrue(candidates.toString().contains("\"candidateId\":\"candidate-1\""))
            val bound = awaitTerminal(submit(CreateOperationRequest(
                "http-client", "bind-1", OperationKind.BIND,
                discoveryOperationId = discovered.operationId, candidateId = "candidate-1",
            )).operationId)
            assertEquals(OperationState.SUCCEEDED, bound.state)
            assertEquals("bound", bound.result?.getValue("outcome")?.jsonPrimitive?.content)

            val unknownField = client.post("$base/v1/operations") {
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"clientId":"http-client","clientRequestId":"bad-1","kind":"stop","unexpected":true}""")
            }
            assertEquals(HttpStatusCode.BadRequest, unknownField.status)
            assertEquals("invalid_request", json.parseToJsonElement(unknownField.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)
            val noJson = client.post("$base/v1/operations") {
                header("Authorization", "Bearer $token")
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, noJson.status)
            val oversized = client.post("$base/v1/operations") {
                header("Authorization", "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"clientId":"${"x".repeat(16_385)}","clientRequestId":"bad-2","kind":"stop"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, oversized.status)
            assertEquals("invalid_request", json.parseToJsonElement(oversized.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)

            val unboundAfterFlow = client.delete("$base/v1/binding") { header("Authorization", "Bearer $token") }
            assertEquals(HttpStatusCode.OK, unboundAfterFlow.status)
            assertEquals("unbound", json.parseToJsonElement(unboundAfterFlow.bodyAsText()).jsonObject.getValue("binding").jsonObject.getValue("state").jsonPrimitive.content)
        } finally {
            client.close()
            fixture.server.stop()
            fixtureScope.cancel()
        }
    }
}
