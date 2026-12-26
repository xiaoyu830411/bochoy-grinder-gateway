package com.yanglinkui.bochoy.grinder.core.gateway

import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticEvent
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticSink
import java.io.File
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

fun interface DiagnosticsClock {
    fun now(): Instant
}

object SystemDiagnosticsClock : DiagnosticsClock {
    override fun now(): Instant = Instant.now()
}

@Serializable
enum class DiagnosticStorageState {
    @SerialName("ok") OK,
    @SerialName("degraded") DEGRADED,
}

@Serializable
data class DiagnosticsStatus(
    val contractVersion: Int = 1,
    val enabled: Boolean,
    val enabledAt: String?,
    val recordingUntil: String?,
    val storageState: DiagnosticStorageState,
    val eventCount: Long,
    val retainedBytes: Long,
    val oldestEventAt: String?,
    val newestEventAt: String?,
    val storageError: String?,
)

@Serializable
data class DiagnosticsUpdate(val enabled: Boolean)

interface DiagnosticsService : DiagnosticSink {
    fun status(): DiagnosticsStatus
    fun setEnabled(enabled: Boolean): DiagnosticsStatus
    fun clear(): DiagnosticsStatus
    fun exportZip(): ByteArray
}

fun interface DiagnosticsAutoStopScheduler {
    fun schedule(delayMillis: Long, action: () -> Unit)
}

fun interface DiagnosticsRecordExecutor {
    /** Nonblocking enqueue. False means the bounded queue or its worker is unavailable. */
    fun execute(action: () -> Unit): Boolean
}

private object QueuedDiagnosticsRecordExecutor : DiagnosticsRecordExecutor {
    private val executor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(256),
    ) { runnable -> Thread(runnable, "bochoy-diagnostics-recorder").apply { isDaemon = true } }

    override fun execute(action: () -> Unit): Boolean = try {
        executor.execute(action)
        true
    } catch (_: RejectedExecutionException) {
        false
    }
}

private object ExecutorDiagnosticsAutoStopScheduler : DiagnosticsAutoStopScheduler {
    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "bochoy-diagnostics-auto-stop").apply { isDaemon = true }
    }

    override fun schedule(delayMillis: Long, action: () -> Unit) {
        executor.schedule(action, delayMillis, TimeUnit.MILLISECONDS)
    }
}

/** App-private persistent diagnostic recording. Recording is disabled until explicitly enabled. */
class FileDiagnosticsStore(
    private val directory: File,
    private val clock: DiagnosticsClock = SystemDiagnosticsClock,
    private val maxRetainedBytes: Int = DEFAULT_MAX_RETAINED_BYTES,
    private val secretValues: () -> Set<String> = { emptySet() },
    private val autoStopScheduler: DiagnosticsAutoStopScheduler = ExecutorDiagnosticsAutoStopScheduler,
    private val recordExecutor: DiagnosticsRecordExecutor = QueuedDiagnosticsRecordExecutor,
) : DiagnosticsService {
    @Serializable
    private data class State(
        val enabled: Boolean = false,
        val enabledAt: String? = null,
        val recordingUntil: String? = null,
        val nextSequence: Long = 1,
    )

    private val json = Json { encodeDefaults = true }
    private val stateFile = File(directory, "diagnostics-state.json")
    private val eventsFile = File(directory, "events.jsonl")
    private val lock = Any()
    private val sanitizer = DiagnosticSanitizer(secretValues)
    @Volatile private var storageErrorText: String? = null
    private var state: State = loadState()
    private var events: List<DiagnosticEvent> = loadEvents()
    @Volatile private var recordingEnabled: Boolean = state.enabled

    init {
        synchronized(lock) {
            val recoveredSequence = maxOf(state.nextSequence, (events.maxOfOrNull { it.sequence } ?: 0L) + 1L)
            if (recoveredSequence != state.nextSequence) {
                val recovered = state.copy(nextSequence = recoveredSequence)
                try {
                    writeState(recovered)
                } catch (_: Throwable) {
                    storageErrorText = "Diagnostic sequence recovery could not be persisted; records may be incomplete"
                }
                state = recovered
            }
            pruneEvents()
            scheduleAutoStop()
        }
    }

    private fun loadState(): State {
        if (!stateFile.exists()) return State()
        return try {
            val decoded = json.decodeFromString(State.serializer(), stateFile.readText(Charsets.UTF_8))
            if (decoded.nextSequence <= 0) throw PersistenceException("Invalid diagnostic recording state")
            decoded.enabledAt?.let(Instant::parse)
            decoded.recordingUntil?.let(Instant::parse)
            if (decoded.enabled && (decoded.enabledAt == null || decoded.recordingUntil == null)) {
                throw PersistenceException("Incomplete diagnostic recording state")
            }
            decoded
        } catch (_: Throwable) {
            storageErrorText = "Diagnostic recording state is unavailable; recording is disabled"
            State()
        }
    }

    private fun loadEvents(): List<DiagnosticEvent> {
        if (!eventsFile.exists()) return emptyList()
        var highestSequence = state.nextSequence - 1
        return try {
            val sequences = mutableSetOf<Long>()
            eventsFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.map { line ->
                val event = json.decodeFromString(DiagnosticEvent.serializer(), line)
                if (event.sequence <= 0 || !sequences.add(event.sequence)) {
                    throw PersistenceException("Invalid diagnostic event history")
                }
                highestSequence = maxOf(highestSequence, event.sequence)
                Instant.parse(event.timestamp)
                event
            }.sortedBy { it.sequence }
        } catch (_: Throwable) {
            val disabled = state.copy(
                enabled = false,
                enabledAt = null,
                recordingUntil = null,
                nextSequence = maxOf(state.nextSequence, highestSequence + 1),
            )
            try {
                writeState(disabled)
            } catch (_: Throwable) {
                // The static degraded status below is sufficient; never expose parser or I/O details.
            }
            state = disabled
            storageErrorText = "Diagnostic event history is unavailable; recording is disabled and records may be incomplete"
            emptyList()
        }
    }

    private fun encoded(event: DiagnosticEvent): String =
        json.encodeToString(DiagnosticEvent.serializer(), event) + "\n"

    override fun status(): DiagnosticsStatus {
        flushRecords()
        return synchronized(lock) { statusLocked() }
    }

    private fun statusLocked(): DiagnosticsStatus {
        expireIfNeeded()
        pruneEvents()
        return DiagnosticsStatus(
            enabled = state.enabled,
            enabledAt = state.enabledAt,
            recordingUntil = state.recordingUntil,
            storageState = if (storageErrorText == null) DiagnosticStorageState.OK else DiagnosticStorageState.DEGRADED,
            eventCount = events.size.toLong(),
            retainedBytes = events.sumOf { encoded(it).toByteArray(Charsets.UTF_8).size.toLong() },
            oldestEventAt = events.firstOrNull()?.timestamp,
            newestEventAt = events.lastOrNull()?.timestamp,
            storageError = storageErrorText,
        )
    }

    override fun setEnabled(enabled: Boolean): DiagnosticsStatus {
        flushRecords()
        return synchronized(lock) {
            expireIfNeeded()
            if (enabled == state.enabled) return@synchronized statusLocked()
            val now = clock.now()
            val updated = if (enabled) {
                State(enabled = true, enabledAt = now.toString(), recordingUntil = now.plusSeconds(24 * 60 * 60).toString(), nextSequence = state.nextSequence)
            } else {
                state.copy(enabled = false, enabledAt = null, recordingUntil = null)
            }
            writeState(updated)
            state = updated
            recordingEnabled = updated.enabled
            if (enabled) scheduleAutoStop()
            statusLocked()
        }
    }

    override fun exportZip(): ByteArray {
        flushRecords()
        return synchronized(lock) {
        val current = statusLocked()
        val snapshot = events.sortedBy { it.sequence }
        val manifest = buildJsonObject {
            put("formatVersion", 1)
            put("schemaVersion", 1)
            put("exportedAt", clock.now().toString())
            put("implementation", "android")
            put("implementationVersion", "1.0.0")
            put("eventCount", snapshot.size)
            put("redaction", "Recursive credential exclusion; nearby identifiers and radio observations may remain")
        }.toString()
        val operationCounts = snapshot.groupingBy { it.operationId ?: "unassociated" }.eachCount().toSortedMap()
        val categoryCounts = snapshot.groupingBy { it.category.name.lowercase() }.eachCount().toSortedMap()
        val summary = buildString {
            appendLine("Bochoy Android passive diagnostics")
            appendLine("enabled=${current.enabled}")
            appendLine("recordingUntil=${current.recordingUntil ?: "none"}")
            appendLine("storageState=${current.storageState.name.lowercase()}")
            appendLine("eventCount=${snapshot.size}")
            appendLine("retainedBytes=${current.retainedBytes}")
            appendLine("oldestEventAt=${current.oldestEventAt ?: "none"}")
            appendLine("newestEventAt=${current.newestEventAt ?: "none"}")
            appendLine("Privacy: nearby device identifiers and radio observations may remain; credentials are excluded.")
            appendLine("Operations:")
            operationCounts.forEach { (id, count) -> appendLine("$id=$count") }
            appendLine("Categories:")
            categoryCounts.forEach { (category, count) -> appendLine("$category=$count") }
        }
        val eventLines = snapshot.joinToString(separator = "") { encoded(it) }
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            fun entry(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(sanitizer.exportText(content).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("manifest.json", manifest)
            entry("summary.txt", summary)
            entry("events.jsonl", eventLines)
        }
        output.toByteArray()
        }
    }

    override fun clear(): DiagnosticsStatus {
        flushRecords()
        return synchronized(lock) {
            try {
                writeEvents(emptyList())
            } catch (_: Throwable) {
                storageErrorText = "Diagnostic events could not be cleared; records may be incomplete"
                return@synchronized statusLocked()
            }
            events = emptyList()
            storageErrorText = null
            statusLocked()
        }
    }

    override fun record(observation: DiagnosticObservation) {
        if (!recordingEnabled) return
        val timestamp = clock.now().toString()
        val accepted = try {
            recordExecutor.execute { persist(observation, timestamp) }
        } catch (_: Throwable) {
            false
        }
        if (!accepted) storageErrorText = "Diagnostic record queue is unavailable; records may be incomplete"
    }

    private fun persist(observation: DiagnosticObservation, timestamp: String): Unit = synchronized(lock) {
        expireIfNeeded()
        pruneEvents()
        if (!state.enabled) return@synchronized
        try {
            val clean = sanitizer.observation(observation)
            val event = DiagnosticEvent(
                sequence = state.nextSequence,
                timestamp = timestamp,
                level = clean.level,
                category = clean.category,
                event = clean.event,
                operationId = clean.operationId,
                connectionGeneration = clean.connectionGeneration,
                adapterId = clean.adapterId,
                platformDeviceId = clean.platformDeviceId,
                elapsedMillis = clean.elapsedMillis,
                details = clean.details,
            )
            val updatedState = state.copy(nextSequence = state.nextSequence + 1)
            writeState(updatedState)
            state = updatedState
            val updatedEvents = events + event
            writeEvents(updatedEvents)
            events = updatedEvents
            pruneEvents()
        } catch (_: Throwable) {
            storageErrorText = "Diagnostic event storage failed; records may be incomplete"
        }
    }

    private fun flushRecords() {
        val completed = CountDownLatch(1)
        val accepted = try {
            recordExecutor.execute { completed.countDown() }
        } catch (_: Throwable) {
            false
        }
        if (!accepted) {
            storageErrorText = "Diagnostic record queue is unavailable; records may be incomplete"
            return
        }
        try {
            if (!completed.await(5, TimeUnit.SECONDS)) {
                storageErrorText = "Diagnostic record queue did not drain; records may be incomplete"
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            storageErrorText = "Diagnostic record queue drain was interrupted; records may be incomplete"
        }
    }

    private fun expireIfNeeded() {
        val until = state.recordingUntil ?: return
        if (!state.enabled || clock.now().isBefore(Instant.parse(until))) return
        val updated = state.copy(enabled = false, enabledAt = null, recordingUntil = null)
        try {
            writeState(updated)
        } catch (_: Throwable) {
            storageErrorText = "Diagnostic recording state could not be persisted; records may be incomplete"
        }
        state = updated
        recordingEnabled = updated.enabled
    }

    private fun scheduleAutoStop() {
        if (!state.enabled) return
        val until = state.recordingUntil ?: return
        val remaining = java.time.Duration.between(clock.now(), Instant.parse(until)).toMillis().coerceAtLeast(0)
        autoStopScheduler.schedule(remaining) {
            synchronized(lock) { expireIfNeeded() }
        }
    }

    private fun pruneEvents() {
        val cutoff = clock.now().minusSeconds(7 * 24 * 60 * 60)
        val retained = events.filterNot { Instant.parse(it.timestamp).isBefore(cutoff) }.toMutableList()
        while (retained.isNotEmpty() && retained.sumOf { encoded(it).toByteArray(Charsets.UTF_8).size.toLong() } > maxRetainedBytes) {
            retained.removeAt(0)
        }
        if (retained.size == events.size) return
        try {
            writeEvents(retained)
        } catch (_: Throwable) {
            storageErrorText = "Diagnostic retention cleanup failed; records may be incomplete"
        }
        events = retained
    }

    private fun writeState(updated: State) {
        writeAtomically(stateFile, json.encodeToString(State.serializer(), updated).toByteArray(Charsets.UTF_8))
    }

    private fun writeEvents(updated: List<DiagnosticEvent>) {
        val bytes = updated.joinToString(separator = "") { encoded(it) }.toByteArray(Charsets.UTF_8)
        writeAtomically(eventsFile, bytes)
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        try {
            if (!directory.exists() && !directory.mkdirs()) throw PersistenceException("Cannot create private diagnostics directory")
            val temporary = File(directory, "${target.name}.tmp")
            FileOutputStream(temporary, false).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (error: Throwable) {
            throw if (error is PersistenceException) error else PersistenceException("Cannot persist diagnostics", error)
        }
    }

    companion object {
        const val DEFAULT_MAX_RETAINED_BYTES: Int = 10 * 1024 * 1024
    }
}
