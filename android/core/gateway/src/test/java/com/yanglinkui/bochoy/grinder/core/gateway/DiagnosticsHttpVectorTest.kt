package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsHttpVectorTest {
    private val json = Json { encodeDefaults = true }

    private class VectorDiagnostics(vector: JsonObject) : DiagnosticsService {
        private val json = Json { encodeDefaults = true }
        private val expected = vector.getValue("expected").jsonObject
        private val expectedStatus = expected["response"]?.jsonObject?.let {
            json.decodeFromJsonElement(DiagnosticsStatus.serializer(), it)
        }
        var managementCalls = 0
        private val emptyExporter = FileDiagnosticsStore(
            Files.createTempDirectory("diagnostics-http-empty").toFile(),
            object : DiagnosticsClock { override fun now(): Instant = Instant.parse("2026-12-25T00:00:00Z") },
        )

        override fun status(): DiagnosticsStatus {
            managementCalls++
            return expectedStatus ?: DiagnosticsStatus(
                enabled = false, enabledAt = null, recordingUntil = null,
                storageState = DiagnosticStorageState.OK, eventCount = 0, retainedBytes = 0,
                oldestEventAt = null, newestEventAt = null, storageError = null,
            )
        }
        override fun setEnabled(enabled: Boolean): DiagnosticsStatus {
            managementCalls++
            return expectedStatus!!
        }
        override fun clear(): DiagnosticsStatus {
            managementCalls++
            return expectedStatus!!
        }
        override fun exportZip(): ByteArray {
            managementCalls++
            return emptyExporter.exportZip()
        }
        override fun record(observation: DiagnosticObservation) = Unit
    }

    @Test
    fun `all six shared diagnostics vectors pass through authenticated Ktor routes without operations or BLE`() = runBlocking {
        val vectorDirectory = File(System.getProperty("contractRoot"), "vectors/http")
        val vectorFiles = vectorDirectory.listFiles { file -> file.name.startsWith("diagnostics-") && file.extension == "json" }
            ?.sortedBy { it.name }.orEmpty()
        assertEquals("the Android suite must consume every shared diagnostics vector", 6, vectorFiles.size)
        val client = HttpClient(CIO)

        try {
            vectorFiles.forEach { file ->
                val vector = json.parseToJsonElement(file.readText()).jsonObject
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val store = InMemoryGatewayStore()
                var bleInteractions = 0
                val generations = ConnectionGenerations()
                val core = DeviceCore(object : PhysicalConnector {
                    override suspend fun connect(platformDeviceId: String): PhysicalConnection {
                        bleInteractions++
                        throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "No test peripheral", true)
                    }
                }, store, generations)
                val discovery = object : DeviceDiscovery {
                    override suspend fun discover(): List<DiscoveryCandidate> {
                        bleInteractions++
                        return emptyList()
                    }
                }
                val runtime = GatewayRuntime(scope, store, core, discovery)
                val credentials = InMemoryGatewayCredentials("diagnostics-vector-token-1234567890-abcdef")
                val diagnostics = VectorDiagnostics(vector)
                val server = GatewayHttpServer(runtime, credentials, port = 0, diagnostics = diagnostics)
                val request = vector.getValue("request").jsonObject
                val method = HttpMethod.parse(request.getValue("method").jsonPrimitive.content)
                val path = request.getValue("path").jsonPrimitive.content
                val expected = vector.getValue("expected").jsonObject

                try {
                    val port = server.start()
                    val base = "http://127.0.0.1:$port"
                    val unauthorized = client.request("$base$path") { this.method = method }
                    assertEquals("${file.name} authentication", HttpStatusCode.Unauthorized, unauthorized.status)

                    val response = client.request("$base$path") {
                        this.method = method
                        header("Authorization", "Bearer ${credentials.currentToken()}")
                        request["body"]?.let {
                            contentType(ContentType.Application.Json)
                            setBody(it.jsonObject.toString())
                        }
                    }
                    assertEquals("${file.name} status", expected.getValue("httpStatus").jsonPrimitive.content.toInt(), response.status.value)
                    assertEquals("${file.name} no-store", "no-store", response.headers["Cache-Control"])
                    assertEquals("${file.name} nosniff", "nosniff", response.headers["X-Content-Type-Options"])
                    assertEquals("${file.name} must not create Accepted Operation", 0, store.read().operations.size)
                    assertEquals("${file.name} must not access BLE", 0, bleInteractions)

                    expected["errorCode"]?.let { expectedCode ->
                        assertEquals("${file.name} error code", expectedCode.jsonPrimitive.content,
                            json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("code").jsonPrimitive.content)
                    }
                    expected["response"]?.let { expectedResponse ->
                        assertEquals("${file.name} response", expectedResponse.jsonObject, json.parseToJsonElement(response.bodyAsText()).jsonObject)
                    }
                    if (expected["contentType"]?.jsonPrimitive?.content == "application/zip") {
                        assertEquals("application/zip", response.headers["Content-Type"]?.substringBefore(';'))
                        assertEquals("attachment; filename=\"bochoy-diagnostics.zip\"", response.headers["Content-Disposition"])
                        val names = mutableListOf<String>()
                        var eventLines = ""
                        ZipInputStream(ByteArrayInputStream(response.body<ByteArray>())).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                names += entry.name
                                if (entry.name == "events.jsonl") eventLines = String(zip.readBytes(), Charsets.UTF_8)
                            }
                        }
                        assertEquals(expected.getValue("archive").jsonObject.getValue("entries").jsonArray.map { it.jsonPrimitive.content }, names.sorted())
                        assertTrue(eventLines.isEmpty())
                    }
                    assertEquals("${file.name} management delegation",
                        if (response.status == HttpStatusCode.BadRequest) 0 else 1, diagnostics.managementCalls)
                } finally {
                    server.stop()
                    scope.cancel()
                }
            }
        } finally {
            client.close()
        }
    }

    @Test
    fun `failed real store clear maps to persistence unavailable and GET retains degraded status`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val operationStore = InMemoryGatewayStore()
        var bleInteractions = 0
        val generations = ConnectionGenerations()
        val core = DeviceCore(object : PhysicalConnector {
            override suspend fun connect(platformDeviceId: String): PhysicalConnection {
                bleInteractions++
                throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "No test peripheral", true)
            }
        }, operationStore, generations)
        val discovery = object : DeviceDiscovery {
            override suspend fun discover(): List<DiscoveryCandidate> {
                bleInteractions++
                return emptyList()
            }
        }
        val runtime = GatewayRuntime(scope, operationStore, core, discovery)
        val directory = Files.createTempDirectory("diagnostics-http-failed-clear").toFile()
        val diagnostics = FileDiagnosticsStore(
            directory,
            object : DiagnosticsClock { override fun now(): Instant = Instant.parse("2026-12-25T00:00:00Z") },
        )
        diagnostics.setEnabled(true)
        diagnostics.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "retained"))
        assertEquals(1, diagnostics.status().eventCount)
        directory.resolve("events.jsonl.tmp").mkdir()
        val credentials = InMemoryGatewayCredentials("diagnostics-failed-clear-token-1234567890")
        val server = GatewayHttpServer(runtime, credentials, port = 0, diagnostics = diagnostics)
        val client = HttpClient(CIO)
        try {
            val base = "http://127.0.0.1:${server.start()}"
            suspend fun request(method: HttpMethod, path: String) = client.request("$base$path") {
                this.method = method
                header("Authorization", "Bearer ${credentials.currentToken()}")
            }

            val failed = request(HttpMethod.Delete, "/v1/diagnostics/events")
            assertEquals(HttpStatusCode.InternalServerError, failed.status)
            assertEquals("no-store", failed.headers["Cache-Control"])
            assertEquals("nosniff", failed.headers["X-Content-Type-Options"])
            val error = json.parseToJsonElement(failed.bodyAsText()).jsonObject
            assertEquals("persistence_unavailable", error.getValue("code").jsonPrimitive.content)
            assertEquals("Diagnostic events could not be cleared", error.getValue("message").jsonPrimitive.content)
            assertEquals(true, error.getValue("retryable").jsonPrimitive.content.toBoolean())

            val statusResponse = request(HttpMethod.Get, "/v1/diagnostics")
            assertEquals(HttpStatusCode.OK, statusResponse.status)
            val status = json.decodeFromString(DiagnosticsStatus.serializer(), statusResponse.bodyAsText())
            assertEquals(DiagnosticStorageState.DEGRADED, status.storageState)
            assertEquals("Diagnostic events could not be cleared; records may be incomplete", status.storageError)
            assertEquals(1, status.eventCount)
            assertTrue(status.enabled)
            assertEquals(0, operationStore.read().operations.size)
            assertEquals(0, bleInteractions)
        } finally {
            client.close()
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun `real store export creation failure returns static persistence unavailable without native details`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val operationStore = InMemoryGatewayStore()
        var bleInteractions = 0
        val generations = ConnectionGenerations()
        val core = DeviceCore(object : PhysicalConnector {
            override suspend fun connect(platformDeviceId: String): PhysicalConnection {
                bleInteractions++
                throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "No test peripheral", true)
            }
        }, operationStore, generations)
        val discovery = object : DeviceDiscovery {
            override suspend fun discover(): List<DiscoveryCandidate> {
                bleInteractions++
                return emptyList()
            }
        }
        val runtime = GatewayRuntime(scope, operationStore, core, discovery)
        var failExport = false
        val diagnostics = FileDiagnosticsStore(
            Files.createTempDirectory("diagnostics-http-failed-export").toFile(),
            DiagnosticsClock {
                if (failExport) throw PersistenceException("sensitive export parser detail")
                Instant.parse("2026-12-25T00:00:00Z")
            },
        )
        diagnostics.setEnabled(true)
        failExport = true
        val credentials = InMemoryGatewayCredentials("diagnostics-failed-export-token-1234567890")
        val server = GatewayHttpServer(runtime, credentials, port = 0, diagnostics = diagnostics)
        val client = HttpClient(CIO)
        try {
            val response = client.request("http://127.0.0.1:${server.start()}/v1/diagnostics/export") {
                method = HttpMethod.Get
                header("Authorization", "Bearer ${credentials.currentToken()}")
            }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals("no-store", response.headers["Cache-Control"])
            assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            val error = json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("persistence_unavailable", error.getValue("code").jsonPrimitive.content)
            assertEquals("Diagnostic export could not be created", error.getValue("message").jsonPrimitive.content)
            assertEquals(true, error.getValue("retryable").jsonPrimitive.content.toBoolean())
            assertEquals(0, operationStore.read().operations.size)
            assertEquals(0, bleInteractions)
        } finally {
            client.close()
            server.stop()
            scope.cancel()
        }
    }

    @Test
    fun `real file store survives authenticated PUT DELETE GET and export round trip without device work`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val operationStore = InMemoryGatewayStore()
        var bleInteractions = 0
        val generations = ConnectionGenerations()
        val core = DeviceCore(object : PhysicalConnector {
            override suspend fun connect(platformDeviceId: String): PhysicalConnection {
                bleInteractions++
                throw DeviceException(ErrorCode.DEVICE_UNREACHABLE, "No test peripheral", true)
            }
        }, operationStore, generations)
        val discovery = object : DeviceDiscovery {
            override suspend fun discover(): List<DiscoveryCandidate> {
                bleInteractions++
                return emptyList()
            }
        }
        val runtime = GatewayRuntime(scope, operationStore, core, discovery)
        val diagnostics = FileDiagnosticsStore(
            Files.createTempDirectory("diagnostics-http-real-store").toFile(),
            object : DiagnosticsClock { override fun now(): Instant = Instant.parse("2026-12-25T00:00:00Z") },
        )
        val credentials = InMemoryGatewayCredentials("diagnostics-real-store-token-1234567890")
        val server = GatewayHttpServer(runtime, credentials, port = 0, diagnostics = diagnostics)
        val client = HttpClient(CIO)
        try {
            val base = "http://127.0.0.1:${server.start()}"
            suspend fun request(method: HttpMethod, path: String, enabled: Boolean? = null) = client.request("$base$path") {
                this.method = method
                header("Authorization", "Bearer ${credentials.currentToken()}")
                if (enabled != null) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"enabled":$enabled}""")
                }
            }
            suspend fun status(): DiagnosticsStatus {
                val response = request(HttpMethod.Get, "/v1/diagnostics")
                assertEquals(HttpStatusCode.OK, response.status)
                return json.decodeFromString(DiagnosticsStatus.serializer(), response.bodyAsText())
            }

            assertEquals(HttpStatusCode.OK, request(HttpMethod.Put, "/v1/diagnostics", true).status)
            assertTrue(status().enabled)
            diagnostics.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "real-store-round-trip"))
            assertEquals(1, status().eventCount)

            val cleared = request(HttpMethod.Delete, "/v1/diagnostics/events")
            assertEquals(HttpStatusCode.OK, cleared.status)
            assertTrue(json.decodeFromString(DiagnosticsStatus.serializer(), cleared.bodyAsText()).enabled)
            assertEquals(0, status().eventCount)
            assertEquals(HttpStatusCode.OK, request(HttpMethod.Put, "/v1/diagnostics", false).status)
            assertEquals(false, status().enabled)

            val exported = request(HttpMethod.Get, "/v1/diagnostics/export")
            assertEquals(HttpStatusCode.OK, exported.status)
            assertEquals("no-store", exported.headers["Cache-Control"])
            assertEquals("nosniff", exported.headers["X-Content-Type-Options"])
            val names = mutableListOf<String>()
            var eventLines = ""
            ZipInputStream(ByteArrayInputStream(exported.body<ByteArray>())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    names += entry.name
                    if (entry.name == "events.jsonl") eventLines = String(zip.readBytes(), Charsets.UTF_8)
                }
            }
            assertEquals(listOf("events.jsonl", "manifest.json", "summary.txt"), names.sorted())
            assertTrue(eventLines.isEmpty())
            assertEquals(0, operationStore.read().operations.size)
            assertEquals(0, bleInteractions)
        } finally {
            client.close()
            server.stop()
            scope.cancel()
        }
    }
}
