package com.yanglinkui.bochoy.grinder.gateway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.yanglinkui.bochoy.grinder.core.gateway.DiscoveryCandidate
import com.yanglinkui.bochoy.grinder.core.gateway.ObservationBasis
import com.yanglinkui.bochoy.grinder.core.gateway.PhysicalConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** On-device gateway management. All device work goes through the runtime-backed facade. */
class MainActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var visibleScope: CoroutineScope? = null
    private val app by lazy { application as GatewayApplication }
    private val controller by lazy { OperatorController(operatorFacadeFactory(app)) }
    private var tokenVisible = false
    private var localError: String? = null
    private var pendingAction: (() -> Unit)? = null
    private var renderedCandidates: List<DiscoveryCandidate> = emptyList()
    private var confirmationDialog: AlertDialog? = null
    private var diagnosticsClearDialog: AlertDialog? = null
    private var diagnosticsUpdateInFlight = false
    private var renderingDiagnosticsSwitch = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(buildContent())
        updateToken()
        scope.launch {
            findViewById<Switch>(R.id.lan_switch).isChecked = app.settings.listenerConfig().exposeOnLan
            findViewById<Switch>(R.id.boot_switch).isChecked = app.settings.startOnBoot()
            installSettingsListeners()
        }
    }

    override fun onStart() {
        super.onStart()
        val current = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        visibleScope = current
        current.launch {
            controller.state.collect { state -> render(state) }
        }
        current.launch {
            GatewayService.running.collect { running ->
                findViewById<TextView>(R.id.status_text).text = if (running) {
                    "Service running; HTTP admission is open"
                } else {
                    "Service stopped"
                }
            }
        }
        current.launch {
            GatewayService.listener.collect { listener ->
                findViewById<TextView>(R.id.listener_text).text = listener?.let {
                    "Actual listener: $it"
                } ?: "Actual listener: none"
            }
        }
        current.launch {
            GatewayService.error.collect { error ->
                findViewById<TextView>(R.id.service_error_text).text = error.orEmpty()
            }
        }
        current.launch {
            controller.refreshDiagnostics()
        }
        current.launch {
            while (isActive) {
                controller.refreshStatus()
                delay(500)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        revokeExportedUriGrants()
    }

    override fun onStop() {
        confirmationDialog?.dismiss()
        confirmationDialog = null
        controller.cancelDiagnosticsClear()
        diagnosticsClearDialog?.dismiss()
        diagnosticsClearDialog = null
        visibleScope?.cancel()
        visibleScope = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildContent(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.TOP
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        fun heading(label: String) = TextView(this).apply {
            text = label
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(12), 0, dp(4))
        }
        fun text(id: Int, initial: String): TextView = TextView(this).apply {
            this.id = id
            this.text = initial
            textSize = 14f
        }
        fun button(id: Int, label: String, action: () -> Unit): Button = Button(this).apply {
            this.id = id
            text = label
            setOnClickListener { action() }
        }
        fun input(id: Int, label: String): EditText = EditText(this).apply {
            this.id = id
            hint = label
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine()
        }
        fun addRow(vararg views: View) {
            content.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                views.forEach { view ->
                    addView(view, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply {
                        marginStart = dp(2)
                        marginEnd = dp(2)
                    })
                }
            })
        }

        content.addView(TextView(this).apply { text = "Bochoy Grinder Gateway"; textSize = 24f })

        content.addView(heading("Device discovery and binding"))
        addRow(
            button(R.id.discover_button, "Discover CRYSTAL") { withDiscoveryPermission(::discover) },
            button(R.id.bind_selected_button, "Bind selected candidate") {
                launchVisible { controller.bindSelected() }
            },
        )
        content.addView(text(R.id.scan_result_text, "No scan submitted"))
        content.addView(LinearLayout(this).apply {
            id = R.id.candidate_list
            orientation = LinearLayout.VERTICAL
        })
        content.addView(text(R.id.binding_text, "unbound"))
        addRow(
            button(R.id.unbind_button, "Clear binding") { clearBinding() },
            button(R.id.recheck_button, "Test connection (read only)") {
                launchVisible { controller.recheck() }
            },
        )

        content.addView(heading("Device test"))
        addRow(
            input(R.id.target_input, "Target grind 0-1500"),
            input(R.id.motor_input, "Motor 0-1500"),
            input(R.id.feed_input, "Feed 0-150"),
        )
        addRow(
            button(R.id.load_parameters_button, "Synchronize parameters") { loadParameters() },
            button(R.id.smart_start_button, "Smart Start") { prepareSmartStart() },
        )
        content.addView(button(R.id.stop_grinder_button, "Stop grinder now") {
            launchVisible { controller.stopGrinder() }
        })
        content.addView(text(R.id.notice_text, ""))
        content.addView(text(R.id.error_text, ""))

        content.addView(heading("Gateway service (not grinder Stop)"))
        content.addView(text(R.id.status_text, "Service stopped"))
        content.addView(text(R.id.listener_text, "Actual listener: none"))
        content.addView(text(R.id.service_error_text, ""))
        addRow(
            button(R.id.start_service_button, "Start foreground service") { withBluetoothPermission(::startGateway) },
            button(R.id.stop_service_button, "Stop gateway service") { stopGateway() },
        )
        content.addView(Switch(this).apply {
            id = R.id.lan_switch
            text = "Expose HTTP on LAN (default is loopback only)"
        })
        content.addView(Switch(this).apply {
            id = R.id.boot_switch
            text = "Start foreground service after boot"
        })

        content.addView(heading("Gateway credential"))
        content.addView(TextView(this).apply { text = "Bearer token (masked until explicitly shown)" })
        content.addView(text(R.id.token_text, "••••••••••••").apply { typeface = Typeface.MONOSPACE })
        addRow(
            button(R.id.show_token_button, "Show or hide token") {
                tokenVisible = !tokenVisible
                updateToken()
            },
            button(R.id.copy_token_button, "Copy token") { copyToken() },
            button(R.id.rotate_token_button, "Rotate token now") {
                app.credentials.rotate()
                tokenVisible = true
                updateToken()
                Toast.makeText(this, "Old token revoked", Toast.LENGTH_SHORT).show()
            },
        )

        content.addView(heading("Passive status and operation diagnostics"))
        content.addView(button(R.id.refresh_status_button, "Refresh status (no BLE)") {
            launchVisible { controller.refreshStatus() }
        })
        content.addView(text(R.id.physical_status_text, "Physical connection: unknown"))
        content.addView(text(R.id.active_operations_text, "Active operations: unknown"))
        content.addView(text(R.id.ready_text, "Ready revision: unknown"))
        content.addView(text(R.id.observation_text, "Observation: none"))
        content.addView(text(R.id.operation_text, "Operation: none"))
        content.addView(heading("Diagnostic recording and export (no BLE or environment probe)"))
        content.addView(text(R.id.diagnostics_status_text, "Diagnostic recording: unknown"))
        content.addView(Switch(this).apply {
            id = R.id.diagnostics_switch
            text = "Record passive operation evidence for up to 24 hours (default off)"
            setOnCheckedChangeListener { _, enabled ->
                if (renderingDiagnosticsSwitch || diagnosticsUpdateInFlight) return@setOnCheckedChangeListener
                diagnosticsUpdateInFlight = true
                isEnabled = false
                launchVisible {
                    try {
                        controller.setDiagnosticsEnabled(enabled)
                    } finally {
                        diagnosticsUpdateInFlight = false
                        isEnabled = true
                        setDiagnosticsSwitchChecked(controller.state.value.diagnostics?.enabled == true)
                    }
                }
            }
        })
        content.addView(TextView(this).apply {
            text = "Exports can contain nearby device names, Bluetooth addresses, RSSI, service UUIDs, and advertisement data. Review the destination before sharing."
        })
        content.addView(TextView(this).apply {
            text = "FLAG_SECURE protects this screen only; exported files are not protected by it"
        })
        addRow(
            button(R.id.export_diagnostics_button, "Prepare diagnostic ZIP") { confirmDiagnosticExport() },
            button(R.id.clear_diagnostics_button, "Clear retained events") {
                controller.requestDiagnosticsClear()
                confirmDiagnosticsClear()
            },
        )
        addRow(
            button(R.id.save_diagnostics_button, "Save diagnostic ZIP") { saveDiagnosticExport() },
            button(R.id.share_diagnostics_button, "Share diagnostic ZIP") { shareDiagnosticExport() },
        )
        content.addView(text(R.id.export_path_text, "No diagnostic ZIP staged"))
        return ScrollView(this).apply { addView(content, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun confirmDiagnosticExport() {
        AlertDialog.Builder(this)
            .setTitle("Export diagnostic events")
            .setMessage(
                "The ZIP can identify nearby devices and reveal their names, Bluetooth addresses, RSSI, service UUIDs, and advertisements. It may also reveal grinder operation timing. Save or share it only with a trusted recipient.\n\nFLAG_SECURE protects this Activity screen only; it does not protect the exported ZIP."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Prepare ZIP") { _, _ ->
                launchVisible {
                    val bytes = controller.exportDiagnostics() ?: return@launchVisible
                    runCatching { stageDiagnosticZip(bytes) }.onSuccess { staged ->
                        findViewById<TextView>(R.id.export_path_text).text = "App-private staged ZIP: ${staged.name}"
                        controller.state.value.notice?.let {
                            findViewById<TextView>(R.id.notice_text).text = "$it; use Save or Share"
                        }
                    }.onFailure { error ->
                        findViewById<TextView>(R.id.error_text).text = "Diagnostic export staging failed: ${error.javaClass.simpleName}"
                    }
                }
            }
            .show()
    }

    private fun stageDiagnosticZip(bytes: ByteArray): File {
        val directory = File(filesDir, "diagnostic-exports").apply { mkdirs() }
        directory.listFiles()?.forEach { it.delete() }
        return File(directory, "bochoy-diagnostics.zip").apply {
            outputStream().use { it.write(bytes) }
        }
    }

    private fun confirmDiagnosticsClear() {
        diagnosticsClearDialog = AlertDialog.Builder(this)
            .setTitle("Clear diagnostic events")
            .setMessage("Permanently delete retained diagnostic events? The recording enabled/disabled switch will be preserved.")
            .setNegativeButton("Cancel") { _, _ -> controller.cancelDiagnosticsClear() }
            .setPositiveButton("Clear events") { _, _ -> launchVisible { controller.confirmDiagnosticsClear() } }
            .create()
            .apply {
                setOnCancelListener { controller.cancelDiagnosticsClear() }
                setCanceledOnTouchOutside(true)
                show()
            }
    }

    private fun saveDiagnosticExport() {
        val staged = stagedDiagnosticZip() ?: return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/zip"
            putExtra(Intent.EXTRA_TITLE, staged.name)
        }
        runCatching { startActivityForResult(intent, REQUEST_SAVE_DIAGNOSTICS) }
            .onFailure { findViewById<TextView>(R.id.error_text).text = "No system document save target is available" }
    }

    private fun shareDiagnosticExport() {
        val staged = stagedDiagnosticZip() ?: return
        val uri = FileProvider.getUriForFile(this, "$packageName.diagnostics", staged)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = android.content.ClipData.newUri(contentResolver, "Bochoy diagnostic ZIP", uri)
        }
        val chooser = Intent.createChooser(send, "Share diagnostic ZIP only with a trusted recipient")
        @Suppress("DEPRECATION")
        packageManager.queryIntentActivities(send, PackageManager.MATCH_ALL).forEach { target ->
            grantUriPermission(target.activityInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(chooser) }
            .onFailure {
                revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                findViewById<TextView>(R.id.error_text).text = "No system share target is available"
            }
    }

    private fun stagedDiagnosticZip(): File? {
        val staged = File(File(filesDir, "diagnostic-exports"), "bochoy-diagnostics.zip")
        if (!staged.isFile) {
            findViewById<TextView>(R.id.error_text).text = "Prepare a diagnostic ZIP before saving or sharing"
            return null
        }
        return staged
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SAVE_DIAGNOSTICS) {
            if (resultCode != RESULT_OK || data?.data == null) {
                revokeExportedUriGrants()
                return
            }
            val staged = stagedDiagnosticZip() ?: return
            runCatching {
                contentResolver.openOutputStream(data.data!!, "wt")?.use { output ->
                    staged.inputStream().use { it.copyTo(output) }
                } ?: error("Save target could not be opened")
            }.onSuccess {
                findViewById<TextView>(R.id.notice_text).text = "Diagnostic ZIP saved to the selected destination"
            }.onFailure {
                findViewById<TextView>(R.id.error_text).text = "Diagnostic ZIP save failed: ${it.javaClass.simpleName}"
            }
            revokeExportedUriGrants()
        }
    }

    private fun revokeExportedUriGrants() {
        File(File(filesDir, "diagnostic-exports"), "bochoy-diagnostics.zip").takeIf { it.isFile }?.let { staged ->
            val uri = FileProvider.getUriForFile(this, "$packageName.diagnostics", staged)
            revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun setDiagnosticsSwitchChecked(checked: Boolean) {
        renderingDiagnosticsSwitch = true
        try {
            findViewById<Switch>(R.id.diagnostics_switch).isChecked = checked
        } finally {
            renderingDiagnosticsSwitch = false
        }
    }

    private fun render(state: OperatorUiState) {
        if (!diagnosticsUpdateInFlight) {
            setDiagnosticsSwitchChecked(state.diagnostics?.enabled == true)
        }
        findViewById<TextView>(R.id.diagnostics_status_text).text = state.diagnostics?.let {
            "Diagnostic recording: ${if (it.enabled) "enabled until ${it.recordingUntil}" else "disabled"}; " +
                "events=${it.eventCount}; bytes=${it.retainedBytes}; storage=${it.storageState.name.lowercase()}" +
                (it.storageError?.let { error -> "; error=$error" } ?: "")
        } ?: "Diagnostic recording: unknown"
        val status = state.status
        findViewById<TextView>(R.id.binding_text).text = status?.binding?.let { binding ->
            if (binding.state.name == "BOUND") {
                "bound: ${binding.displayName ?: "unnamed grinder"}"
            } else {
                "unbound"
            }
        } ?: "unbound"
        findViewById<TextView>(R.id.scan_result_text).text = when {
            state.scanning -> "Scanning; HTTP acceptance is not a scan result"
            state.discoveryOperationId != null && state.candidates.isEmpty() -> "Scan complete: zero candidates"
            state.candidates.isNotEmpty() -> "Scan complete: ${state.candidates.size} candidate(s)"
            else -> "No scan submitted"
        }
        renderCandidates(state.candidates)
        findViewById<Button>(R.id.bind_selected_button).isEnabled = state.selectedCandidate != null && !state.scanning
        findViewById<TextView>(R.id.notice_text).text = state.notice.orEmpty()
        val lastError = status?.lastError?.let { "${it.code.wireValue}: ${it.message}" }
        findViewById<TextView>(R.id.error_text).text = listOfNotNull(localError, state.error, lastError)
            .distinct().joinToString("\n")
        findViewById<TextView>(R.id.physical_status_text).text = status?.physicalConnection?.let {
            "Physical connection: ${physicalStateLabel(it.state)}; generation=${it.generation}"
        } ?: "Physical connection: unknown"
        findViewById<TextView>(R.id.active_operations_text).text = status?.let {
            if (it.activeOperations.isEmpty()) {
                "Active operations: none"
            } else {
                "Active operations: " + it.activeOperations.joinToString { operation ->
                    "${operation.operationId} ${operation.kind} ${operation.state}/${operation.phase}"
                }
            }
        } ?: "Active operations: unknown"
        findViewById<TextView>(R.id.ready_text).text = status?.ready?.let {
            "Ready revision: ${it.parametersRevision}; target=${it.parameters.targetGrindSetting}, " +
                "motor=${it.parameters.motorSetting}, feed=${it.parameters.feedSetting}; verifiedAt=${it.verifiedAt}"
        } ?: "Ready revision: none"
        findViewById<TextView>(R.id.observation_text).text = status?.observation?.let {
            "Observation basis=${observationBasisLabel(it.basis)}; observedAt=${it.observedAt ?: "none"}; " +
                "generation=${it.connectionGeneration ?: "none"}; device=${it.deviceState}; origin=${it.activityOrigin}; " +
                "target=${it.currentGrindSetting ?: "none"}, motor=${it.motorSetting ?: "none"}, " +
                "feed=${it.feedSetting ?: "none"}"
        } ?: "Observation: none"
        findViewById<TextView>(R.id.operation_text).text = state.operation?.let {
            "Operation ID=${it.operationId}; kind=${it.kind}; state=${it.state.name.lowercase()}; " +
                "phase=${it.phase.name.lowercase()}; Ready revision=${it.parametersRevision ?: "none"}; " +
                "result=${it.result ?: "none"}; error=${it.error?.code?.wireValue ?: "none"}; " +
                "detail=${it.error?.message ?: "none"}"
        } ?: "Operation: none"
    }

    private fun renderCandidates(candidates: List<DiscoveryCandidate>) {
        if (renderedCandidates == candidates) return
        renderedCandidates = candidates
        val list = findViewById<LinearLayout>(R.id.candidate_list)
        list.removeAllViews()
        candidates.forEach { candidate ->
            list.addView(Button(this).apply {
                text = "Select ${candidate.displayName}"
                setOnClickListener { controller.selectCandidate(candidate) }
            })
        }
    }

    private fun installSettingsListeners() {
        findViewById<Switch>(R.id.lan_switch).setOnCheckedChangeListener { _, enabled ->
            scope.launch { app.settings.setLanExposure(enabled) }
            Toast.makeText(this, "Restart the service to apply listener exposure", Toast.LENGTH_LONG).show()
        }
        findViewById<Switch>(R.id.boot_switch).setOnCheckedChangeListener { _, enabled ->
            scope.launch { app.settings.setStartOnBoot(enabled) }
        }
    }

    private fun loadParameters() {
        launchVisible {
            controller.loadParameters(
                findViewById<EditText>(R.id.target_input).text.toString(),
                findViewById<EditText>(R.id.motor_input).text.toString(),
                findViewById<EditText>(R.id.feed_input).text.toString(),
            )
        }
    }

    private fun prepareSmartStart() {
        launchVisible {
            val confirmation = controller.prepareSmartStart() ?: return@launchVisible
            confirmationDialog = AlertDialog.Builder(this@MainActivity)
                .setTitle("Confirm Smart Start")
                .setMessage(
                    "Grinder: ${confirmation.displayName}\n" +
                        "Target grind: ${confirmation.parameters.targetGrindSetting}\n" +
                        "Motor: ${confirmation.parameters.motorSetting}\n" +
                        "Feed: ${confirmation.parameters.feedSetting}\n" +
                        "Ready revision: ${confirmation.parametersRevision}",
                )
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start grinder") { _, _ ->
                    launchVisible { controller.confirmSmartStart(confirmation) }
                }
                .show()
        }
    }

    private fun launchVisible(action: suspend CoroutineScope.() -> Unit) {
        visibleScope?.launch(block = action)
    }

    private fun updateToken() {
        findViewById<TextView>(R.id.token_text).text =
            if (tokenVisible) app.credentials.currentToken() else "••••••••••••"
    }

    private fun copyToken() {
        tokenVisible = true
        updateToken()
        val token = app.credentials.currentToken()
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Bochoy gateway bearer token", token))
        Toast.makeText(this, "Token copied", Toast.LENGTH_SHORT).show()
    }

    private fun startGateway() {
        ContextCompat.startForegroundService(this, Intent(this, GatewayService::class.java))
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
    }

    private fun stopGateway() {
        startService(Intent(this, GatewayService::class.java).setAction(GatewayService.ACTION_STOP))
    }

    private fun withBluetoothPermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 31 || ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            pendingAction = action
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN), REQUEST_BLUETOOTH)
        }
    }

    private fun withDiscoveryPermission(action: () -> Unit) {
        val permission = if (Build.VERSION.SDK_INT >= 31) Manifest.permission.BLUETOOTH_SCAN else Manifest.permission.ACCESS_FINE_LOCATION
        if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
            withBluetoothPermission(action)
        } else {
            pendingAction = action
            requestPermissions(arrayOf(permission), REQUEST_DISCOVERY)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val action = pendingAction
        pendingAction = null
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            localError = null
            action?.invoke()
        } else {
            localError =
                "Bluetooth permission denied; grant Nearby devices or Location permission to discover a CRYSTAL grinder"
            findViewById<TextView>(R.id.error_text).text = localError
        }
    }

    private fun discover() {
        launchVisible { controller.discover() }
    }

    private fun clearBinding() {
        launchVisible { controller.unbind() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun observationBasisLabel(basis: ObservationBasis): String = when (basis) {
        ObservationBasis.LIVE_NOTIFICATION -> "liveNotification"
        ObservationBasis.ACTIVE_READ -> "activeRead"
        ObservationBasis.LAST_KNOWN -> "lastKnown"
        ObservationBasis.NONE -> "none"
    }

    private fun physicalStateLabel(state: PhysicalConnectionState): String = when (state) {
        PhysicalConnectionState.DISCONNECTED -> "disconnected"
        PhysicalConnectionState.CONNECTING -> "connecting"
        PhysicalConnectionState.CONNECTED -> "connected"
        PhysicalConnectionState.DISCONNECTING -> "disconnecting"
        PhysicalConnectionState.RELEASE_UNCONFIRMED -> "releaseUnconfirmed"
    }

    companion object {
        /** Overridden only by androidTest assembly; production always uses the process runtime. */
        @Volatile internal var operatorFacadeFactory: (GatewayApplication) -> OperatorFacade = {
            RuntimeOperatorFacade(it.runtime, it.diagnostics)
        }
        const val REQUEST_BLUETOOTH = 1
        const val REQUEST_DISCOVERY = 2
        const val REQUEST_NOTIFICATIONS = 3
        const val REQUEST_SAVE_DIAGNOSTICS = 4
    }
}
