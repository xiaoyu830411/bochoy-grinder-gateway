package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.FakeGattTransport
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drives the public contract through the real CIO HTTP boundary and a test-only in-memory device. */
class GenericHttpClientFakeGatewayTest {
    private class ContractFakeConnection(
        private val delegate: FakeGattTransport,
        override val generation: Long,
    ) : PhysicalConnection {
        override val notifications: Flow<GATTNotification> get() = delegate.notifications
        override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) = delegate.writeWithResponse(data, to)
        override suspend fun read(characteristic: Characteristic): ByteArray = delegate.read(characteristic)
        override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) = delegate.setNotify(enabled, forCharacteristic)
        override suspend fun release() = delegate.disconnect()
    }

    private class ContractFakeDevice : PhysicalConnector, DeviceDiscovery {
        private val lock = Any()
        private var system = 0
        private var target = 830
        private var motor = 1200
        private var feed = 100
        var generations = ConnectionGenerations()
            private set
        val writes = mutableListOf<Pair<Characteristic, Int>>()
        fun writesSnapshot(): List<Pair<Characteristic, Int>> = synchronized(lock) { writes.toList() }

        override suspend fun discover(): List<DiscoveryCandidate> = listOf(
            DiscoveryCandidate("fake-crystal", "CRYSTAL JVM Fake", "fake-platform-device"),
        )

        override suspend fun connect(platformDeviceId: String): PhysicalConnection {
            check(platformDeviceId == "fake-platform-device")
            val fake = FakeGattTransport()
            fun publish() = synchronized(lock) {
                fake.setReadValues(mapOf(
                    Characteristic.SYSTEM_STATE to system,
                    Characteristic.SERVO_ANGLE to target,
                    Characteristic.MOTOR_RPM to motor,
                    Characteristic.FEED_RPM to feed,
                ))
            }
            publish()
            fake.setOnWrite { characteristic, value ->
                synchronized(lock) {
                    writes += characteristic to value
                    when (characteristic) {
                        Characteristic.TARGET_ANGLE -> target = value
                        Characteristic.MOTOR_RPM -> motor = value
                        Characteristic.FEED_RPM -> feed = value
                        Characteristic.BOOT_SIGN -> when (value) {
                            3 -> system = 1
                            4 -> system = 0
                            5 -> Unit
                        }
                        else -> Unit
                    }
                }
                publish()
                if (characteristic == Characteristic.BOOT_SIGN) {
                    when (value) {
                        3 -> fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                        4 -> fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
                        5 -> {
                            fake.simulateNotification(Characteristic.SYSTEM_STATE, 1)
                            fake.simulateNotification(Characteristic.SYSTEM_STATE, 0)
                        }
                    }
                }
            }
            return ContractFakeConnection(fake, generations.begin())
        }
    }

    @Test
    fun `generic HTTP client completes against real HTTP and test only fake transport`() = runBlocking {
        check(System.getenv("BOCHOY_FAKE_DEVICE") == null) { "The test controls its own fake-device environment" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = InMemoryGatewayStore()
        val fake = ContractFakeDevice()
        val core = DeviceCore(fake, store, fake.generations)
        val runtime = GatewayRuntime(scope, store, core, fake)
        val credentials = InMemoryGatewayCredentials()
        val token = credentials.currentToken()
        val server = GatewayHttpServer(runtime, credentials, port = 0)
        val port = server.start()
        val script = File(requireNotNull(System.getProperty("contractRoot"))).resolve("conformance/live_client.js").canonicalFile
        check(script.isFile) { "Generic HTTP client is unavailable at ${script.path}" }
        val process = ProcessBuilder("node", script.absolutePath)
            .redirectErrorStream(true)
            .apply {
                environment()["BOCHOY_FAKE_DEVICE"] = "1"
                environment()["BOCHOY_GATEWAY_URL"] = "http://127.0.0.1:$port"
                environment()["BOCHOY_GATEWAY_TOKEN"] = token
            }
            .start()
        try {
            assertTrue("Generic HTTP client timed out", process.waitFor(90, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().readText().replace(token, "<redacted>")
            val diagnostics = if (process.exitValue() == 0) "" else "\nstatus=${runtime.status()}\noperations=${store.read().operations.map { listOf(it.operation.operationId, it.operation.kind, it.operation.state, it.operation.error) }}\nwrites=${fake.writesSnapshot()}"
            assertEquals("Generic HTTP client failed:\n$output$diagnostics", 0, process.exitValue())
            assertTrue(output.contains("\"result\":\"ok\""))
            assertTrue(output.contains("\"client\":\"generic-http-contract\""))
            assertTrue(output.contains("\"smartStart\":\"cancelled\""))
            assertTrue(output.contains("\"stop\":\"succeeded\""))
            val writes = fake.writesSnapshot()
            // 830→831 is already in place under the shared ±1 servo tolerance, so no parameter write is allowed.
            assertEquals(listOf(Characteristic.BOOT_SIGN to 3, Characteristic.BOOT_SIGN to 4), writes)
            assertTrue(writes.contains(Characteristic.BOOT_SIGN to 3))
            assertEquals(1, writes.count { it == Characteristic.BOOT_SIGN to 4 })
        } finally {
            if (process.isAlive) process.destroyForcibly()
            server.stop()
            runtime.shutdown()
            scope.cancel()
        }
    }
}
