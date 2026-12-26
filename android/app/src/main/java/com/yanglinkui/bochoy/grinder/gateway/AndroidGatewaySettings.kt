package com.yanglinkui.bochoy.grinder.gateway

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first

private val Context.gatewaySettingsStore by preferencesDataStore(name = "gateway-settings")

/** Non-secret operator choices. Bearer credentials are never written to DataStore. */
class AndroidGatewaySettings internal constructor(
    private val dataStore: DataStore<Preferences>,
) {
    constructor(context: Context) : this(context.applicationContext.gatewaySettingsStore)

    suspend fun listenerConfig(): GatewayListenerConfig = GatewayListenerConfig(
        exposeOnLan = dataStore.data.first()[LAN_EXPOSURE] == true,
    )

    suspend fun setLanExposure(enabled: Boolean) {
        dataStore.edit { it[LAN_EXPOSURE] = enabled }
    }

    suspend fun startOnBoot(): Boolean = dataStore.data.first()[START_ON_BOOT] == true

    suspend fun setStartOnBoot(enabled: Boolean) {
        dataStore.edit { it[START_ON_BOOT] = enabled }
    }

    private companion object {
        val LAN_EXPOSURE = booleanPreferencesKey("explicit_lan_exposure")
        val START_ON_BOOT = booleanPreferencesKey("start_on_boot")
    }
}
