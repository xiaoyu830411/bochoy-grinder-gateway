package com.yanglinkui.bochoy.grinder.gateway

import android.content.Context
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GatewayServiceInstrumentedTest {
    @Test
    fun foregroundServiceHostsAuthenticatedLoopbackHttpWithoutScanningBluetooth() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = context.applicationContext as GatewayApplication
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.BLUETOOTH_CONNECT)
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.BLUETOOTH_SCAN)
        val service = Intent(context, GatewayService::class.java)
        try {
            context.startForegroundService(service)
            val health = eventuallyHttp("/health", null)
            assertEquals(200, health)
            assertEquals("http://127.0.0.1:18080", GatewayService.listener.value)
            assertEquals(401, request("/v1/status", null))
            assertEquals(200, request("/v1/status", app.credentials.currentToken()))
            service.action = GatewayService.ACTION_STOP
            context.startService(service)
            repeat(50) {
                if (app.runtime.status().service.state == com.yanglinkui.bochoy.grinder.core.gateway.ServiceState.DEGRADED) return@repeat
                delay(100)
            }
            assertEquals(com.yanglinkui.bochoy.grinder.core.gateway.ServiceState.DEGRADED, app.runtime.status().service.state)
            var closed = false
            repeat(50) {
                try {
                    request("/health", null)
                    delay(100)
                } catch (_: Throwable) {
                    closed = true
                    return@repeat
                }
            }
            assertTrue(closed)
            try {
                app.runtime.submit(com.yanglinkui.bochoy.grinder.core.gateway.CreateOperationRequest(
                    "instrumentation", "after-stop", com.yanglinkui.bochoy.grinder.core.gateway.OperationKind.RECHECK,
                ))
                throw AssertionError("stopped runtime accepted work")
            } catch (error: com.yanglinkui.bochoy.grinder.core.gateway.DeviceException) {
                assertEquals(com.yanglinkui.bochoy.grinder.core.gateway.ErrorCode.OPERATION_CONFLICT, error.code)
            }
        } finally {
            service.action = GatewayService.ACTION_STOP
            context.startService(service)
        }
    }

    private suspend fun eventuallyHttp(path: String, token: String?): Int {
        var last: Throwable? = null
        repeat(50) {
            try {
                return withContext(Dispatchers.IO) { request(path, token) }
            } catch (error: Throwable) {
                last = error
                delay(100)
            }
        }
        throw AssertionError("HTTP listener did not start", last)
    }

    private fun request(path: String, token: String?): Int {
        val connection = URL("http://127.0.0.1:18080$path").openConnection() as HttpURLConnection
        connection.connectTimeout = 500
        connection.readTimeout = 500
        if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
        return try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}
