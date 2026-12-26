package com.yanglinkui.bochoy.grinder.gateway

import android.app.Application
import com.yanglinkui.bochoy.grinder.core.gateway.ConnectionGenerations
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceCore
import com.yanglinkui.bochoy.grinder.core.gateway.FileDiagnosticsStore
import com.yanglinkui.bochoy.grinder.core.gateway.FileGatewayStore
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayRuntime
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-scoped gateway composition. No peripheral is contacted until an operation requires it. */
class GatewayApplication : Application() {
    internal val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val credentials by lazy { AndroidGatewayCredentials(this) }
    val settings by lazy { AndroidGatewaySettings(this) }
    val store by lazy { FileGatewayStore(File(filesDir, "gateway-state.json")) }
    val diagnostics by lazy {
        FileDiagnosticsStore(
            File(filesDir, "diagnostics"),
            secretValues = { credentials.redactionValues() },
        )
    }
    private val generations = ConnectionGenerations()
    private val connector by lazy { AndroidPhysicalConnector(this, generations, diagnostics) }
    val device by lazy { DeviceCore(connector, store, generations, diagnostics = diagnostics) }
    val runtime by lazy { GatewayRuntime(applicationScope, store, device, connector, diagnostics = diagnostics) }
}
