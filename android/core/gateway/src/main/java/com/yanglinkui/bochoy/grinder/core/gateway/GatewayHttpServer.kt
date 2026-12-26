package com.yanglinkui.bochoy.grinder.core.gateway

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** OpenAPI transport. The default listener is local-only; LAN exposure must be explicit. */
class GatewayHttpServer(
    private val runtime: GatewayRuntime,
    private val credentials: GatewayCredentials,
    val host: String = "127.0.0.1",
    val port: Int = 18080,
    private val json: Json = Json { ignoreUnknownKeys = false; encodeDefaults = true },
    private val diagnostics: DiagnosticsService? = null,
) {
    private var server: ApplicationEngine? = null

    suspend fun start(): Int {
        check(server == null) { "HTTP server is already started" }
        val started = embeddedServer(CIO, host = host, port = port) {
            install(ContentNegotiation) { json(this@GatewayHttpServer.json) }
            routing {
                get("/health") {
                    call.respond(buildJsonObject {
                        put("contractVersion", 1)
                        put("state", "running")
                    })
                }
                get("/v1/status") {
                    if (!call.authenticate()) return@get
                    call.respond(runtime.status())
                }
                get("/v1/diagnostics") {
                    call.diagnosticsHeaders()
                    if (!call.authenticate()) return@get
                    val service = diagnostics ?: run {
                        call.respondError(ErrorCode.INTERNAL_ERROR, "Diagnostics storage is unavailable")
                        return@get
                    }
                    call.respond(service.status())
                }
                put("/v1/diagnostics") {
                    call.diagnosticsHeaders()
                    if (!call.authenticate()) return@put
                    val service = diagnostics ?: run {
                        call.respondError(ErrorCode.INTERNAL_ERROR, "Diagnostics storage is unavailable")
                        return@put
                    }
                    if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Content-Type must be application/json")
                        return@put
                    }
                    val body = call.receiveText()
                    if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Request body exceeds 16384 bytes")
                        return@put
                    }
                    val update = try {
                        val objectBody = json.parseToJsonElement(body) as? JsonObject
                        val enabled = objectBody?.get("enabled") as? JsonPrimitive
                        if (objectBody?.keys != setOf("enabled") || enabled == null || enabled.isString ||
                            (enabled.content != "true" && enabled.content != "false")
                        ) throw IllegalArgumentException("enabled must be a JSON boolean")
                        DiagnosticsUpdate(enabled.content.toBooleanStrict())
                    } catch (_: Exception) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Diagnostics enabled must be a JSON boolean")
                        return@put
                    }
                    try {
                        call.respond(service.setEnabled(update.enabled))
                    } catch (_: PersistenceException) {
                        call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Diagnostic recording state could not be persisted", true)
                    }
                }
                delete("/v1/diagnostics/events") {
                    call.diagnosticsHeaders()
                    if (!call.authenticate()) return@delete
                    val service = diagnostics ?: run {
                        call.respondError(ErrorCode.INTERNAL_ERROR, "Diagnostics storage is unavailable")
                        return@delete
                    }
                    try {
                        val cleared = service.clear()
                        if (cleared.storageState == DiagnosticStorageState.DEGRADED) {
                            call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Diagnostic events could not be cleared", true)
                        } else {
                            call.respond(cleared)
                        }
                    } catch (_: PersistenceException) {
                        call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Diagnostic events could not be cleared", true)
                    }
                }
                get("/v1/diagnostics/export") {
                    call.diagnosticsHeaders()
                    if (!call.authenticate()) return@get
                    val service = diagnostics ?: run {
                        call.respondError(ErrorCode.INTERNAL_ERROR, "Diagnostics storage is unavailable")
                        return@get
                    }
                    try {
                        call.response.headers.append("Content-Disposition", "attachment; filename=\"bochoy-diagnostics.zip\"")
                        call.respondBytes(service.exportZip(), ContentType("application", "zip"))
                    } catch (_: Throwable) {
                        call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Diagnostic export could not be created", true)
                    }
                }
                post("/v1/operations") {
                    if (!call.authenticate()) return@post
                    if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Content-Type must be application/json")
                        return@post
                    }
                    val body = call.receiveText()
                    if (body.toByteArray(Charsets.UTF_8).size > MAX_BODY_BYTES) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Request body exceeds 16384 bytes")
                        return@post
                    }
                    val request = try {
                        json.decodeFromString(CreateOperationRequest.serializer(), body)
                    } catch (_: Exception) {
                        call.respondError(ErrorCode.INVALID_REQUEST, "Malformed operation request")
                        return@post
                    }
                    request.validate().takeIf { it.isNotEmpty() }?.let {
                        call.respondError(ErrorCode.INVALID_REQUEST, it.joinToString("; "))
                        return@post
                    }
                    try {
                        val submission = runtime.submit(request)
                        call.respond(
                            if (submission.httpStatus == 202) HttpStatusCode.Accepted else HttpStatusCode.OK,
                            submission.operation,
                        )
                    } catch (error: DeviceException) {
                        call.respondError(error.code, error.message ?: "Operation rejected", error.retryable)
                    } catch (_: PersistenceException) {
                        call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Operation could not be durably accepted", true)
                    }
                }
                get("/v1/operations/{operationId}") {
                    if (!call.authenticate()) return@get
                    val operation = runtime.operation(call.parameters["operationId"] ?: "")
                    if (operation == null) call.respondError(ErrorCode.NOT_FOUND, "Operation not found")
                    else call.respond(operation)
                }
                delete("/v1/binding") {
                    if (!call.authenticate()) return@delete
                    try {
                        runtime.unbind()
                        call.respond(runtime.status())
                    } catch (error: DeviceException) {
                        call.respondError(error.code, error.message ?: "Binding cannot be removed", error.retryable)
                    } catch (_: PersistenceException) {
                        call.respondError(ErrorCode.PERSISTENCE_UNAVAILABLE, "Binding change could not be persisted", true)
                    }
                }
                post("/v1/credential/rotate") {
                    if (!call.authenticate()) return@post
                    call.respond(buildJsonObject { put("token", credentials.rotate()) })
                }
            }
        }
        started.start(wait = false)
        server = started
        return started.resolvedConnectors().first().port
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        server = null
    }

    private fun ApplicationCall.diagnosticsHeaders() {
        response.headers.append("Cache-Control", "no-store")
        response.headers.append("X-Content-Type-Options", "nosniff")
    }

    private suspend fun ApplicationCall.authenticate(): Boolean {
        val authorization = request.headers["Authorization"]?.let { parseAuthorizationHeader(it) }
        val bearer = authorization as? HttpAuthHeader.Single
        if (bearer == null || !bearer.authScheme.equals("Bearer", ignoreCase = true) ||
            !credentials.matches(bearer.blob)
        ) {
            response.headers.append("WWW-Authenticate", "Bearer")
            respondError(ErrorCode.UNAUTHORIZED, "Bearer authentication required")
            return false
        }
        return true
    }

    private suspend fun ApplicationCall.respondError(code: ErrorCode, message: String, retryable: Boolean = false) {
        respondText(
            json.encodeToString(ErrorCode.serializer(), code).let { encoded ->
                "{\"code\":$encoded,\"message\":${json.encodeToString(kotlinx.serialization.serializer<String>(), message)},\"retryable\":$retryable}"
            },
            ContentType.Application.Json,
            when (code) {
                ErrorCode.UNAUTHORIZED -> HttpStatusCode.Unauthorized
                ErrorCode.NOT_FOUND -> HttpStatusCode.NotFound
                ErrorCode.INVALID_REQUEST -> HttpStatusCode.BadRequest
                ErrorCode.REQUEST_ID_CONFLICT, ErrorCode.OPERATION_CONFLICT,
                ErrorCode.NOT_BOUND, ErrorCode.PARAMETERS_NOT_READY, ErrorCode.STALE_PARAMETERS,
                ErrorCode.DEVICE_BUSY -> HttpStatusCode.Conflict
                ErrorCode.PERSISTENCE_UNAVAILABLE, ErrorCode.INTERNAL_ERROR -> HttpStatusCode.InternalServerError
                else -> HttpStatusCode.UnprocessableEntity
            },
        )
    }

    companion object {
        const val MAX_BODY_BYTES: Int = 16_384
    }
}
