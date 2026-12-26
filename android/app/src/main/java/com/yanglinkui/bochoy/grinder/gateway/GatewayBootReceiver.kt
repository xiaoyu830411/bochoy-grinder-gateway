package com.yanglinkui.bochoy.grinder.gateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Starts the foreground listener after boot only when the operator explicitly enabled it. */
class GatewayBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as GatewayApplication
                if (app.settings.startOnBoot()) {
                    ContextCompat.startForegroundService(context, Intent(context, GatewayService::class.java))
                }
            } finally {
                pending.finish()
            }
        }
    }
}
