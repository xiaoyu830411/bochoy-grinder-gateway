package com.yanglinkui.bochoy.grinder.gateway

import com.yanglinkui.bochoy.grinder.core.ble.CrystalCodec
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.CrystalGATT.Characteristic
import com.yanglinkui.bochoy.grinder.core.ble.DiscoveredGrinder
import com.yanglinkui.bochoy.grinder.core.ble.GATTNotification
import com.yanglinkui.bochoy.grinder.core.ble.TransportException
import com.yanglinkui.bochoy.grinder.core.gateway.Binding
import com.yanglinkui.bochoy.grinder.core.gateway.BindingState
import com.yanglinkui.bochoy.grinder.core.gateway.ConnectionGenerations
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceCore
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceException
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.ErrorCode
import com.yanglinkui.bochoy.grinder.core.gateway.InMemoryGatewayStore
import com.yanglinkui.bochoy.grinder.core.gateway.PersistedGateway
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds

class AndroidPhysicalConnectorTest {
    private open class FakeNativeTransport(
        private val connectFailure: Throwable? = null,
        private val scanFlow: Flow<DiscoveredGrinder> = emptyFlow(),
    ) : NativeTransport {
        var closeFailures = 0
        var closes = 0
        var writes = 0
        var onClose: (() -> Unit)? = null
        override val notifications: Flow<GATTNotification> = emptyFlow()
        override suspend fun connect(address: String) {
            connectFailure?.let { throw it }
        }
        override fun scanDevices(): Flow<DiscoveredGrinder> = scanFlow
        override suspend fun read(characteristic: Characteristic): ByteArray = CrystalCodec.encode(0)
        override suspend fun writeWithResponse(data: ByteArray, to: Characteristic) { writes++ }
        override suspend fun setNotify(enabled: Boolean, forCharacteristic: Characteristic) = Unit
        override fun close() {
            closes++
            onClose?.invoke()
            if (closeFailures > 0) {
                closeFailures--
                throw TransportException.OperationFailed("close", -1)
            }
        }
    }

    @Test
    fun `discovery observations carry operation identity and sink failure cannot change an empty result`() = runTest {
        val observations = mutableListOf<DiagnosticObservation>()
        val native = FakeNativeTransport()
        val connector = AndroidPhysicalConnector(ConnectionGenerations(), diagnostics = { observations += it }) { native }

        assertEquals(emptyList<DiscoveryCandidate>(), connector.discover("operation-scan-33"))
        val snapshot = observations.single { it.event == "scanSnapshotCompleted" }
        assertEquals("operation-scan-33", snapshot.operationId)
        assertEquals("0", snapshot.details.getValue("candidateCount").toString())

        val isolated = AndroidPhysicalConnector(ConnectionGenerations(), diagnostics = { error("injected sink failure") }) {
            FakeNativeTransport()
        }
        assertEquals(emptyList<DiscoveryCandidate>(), isolated.discover("operation-isolated"))
    }

    @Test
    fun `discovery scans beyond the former 10 second bound and completes within the overall 30 seconds`() = runTest {
        val native = FakeNativeTransport(scanFlow = flow { awaitCancellation() })
        val connector = AndroidPhysicalConnector(ConnectionGenerations()) { native }

        val result = async { connector.discover() }
        runCurrent()
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals("scan must not stop at the former 10 second boundary", 0, native.closes)
        assertTrue(result.isActive)

        advanceUntilIdle()
        assertEquals(emptyList<DiscoveryCandidate>(), result.await())
        assertEquals(1, native.closes)
        assertTrue("overall discovery exceeded 30 seconds: ${testScheduler.currentTime}", testScheduler.currentTime <= 30_000)
    }

    @Test
    fun `unfinished close after the normal collection window is bluetooth unavailable never candidates`() = runTest {
        val native = FakeNativeTransport(scanFlow = flow { awaitCancellation() })
        val connector = AndroidPhysicalConnector(ConnectionGenerations(), closeTransport = {
            it.close()
            delay(5_000)
        }) { native }

        val result = runCatching { connector.discover("operation-unfinished-close") }

        val thrown = result.exceptionOrNull()
        assertTrue("expected bluetooth_unavailable, got $result", thrown is DeviceException)
        assertEquals(ErrorCode.BLUETOOTH_UNAVAILABLE, (thrown as DeviceException).code)
        assertEquals(1, native.closes)
        assertEquals(30_000, testScheduler.currentTime)
    }

    @Test
    fun `discovery cleanup is included in the 30 second total deadline`() = runTest {
        val native = FakeNativeTransport(scanFlow = flow { delay(29_999) })
        val connector = AndroidPhysicalConnector(ConnectionGenerations(), closeTransport = {
            it.close()
            delay(5_000)
        }) { native }

        val thrown = runCatching { connector.discover("operation-close-deadline") }.exceptionOrNull()

        assertTrue("expected bluetooth_unavailable, got $thrown", thrown is DeviceException)
        assertEquals(ErrorCode.BLUETOOTH_UNAVAILABLE, (thrown as DeviceException).code)
        assertEquals(1, native.closes)
        assertEquals("cleanup must be cancelled at the total deadline", 30_000, testScheduler.currentTime)
    }

    @Test
    fun `already cancelled discovery still attempts one synchronous best effort native close`() = runTest {
        val native = FakeNativeTransport(scanFlow = flow { awaitCancellation() })
        val connector = AndroidPhysicalConnector(
            ConnectionGenerations(),
            closeTransport = ::closeNativeTransportBounded,
        ) { native }

        val discovery = async { connector.discover("operation-externally-cancelled") }
        runCurrent()
        discovery.cancel()
        advanceUntilIdle()

        assertTrue(discovery.isCancelled)
        assertEquals("cancelled cleanup skipped the native transport", 1, native.closes)
    }

    @Test
    fun `blocking native close has a bounded caller and receives thread interruption`() = runBlocking {
        val closeStarted = CountDownLatch(1)
        val closeInterrupted = CountDownLatch(1)
        val native = FakeNativeTransport(scanFlow = flow { awaitCancellation() }).apply {
            onClose = {
                closeStarted.countDown()
                try {
                    Thread.sleep(10_000)
                } catch (_: InterruptedException) {
                    closeInterrupted.countDown()
                }
            }
        }
        val connector = AndroidPhysicalConnector(
            ConnectionGenerations(),
            collectionTimeout = 25.milliseconds,
            discoveryTimeout = 250.milliseconds,
            closeTransport = ::closeNativeTransportBounded,
        ) { native }

        val startedAt = System.nanoTime()
        val thrown = runCatching { connector.discover("operation-blocking-close") }.exceptionOrNull()
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("expected bluetooth_unavailable, got $thrown", thrown is DeviceException)
        assertEquals(ErrorCode.BLUETOOTH_UNAVAILABLE, (thrown as DeviceException).code)
        assertTrue("caller exceeded its shortened deadline: ${elapsedMillis}ms", elapsedMillis < 3_000)
        assertTrue("blocking native close was not entered", closeStarted.await(1, TimeUnit.SECONDS))
        assertTrue("blocking native close was not interrupted", closeInterrupted.await(1, TimeUnit.SECONDS))
        assertEquals(1, native.closes)
    }

    @Test
    fun `permission denial becomes actionable bluetooth unavailable instead of leaking a native error`() = runTest {
        val native = FakeNativeTransport(scanFlow = flow {
            throw TransportException.PermissionDenied("scan")
        })
        val connector = AndroidPhysicalConnector(ConnectionGenerations()) { native }
        try {
            connector.discover()
            fail("expected bluetooth_unavailable")
        } catch (error: DeviceException) {
            assertEquals(ErrorCode.BLUETOOTH_UNAVAILABLE, error.code)
            assertEquals("Bluetooth permission or adapter unavailable; grant Nearby devices or Location permission and enable Bluetooth", error.message)
            assertTrue(error.retryable)
        }
        assertEquals(1, native.closes)
    }

    @Test
    fun `scan cleanup failure becomes actionable bluetooth unavailable`() = runTest {
        val native = FakeNativeTransport().apply { closeFailures = 1 }
        val connector = AndroidPhysicalConnector(ConnectionGenerations()) { native }
        val thrown = runCatching { connector.discover("operation-close-failure") }.exceptionOrNull()
        assertTrue("expected bluetooth_unavailable, got $thrown", thrown is DeviceException)
        val error = thrown as DeviceException
        assertEquals(ErrorCode.BLUETOOTH_UNAVAILABLE, error.code)
        assertTrue(error.retryable)
        assertEquals(1, native.closes)
    }

    @Test
    fun `setup cleanup failure retains native ownership and fences the next generation`() = runTest {
        val first = FakeNativeTransport(TransportException.MissingCrystalService).apply { closeFailures = 2 }
        val second = FakeNativeTransport(TransportException.MissingCrystalService)
        val third = FakeNativeTransport()
        val created = mutableListOf(first, second, third)
        val generations = ConnectionGenerations()
        val connector = AndroidPhysicalConnector(generations) { created.removeAt(0) }
        val store = InMemoryGatewayStore(PersistedGateway(
            binding = Binding(BindingState.BOUND, "CRYSTAL-test", "AA:BB:CC:DD:EE:FF"),
        ))
        val core = DeviceCore(connector, store, generations)

        repeat(2) {
            try {
                core.recheck()
                fail("expected release_unconfirmed")
            } catch (error: DeviceException) {
                assertEquals("cause=${error.cause}", ErrorCode.RELEASE_UNCONFIRMED, error.code)
            }
            assertEquals(PhysicalConnectionState.RELEASE_UNCONFIRMED, core.physicalConnection.value.state)
            assertEquals(2, created.size)
            assertEquals(0, generations.current())
            assertEquals(0, first.writes + second.writes + third.writes)
        }

        try {
            core.recheck()
            fail("expected the second setup to fail only after the first release completed")
        } catch (error: DeviceException) {
            assertEquals(ErrorCode.DEVICE_UNREACHABLE, error.code)
        }
        assertEquals(1, created.size)
        assertEquals(0, generations.current())

        val recovered = core.recheck()
        assertEquals("idle", recovered.outcome)
        assertEquals(0, created.size)
        assertEquals(1, generations.current())
        assertEquals(3, first.closes)
        assertEquals(1, second.closes)
        assertEquals(1, third.closes)
        assertTrue(core.observation.value.deviceState.name.equals("IDLE"))
    }
}
