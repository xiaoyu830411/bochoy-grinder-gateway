package com.yanglinkui.bochoy.grinder.gateway

import android.app.Activity
import android.app.AlertDialog
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yanglinkui.bochoy.grinder.core.gateway.ActivityOrigin
import com.yanglinkui.bochoy.grinder.core.gateway.Binding
import com.yanglinkui.bochoy.grinder.core.gateway.BindingState
import com.yanglinkui.bochoy.grinder.core.gateway.CreateOperationRequest
import com.yanglinkui.bochoy.grinder.core.gateway.DeviceState
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticStorageState
import com.yanglinkui.bochoy.grinder.core.gateway.DiagnosticsStatus
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.GatewayStatus
import com.yanglinkui.bochoy.grinder.core.gateway.Observation
import com.yanglinkui.bochoy.grinder.core.gateway.ObservationBasis
import com.yanglinkui.bochoy.grinder.core.gateway.Operation
import com.yanglinkui.bochoy.grinder.core.gateway.OperationKind
import com.yanglinkui.bochoy.grinder.core.gateway.OperationPhase
import com.yanglinkui.bochoy.grinder.core.gateway.OperationState
import com.yanglinkui.bochoy.grinder.core.gateway.Parameters
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionInfo
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionState
import com.yanglinkui.bochoy.grinder.core.gateway.ReadyRevision
import com.yanglinkui.bochoy.grinder.core.gateway.ServiceInfo
import com.yanglinkui.bochoy.grinder.core.gateway.ServiceState
import com.yanglinkui.bochoy.grinder.core.gateway.Submission
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivityOperatorInstrumentedTest {
    private lateinit var facade: FakeOperatorFacade

    @Before
    fun injectAndroidTestOnlyFacade() {
        facade = FakeOperatorFacade()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.BLUETOOTH_CONNECT)
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.BLUETOOTH_SCAN)
        automation.grantRuntimePermission(context.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        MainActivity.operatorFacadeFactory = { facade }
    }

    @After
    fun restoreProductionFacade() {
        MainActivity.operatorFacadeFactory = { RuntimeOperatorFacade(it.runtime, it.diagnostics) }
    }

    @Test
    fun realActivityContainsOperatorControls() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull("Missing connection test", activity.findViewById<Button>(R.id.recheck_button))
                assertNotNull("Missing parameter load", activity.findViewById<Button>(R.id.load_parameters_button))
                assertNotNull("Missing Smart Start", activity.findViewById<Button>(R.id.smart_start_button))
                assertNotNull("Missing grinder Stop", activity.findViewById<Button>(R.id.stop_grinder_button))
                assertEquals("Stop gateway service", activity.findViewById<Button>(R.id.stop_service_button).text.toString())
                assertEquals("Stop grinder now", activity.findViewById<Button>(R.id.stop_grinder_button).text.toString())
            }
        }
    }

    @Test
    fun diagnosticsControlsArePassiveAndClearRequiresSeparateConfirmation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitTextContaining(scenario, R.id.diagnostics_status_text, "disabled")
            onView(withId(R.id.diagnostics_switch)).perform(scrollTo(), click())
            awaitTextContaining(scenario, R.id.diagnostics_status_text, "enabled")
            assertEquals(listOf(true), facade.diagnosticEnableChanges.toList())
            assertTrue(facade.requests.isEmpty())

            onView(withId(R.id.clear_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Clear diagnostic events")).check(matches(isDisplayed()))
            onView(withText("Cancel")).perform(click())
            assertEquals(0, facade.diagnosticClearCalls.get())
            onView(withId(R.id.clear_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Clear events")).perform(click())
            awaitTextContaining(scenario, R.id.notice_text, "recording switch preserved")
            assertEquals(1, facade.diagnosticClearCalls.get())
            assertTrue(facade.requests.isEmpty())
        }
    }

    @Test
    fun clearDialogBackCancelsItsPendingControllerConfirmation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.clear_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Clear diagnostic events")).check(matches(isDisplayed()))
            scenario.onActivity { activity -> assertTrue(diagnosticsClearRequested(activity)) }

            pressBack()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            scenario.onActivity { activity ->
                assertFalse("Back dismissed the dialog without cancelling its pending clear", diagnosticsClearRequested(activity))
            }
            assertEquals(0, facade.diagnosticClearCalls.get())
        }
    }

    @Test
    fun clearDialogOutsideTouchAndActivityStopCancelPendingConfirmations() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.clear_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Clear diagnostic events")).check(matches(isDisplayed()))
            scenario.onActivity { activity -> assertTrue(diagnosticsClearRequested(activity)) }
            scenario.onActivity { activity ->
                val dialog = diagnosticsClearDialog(activity)
                val event = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_OUTSIDE, -40f, 0f, 0)
                try {
                    assertTrue("real dialog did not handle its outside up event", dialog.onTouchEvent(event))
                } finally {
                    event.recycle()
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withText("Clear diagnostic events")).check(doesNotExist())
            scenario.onActivity { activity ->
                assertFalse("outside dismissal retained its pending clear", diagnosticsClearRequested(activity))
            }
            assertEquals(0, facade.diagnosticClearCalls.get())
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.clear_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Clear diagnostic events")).check(matches(isDisplayed()))
            scenario.onActivity { activity -> assertTrue(diagnosticsClearRequested(activity)) }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            scenario.onActivity { activity ->
                assertFalse("Activity stop retained its pending clear", diagnosticsClearRequested(activity))
            }
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            onView(withText("Clear diagnostic events")).check(doesNotExist())
            assertEquals(0, facade.diagnosticClearCalls.get())
        }
    }

    @Test
    fun diagnosticsSwitchSuppressesStaleRendersWhileItsUpdateIsPending() {
        val gate = CompletableDeferred<Unit>()
        facade.diagnosticUpdateGate = gate
        facade.emitChangingStatus = true
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                awaitTextContaining(scenario, R.id.diagnostics_status_text, "disabled")
                onView(withId(R.id.diagnostics_switch)).perform(scrollTo(), click())
                for (attempt in 0 until 200) {
                    if (facade.diagnosticEnableChanges.size == 1) break
                    SystemClock.sleep(50)
                }
                assertEquals(listOf(true), facade.diagnosticEnableChanges.toList())

                SystemClock.sleep(1200)
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    assertTrue("stale render reverted the user's pending choice", activity.findViewById<android.widget.Switch>(R.id.diagnostics_switch).isChecked)
                }
                assertEquals(listOf(true), facade.diagnosticEnableChanges.toList())

                gate.complete(Unit)
                awaitTextContaining(scenario, R.id.diagnostics_status_text, "enabled")
                SystemClock.sleep(600)
                assertEquals(listOf(true), facade.diagnosticEnableChanges.toList())
                assertTrue(facade.requests.isEmpty())
            } finally {
                gate.complete(Unit)
            }
        }
    }

    @Test
    fun exportShowsNearbyIdentifierWarningAndStagesAnAppPrivateZip() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.export_diagnostics_button)).perform(scrollTo(), click())
            onView(withText("Export diagnostic events")).check(matches(isDisplayed()))
            onView(withText("Prepare ZIP")).perform(click())
            awaitTextContaining(scenario, R.id.notice_text, "private staging")
            scenario.onActivity { activity ->
                val file = activity.findViewById<TextView>(R.id.export_path_text).text.toString()
                assertTrue(file.contains("bochoy-diagnostics.zip"))
                assertEquals(1, facade.diagnosticExportCalls.get())
                assertTrue(facade.requests.isEmpty())
            }
            onView(withText("FLAG_SECURE protects this screen only; exported files are not protected by it"))
                .check(matches(isDisplayed()))
        }
    }

    @Test
    fun saveAndShareUseSystemZipIntentsAndTemporaryReadOnlyOtherUidGrants() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val exportDirectory = java.io.File(instrumentation.targetContext.filesDir, "diagnostic-exports").apply { mkdirs() }
        java.io.File(exportDirectory, "bochoy-diagnostics.zip").writeBytes(byteArrayOf(0x50, 0x4b, 0x05, 0x06))
        var sharedUri: android.net.Uri? = null
        var shareTargetUid = 0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            Intents.init()
            try {
                Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT))
                    .respondWith(ActivityResult(Activity.RESULT_CANCELED, null))
                scenario.onActivity { it.findViewById<Button>(R.id.save_diagnostics_button).performClick() }
                val save = Intents.getIntents().single { it.action == Intent.ACTION_CREATE_DOCUMENT }
                assertEquals("application/zip", save.type)
                assertTrue(save.hasCategory(Intent.CATEGORY_OPENABLE))
                assertEquals("bochoy-diagnostics.zip", save.getStringExtra(Intent.EXTRA_TITLE))

                scenario.onActivity { it.findViewById<Button>(R.id.share_diagnostics_button).performClick() }
                val chooser = Intents.getIntents().single { it.action == Intent.ACTION_CHOOSER }
                assertEquals(Intent.ACTION_CHOOSER, chooser.action)
                @Suppress("DEPRECATION") val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals("application/zip", send.type)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
                assertEquals(0, send.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                @Suppress("DEPRECATION") val uri = requireNotNull(send.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
                sharedUri = uri
                assertEquals("content", uri.scheme)
                assertEquals("${instrumentation.targetContext.packageName}.diagnostics", uri.authority)
                assertEquals("application/zip", instrumentation.targetContext.contentResolver.getType(uri))

                val testContext = instrumentation.context
                shareTargetUid = testContext.packageManager.getPackageInfo(testContext.packageName, 0).applicationInfo!!.uid
                scenario.onActivity { activity ->
                    assertEquals(
                        "Share target UID must receive a temporary read grant",
                        PackageManager.PERMISSION_GRANTED,
                        activity.checkUriPermission(uri, Process.myPid(), shareTargetUid, Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    )
                }
            } finally {
                Intents.release()
            }
        }

        // A fresh real Activity resume must revoke grants left by the sharesheet flow.
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            val uri = requireNotNull(sharedUri)
            scenario.onActivity { activity ->
                assertEquals(
                    "A later Activity resume must revoke the temporary grant",
                    PackageManager.PERMISSION_DENIED,
                    activity.checkUriPermission(uri, Process.myPid(), shareTargetUid, Intent.FLAG_GRANT_READ_URI_PERMISSION),
                )
            }
            assertTrue(facade.requests.isEmpty())
        }
    }

    @Test
    fun deniedDiscoveryPermissionIsVisibleAndSubmitsNoOperation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    MainActivity.REQUEST_DISCOVERY,
                    arrayOf(android.Manifest.permission.BLUETOOTH_SCAN),
                    intArrayOf(android.content.pm.PackageManager.PERMISSION_DENIED),
                )
            }
            awaitTextContaining(scenario, R.id.error_text, "Bluetooth permission denied")
            SystemClock.sleep(1200)
            awaitTextContaining(scenario, R.id.error_text, "Bluetooth permission denied")
            assertTrue(facade.requests.isEmpty())
        }
    }

    @Test
    fun scanShowsCandidatesAndBindsTheSelectedOpaqueIdentity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.discover_button)).perform(scrollTo(), click())
            awaitRequestCount(1)
            assertEquals(OperationKind.DISCOVER, facade.requests.single().kind)
            awaitText(scenario, R.id.notice_text, "Scanning for CRYSTAL candidates")
            val candidate = DiscoveryCandidate("opaque-candidate", "Kitchen grinder", "AA:BB:CC:DD:EE:FF")
            facade.completeDiscovery("fake-operation-1", listOf(candidate))
            awaitText(scenario, R.id.scan_result_text, "Scan complete: 1 candidate(s)")

            onView(withText("Select Kitchen grinder")).perform(scrollTo(), click())
            onView(withId(R.id.bind_selected_button)).perform(scrollTo(), click())
            awaitRequestCount(2)

            val bind = facade.requests[1]
            assertEquals(OperationKind.BIND, bind.kind)
            assertEquals("fake-operation-1", bind.discoveryOperationId)
            assertEquals("opaque-candidate", bind.candidateId)
        }
    }

    @Test
    fun connectionTestUsesRecheckAndShowsOnlyTerminalObservation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.recheck_button)).perform(scrollTo(), click())
            awaitRequestCount(1)
            val request = facade.requests.single()
            assertEquals(OperationKind.RECHECK, request.kind)
            assertNull(request.parameters)
            assertNull(request.expectedParameters)
            awaitText(scenario, R.id.notice_text, "Connection test accepted; waiting for terminal result")

            val observed = Observation(
                basis = ObservationBasis.ACTIVE_READ,
                observedAt = "2026-12-24T01:02:03Z",
                connectionGeneration = 9,
                deviceState = DeviceState.IDLE,
                activityOrigin = ActivityOrigin.NONE,
                currentGrindSetting = 830,
                motorSetting = 1200,
                feedSetting = 100,
            )
            facade.currentStatus = facade.currentStatus.copy(observation = observed)
            facade.succeed("fake-operation-1", "checked")

            awaitText(scenario, R.id.notice_text, "Connection test succeeded")
            awaitTextContaining(scenario, R.id.observation_text, "activeRead")
            awaitTextContaining(scenario, R.id.observation_text, "2026-12-24T01:02:03Z")
            awaitTextContaining(scenario, R.id.operation_text, "succeeded")
            awaitTextContaining(scenario, R.id.operation_text, "checked")
        }
    }

    @Test
    fun parameterFormSendsAllThreeValuesAndDoesNotStart() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.target_input).setText("831")
                activity.findViewById<EditText>(R.id.motor_input).setText("1100")
                activity.findViewById<EditText>(R.id.feed_input).setText("90")
            }
            onView(withId(R.id.load_parameters_button)).perform(scrollTo(), click())
            awaitRequestCount(1)

            val request = facade.requests.single()
            assertEquals(OperationKind.LOAD_PARAMETERS, request.kind)
            assertEquals(Parameters(831, 1100, 90), request.parameters)
            val ready = ReadyRevision("ready-ui-1", request.parameters!!, "2026-12-24T01:02:03Z")
            facade.succeed("fake-operation-1", "loaded", ready)

            awaitText(scenario, R.id.notice_text, "Parameters synchronized; Ready revision ready-ui-1")
            awaitTextContaining(scenario, R.id.ready_text, "ready-ui-1")
            assertEquals(1, facade.requests.size)
            assertTrue(facade.requests.none { it.kind == OperationKind.SMART_START })
        }
    }

    @Test
    fun smartStartWaitsForConfirmationAndUsesCurrentReadyRevision() {
        val ready = ReadyRevision("ready-ui-current", Parameters(830, 1200, 100), "2026-12-24T01:02:03Z")
        facade.currentStatus = facade.currentStatus.copy(
            binding = Binding(BindingState.BOUND, "Kitchen grinder", "device-id"), ready = ready,
        )
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.smart_start_button)).perform(scrollTo(), click())
            onView(withText("Start grinder")).check(matches(isDisplayed()))
            assertTrue(facade.requests.isEmpty())

            onView(withText("Start grinder")).perform(click())
            awaitRequestCount(1)

            val request = facade.requests.single()
            assertEquals(OperationKind.SMART_START, request.kind)
            assertEquals("ready-ui-current", request.parametersRevision)
        }
    }

    @Test
    fun serviceStopNeverCallsGrinderStopAndGrinderStopNeedsNoConfirmation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.stop_service_button)).perform(scrollTo(), click())
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertTrue(facade.requests.isEmpty())

            val active = operation("other-operation", OperationKind.SMART_START, OperationState.RUNNING, OperationPhase.GRINDING)
            facade.currentStatus = facade.currentStatus.copy(activeOperations = listOf(active))
            facade.operations[active.operationId] = active
            onView(withId(R.id.stop_grinder_button)).perform(scrollTo(), click())
            awaitRequestCount(1)

            assertEquals(OperationKind.STOP, facade.requests.single().kind)
            awaitText(scenario, R.id.notice_text, "Stop grinder accepted; waiting for terminal result")
        }
    }

    @Test
    fun serviceSectionShowsTheActualListenerAddress() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            try {
                onView(withId(R.id.start_service_button)).perform(scrollTo(), click())

                awaitText(scenario, R.id.status_text, "Service running; HTTP admission is open")
                awaitText(scenario, R.id.listener_text, "Actual listener: http://127.0.0.1:18080")
            } finally {
                context.startService(Intent(context, GatewayService::class.java).setAction(GatewayService.ACTION_STOP))
            }
        }
    }

    @Test
    fun serviceStartupFailureIsVisibleWithoutSubmittingGrinderWork() {
        ServerSocket().use { occupied ->
            occupied.bind(InetSocketAddress("127.0.0.1", 18080))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                onView(withId(R.id.start_service_button)).perform(scrollTo(), click())

                awaitTextContaining(scenario, R.id.service_error_text, "HTTP listener failed")
                awaitText(scenario, R.id.listener_text, "Actual listener: none")
                awaitText(scenario, R.id.status_text, "Service stopped")
                assertTrue(facade.requests.isEmpty())
            }
        }
    }

    @Test
    fun hidingActivityStopsUiPollingButNotTheSubmittedOperation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            onView(withId(R.id.recheck_button)).perform(scrollTo(), click())
            awaitRequestCount(1)
            awaitText(scenario, R.id.notice_text, "Connection test accepted; waiting for terminal result")
            scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            val callsWhenHidden = facade.statusCalls.get()

            facade.succeed("fake-operation-1", "checked")
            SystemClock.sleep(1200)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            assertEquals(callsWhenHidden, facade.statusCalls.get())
            assertEquals(OperationState.SUCCEEDED, facade.operations.getValue("fake-operation-1").state)
            assertEquals(1, facade.requests.size)

            scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            awaitTextContaining(scenario, R.id.operation_text, "succeeded")
            assertEquals(1, facade.requests.size)
        }
    }

    private fun diagnosticsClearDialog(activity: MainActivity): AlertDialog {
        val field = MainActivity::class.java.getDeclaredField("diagnosticsClearDialog")
        field.isAccessible = true
        return field.get(activity) as AlertDialog
    }

    private fun diagnosticsClearRequested(activity: MainActivity): Boolean {
        val field = MainActivity::class.java.getDeclaredField("controller\$delegate")
        field.isAccessible = true
        val controller = (field.get(activity) as Lazy<*>).value as OperatorController
        return controller.state.value.diagnosticsClearRequested
    }

    private fun awaitRequestCount(count: Int) {
        repeat(200) {
            if (facade.requests.size == count) return
            SystemClock.sleep(50)
        }
        assertEquals("submitted request count", count, facade.requests.size)
    }

    private fun awaitText(scenario: ActivityScenario<MainActivity>, viewId: Int, expected: String) {
        var actual: String? = null
        repeat(200) {
            scenario.onActivity { activity -> actual = activity.findViewById<TextView>(viewId)?.text?.toString() }
            if (actual == expected) return
            SystemClock.sleep(50)
        }
        assertEquals(expected, actual)
    }

    private fun awaitTextContaining(scenario: ActivityScenario<MainActivity>, viewId: Int, fragment: String) {
        var actual: String? = null
        repeat(200) {
            scenario.onActivity { activity -> actual = activity.findViewById<TextView>(viewId)?.text?.toString() }
            if (actual?.contains(fragment) == true) return
            SystemClock.sleep(50)
        }
        assertTrue("Expected <$actual> to contain <$fragment>", actual?.contains(fragment) == true)
    }

    private class CapturingActivityMonitor(result: ActivityResult?, blocking: Boolean) :
        android.app.Instrumentation.ActivityMonitor(null as android.content.IntentFilter?, result, blocking) {
        @Volatile var intent: Intent? = null
        override fun onStartActivity(intent: Intent): ActivityResult? {
            this.intent = intent
            return super.onStartActivity(intent)
        }
    }

    private class FakeOperatorFacade : OperatorFacade {
        @Volatile var currentStatus = GatewayStatus(
            service = ServiceInfo(ServiceState.RUNNING, "1.0.0"),
            binding = Binding(),
            physicalConnection = PhysicalConnectionInfo(PhysicalConnectionState.DISCONNECTED, 0),
            activeOperations = emptyList(),
            ready = null,
            observation = Observation(),
            lastError = null,
        )
        val statusCalls = AtomicInteger()
        @Volatile var emitChangingStatus = false
        val requests = CopyOnWriteArrayList<CreateOperationRequest>()
        val operations = ConcurrentHashMap<String, Operation>()
        @Volatile var currentDiagnostics = DiagnosticsStatus(
            enabled = false, enabledAt = null, recordingUntil = null,
            storageState = DiagnosticStorageState.OK, eventCount = 0, retainedBytes = 0,
            oldestEventAt = null, newestEventAt = null, storageError = null,
        )
        val diagnosticEnableChanges = CopyOnWriteArrayList<Boolean>()
        @Volatile var diagnosticUpdateGate: CompletableDeferred<Unit>? = null
        val diagnosticClearCalls = AtomicInteger()
        val diagnosticExportCalls = AtomicInteger()

        override suspend fun status(): GatewayStatus {
            val call = statusCalls.incrementAndGet()
            return if (emitChangingStatus) {
                currentStatus.copy(service = currentStatus.service.copy(version = "poll-$call"))
            } else {
                currentStatus
            }
        }

        override suspend fun submit(request: CreateOperationRequest): Submission {
            requests += request
            val operation = operation(
                "fake-operation-${requests.size}", request.kind, OperationState.QUEUED, OperationPhase.QUEUED,
            ).copy(
                clientId = request.clientId,
                clientRequestId = request.clientRequestId,
                parameters = request.parameters,
                parametersRevision = request.parametersRevision,
            )
            operations[operation.operationId] = operation
            currentStatus = currentStatus.copy(activeOperations = currentStatus.activeOperations + operation)
            return Submission(202, operation)
        }

        override suspend fun operation(id: String): Operation? = operations[id]

        override suspend fun diagnosticsStatus(): DiagnosticsStatus = currentDiagnostics

        override suspend fun setDiagnosticsEnabled(enabled: Boolean): DiagnosticsStatus {
            diagnosticEnableChanges += enabled
            diagnosticUpdateGate?.await()
            currentDiagnostics = currentDiagnostics.copy(
                enabled = enabled,
                enabledAt = if (enabled) "2026-12-25T00:00:00Z" else null,
                recordingUntil = if (enabled) "2026-12-26T00:00:00Z" else null,
            )
            return currentDiagnostics
        }

        override suspend fun clearDiagnostics(): DiagnosticsStatus {
            diagnosticClearCalls.incrementAndGet()
            currentDiagnostics = currentDiagnostics.copy(eventCount = 0, retainedBytes = 0)
            return currentDiagnostics
        }

        override suspend fun exportDiagnostics(): ByteArray {
            diagnosticExportCalls.incrementAndGet()
            return byteArrayOf(0x50, 0x4b, 0x05, 0x06, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        }

        override suspend fun unbind(): GatewayStatus {
            currentStatus = currentStatus.copy(binding = Binding())
            return currentStatus
        }

        fun completeDiscovery(id: String, candidates: List<DiscoveryCandidate>) {
            val existing = operations.getValue(id)
            succeedWith(existing.copy(result = JsonObject(mapOf(
                "outcome" to JsonPrimitive("discovered"),
                "candidates" to Json.encodeToJsonElement(candidates),
            ))))
        }

        fun succeed(id: String, outcome: String, ready: ReadyRevision? = null) {
            val existing = operations.getValue(id)
            succeedWith(existing.copy(
                parametersRevision = ready?.parametersRevision ?: existing.parametersRevision,
                result = JsonObject(mapOf("outcome" to JsonPrimitive(outcome))),
            ))
            if (ready != null) currentStatus = currentStatus.copy(ready = ready)
        }

        private fun succeedWith(operation: Operation) {
            val completed = operation.copy(state = OperationState.SUCCEEDED, phase = OperationPhase.COMPLETED)
            operations[completed.operationId] = completed
            currentStatus = currentStatus.copy(
                activeOperations = currentStatus.activeOperations.filterNot { it.operationId == completed.operationId },
            )
        }
    }

    private companion object {
        fun operation(id: String, kind: OperationKind, state: OperationState, phase: OperationPhase): Operation = Operation(
            operationId = id,
            kind = kind,
            state = state,
            phase = phase,
            clientId = "android-test",
            clientRequestId = "$id-request",
            createdAt = "2026-12-24T00:00:00Z",
            updatedAt = "2026-12-24T00:00:00Z",
        )
    }
}
