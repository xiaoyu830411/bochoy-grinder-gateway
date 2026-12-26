package com.yanglinkui.bochoy.grinder.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayHttpServer
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Keeps the authenticated HTTP gateway alive independently of Activity visibility. */
class GatewayService : LifecycleService() {
    private var httpServer: GatewayHttpServer? = null
    private var startJob: Job? = null
    private var stopJob: Job? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        createNotification()
        if (startJob?.isActive != true && httpServer == null) {
            val app = application as GatewayApplication
            startJob = lifecycleScope.launch {
                try {
                    stopJob?.join()
                    mutableError.value = null
                    app.runtime.start()
                    val config = app.settings.listenerConfig()
                    // CIO reports a bind failure from an internal accept coroutine; fail admission here instead.
                    ServerSocket().use { it.bind(InetSocketAddress(config.host, config.port)) }
                    val server = GatewayHttpServer(
                        app.runtime, app.credentials, config.host, config.port,
                        diagnostics = app.diagnostics,
                    )
                    httpServer = server
                    val actualPort = server.start()
                    mutableListener.value = "http://${config.host}:$actualPort"
                    mutableRunning.value = true
                } catch (error: Throwable) {
                    httpServer?.stop()
                    httpServer = null
                    mutableRunning.value = false
                    mutableListener.value = null
                    mutableError.value = "HTTP listener failed: ${error.javaClass.simpleName}"
                    stopSelf()
                }
            }
        }
        // A null intent after process/service recreation follows this same passive recovery path.
        return START_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun shutdown() {
        startJob?.cancel()
        startJob = null
        httpServer?.stop()
        httpServer = null
        mutableRunning.value = false
        mutableListener.value = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        val app = application as GatewayApplication
        if (stopJob?.isActive != true) {
            // LifecycleService cancels lifecycleScope during destruction; recovery-safe release must still finish.
            stopJob = app.applicationScope.launch(NonCancellable) { app.runtime.shutdown() }
        }
    }

    private fun createNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Grinder gateway", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Bochoy gateway running")
            .setContentText("Authenticated HTTP service")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, GatewayForegroundType.forSdk(Build.VERSION.SDK_INT))
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val ACTION_STOP = "com.yanglinkui.bochoy.grinder.gateway.STOP"
        private const val CHANNEL_ID = "gateway"
        private const val NOTIFICATION_ID = 1
        private val mutableRunning = MutableStateFlow(false)
        val running: StateFlow<Boolean> = mutableRunning
        private val mutableListener = MutableStateFlow<String?>(null)
        val listener: StateFlow<String?> = mutableListener
        private val mutableError = MutableStateFlow<String?>(null)
        val error: StateFlow<String?> = mutableError
    }
}
