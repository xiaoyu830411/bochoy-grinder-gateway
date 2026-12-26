package com.yanglinkui.bochoy.grinder.core.ble

import android.bluetooth.BluetoothGatt
import android.content.Context
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito

class AndroidGattTransportCloseTest {
    @Test
    fun `native close reports failure and retries the identical GATT object`() {
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        val gatt = Mockito.mock(BluetoothGatt::class.java)
        Mockito.doThrow(SecurityException("permission revoked")).doNothing().`when`(gatt).disconnect()
        val transport = AndroidGattTransport(context)
        val field = AndroidGattTransport::class.java.getDeclaredField("gatt").apply { isAccessible = true }
        field.set(transport, gatt)

        assertThrows(TransportException.OperationFailed::class.java) { transport.close() }
        assertSame(gatt, field.get(transport))
        Mockito.verify(gatt, Mockito.times(1)).close()

        transport.close()
        assertNull(field.get(transport))
        Mockito.verify(gatt, Mockito.times(2)).disconnect()
        Mockito.verify(gatt, Mockito.times(2)).close()
    }
}
