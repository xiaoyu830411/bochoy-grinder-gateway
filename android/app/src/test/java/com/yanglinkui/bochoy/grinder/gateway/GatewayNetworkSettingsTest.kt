package com.yanglinkui.bochoy.grinder.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class GatewayNetworkSettingsTest {
    @Test
    fun `listener is loopback by default and LAN requires an explicit choice`() {
        val local = GatewayListenerConfig()
        assertEquals("127.0.0.1", local.host)
        assertEquals(18080, local.port)
        assertFalse(local.exposeOnLan)
        val lan = GatewayListenerConfig(exposeOnLan = true)
        assertEquals("0.0.0.0", lan.host)
        assertTrue(lan.exposeOnLan)
        assertThrows(IllegalArgumentException::class.java) { GatewayListenerConfig(port = 0) }
        assertThrows(IllegalArgumentException::class.java) { GatewayListenerConfig(port = 65_536) }
    }

    @Test
    fun `foreground type follows the API29 connected device boundary`() {
        assertEquals(0, GatewayForegroundType.forSdk(26))
        assertEquals(0, GatewayForegroundType.forSdk(28))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, GatewayForegroundType.forSdk(29))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, GatewayForegroundType.forSdk(36))
    }
}
