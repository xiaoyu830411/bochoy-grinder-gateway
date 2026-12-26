package com.yanglinkui.bochoy.grinder.core.gateway

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsStoreTest {
    private class FakeClock(private var instant: Instant) : DiagnosticsClock {
        override fun now(): Instant = instant
        fun advanceTo(value: Instant) { instant = value }
    }

    private fun temporaryDirectory(): File = Files.createTempDirectory("android-diagnostics-test").toFile()

    private fun exportedEvents(store: FileDiagnosticsStore): List<JsonObject> {
        var eventLines = ""
        ZipInputStream(ByteArrayInputStream(store.exportZip())).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.name == "events.jsonl") eventLines = String(zip.readBytes(), Charsets.UTF_8)
            }
        }
        return eventLines.lines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
    }

    @Test
    fun `semantic event corruption fails closed with a warning and never reuses its sequence`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val original = FileDiagnosticsStore(directory, clock)
        original.setEnabled(true)
        original.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "before-corruption"))
        assertEquals(1, original.status().eventCount)
        val event = Json.parseToJsonElement(directory.resolve("events.jsonl").readLines().single()).jsonObject.toMutableMap()
        event["sequence"] = JsonPrimitive(40)
        event["timestamp"] = JsonPrimitive("not-rfc3339")
        directory.resolve("events.jsonl").writeText(JsonObject(event).toString() + "\n")

        val reopened = runCatching { FileDiagnosticsStore(directory, clock) }
        assertTrue("semantic corruption must not escape construction: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        val store = reopened.getOrThrow()
        val degraded = store.status()
        assertFalse(degraded.enabled)
        assertEquals(DiagnosticStorageState.DEGRADED, degraded.storageState)
        assertEquals("Diagnostic event history is unavailable; recording is disabled and records may be incomplete", degraded.storageError)
        assertFalse(degraded.storageError.orEmpty().contains("not-rfc3339"))

        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "after-recovery"))
        assertEquals(listOf(41), exportedEvents(store).map { it.getValue("sequence").jsonPrimitive.content.toInt() })
    }

    @Test
    fun `semantic state corruption preserves valid history with a warning and recovers its next sequence`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val original = FileDiagnosticsStore(directory, clock)
        original.setEnabled(true)
        original.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "retained"))
        assertEquals(1, original.status().eventCount)
        val event = Json.parseToJsonElement(directory.resolve("events.jsonl").readLines().single()).jsonObject.toMutableMap()
        event["sequence"] = JsonPrimitive(9)
        directory.resolve("events.jsonl").writeText(JsonObject(event).toString() + "\n")
        directory.resolve("diagnostics-state.json").writeText(
            """{"enabled":true,"enabledAt":"not-rfc3339","recordingUntil":"not-rfc3339","nextSequence":0}""",
        )

        val reopened = runCatching { FileDiagnosticsStore(directory, clock) }
        assertTrue("semantic state corruption must not escape construction: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        val store = reopened.getOrThrow()
        val degraded = store.status()
        assertFalse(degraded.enabled)
        assertEquals(1, degraded.eventCount)
        assertEquals(DiagnosticStorageState.DEGRADED, degraded.storageState)
        assertEquals("Diagnostic recording state is unavailable; recording is disabled", degraded.storageError)
        assertFalse(degraded.storageError.orEmpty().contains("not-rfc3339"))

        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "after-state-recovery"))
        assertEquals(listOf(9, 10), exportedEvents(store).map { it.getValue("sequence").jsonPrimitive.content.toInt() })
    }

    @Test
    fun `duplicate persisted sequences fail closed and recovery advances above the duplicate`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val original = FileDiagnosticsStore(directory, clock)
        original.setEnabled(true)
        repeat(2) {
            original.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "event-$it"))
        }
        assertEquals(2, original.status().eventCount)
        val duplicated = directory.resolve("events.jsonl").readLines().map { line ->
            val event = Json.parseToJsonElement(line).jsonObject.toMutableMap()
            event["sequence"] = JsonPrimitive(12)
            JsonObject(event).toString()
        }
        directory.resolve("events.jsonl").writeText(duplicated.joinToString(separator = "\n", postfix = "\n") { it })

        val store = FileDiagnosticsStore(directory, clock)
        val degraded = store.status()
        assertFalse(degraded.enabled)
        assertEquals(0, degraded.eventCount)
        assertEquals(DiagnosticStorageState.DEGRADED, degraded.storageState)
        assertEquals("Diagnostic event history is unavailable; recording is disabled and records may be incomplete", degraded.storageError)

        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "after-duplicates"))
        assertEquals(directory.resolve("diagnostics-state.json").readText(), listOf(13), exportedEvents(store).map { it.getValue("sequence").jsonPrimitive.content.toInt() })
    }

    @Test
    fun `event storage failure is isolated and a later successful append does not hide the loss`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        directory.resolve("events.jsonl.tmp").mkdir()

        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "dropped"))
        val degraded = store.status()
        assertTrue(degraded.enabled)
        assertEquals(DiagnosticStorageState.DEGRADED, degraded.storageState)
        assertEquals(0, degraded.eventCount)
        assertEquals("Diagnostic event storage failed; records may be incomplete", degraded.storageError)

        directory.resolve("events.jsonl.tmp").delete()
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "recorded"))
        val recovered = store.status()
        assertEquals(DiagnosticStorageState.DEGRADED, recovered.storageState)
        assertEquals("Diagnostic event storage failed; records may be incomplete", recovered.storageError)
        assertEquals(1, recovered.eventCount)
    }

    @Test
    fun `open recovers next sequence above the maximum retained event before appending`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        repeat(7) { index ->
            store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "event-$index"))
        }
        assertEquals(7, store.status().eventCount)
        val stateFile = directory.resolve("diagnostics-state.json")
        stateFile.writeText(stateFile.readText().replace("\"nextSequence\":8", "\"nextSequence\":1"))

        val restarted = FileDiagnosticsStore(directory, clock)
        restarted.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "after-stale-state"))
        assertEquals(8, restarted.status().eventCount)
        val last = kotlinx.serialization.json.Json.parseToJsonElement(
            directory.resolve("events.jsonl").readLines().last(),
        ).jsonObject
        assertEquals(8, last.getValue("sequence").jsonPrimitive.content.toInt())
    }

    @Test
    fun `event write failure advances persisted sequence so restart cannot reuse it`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        directory.resolve("events.jsonl.tmp").mkdir()
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "dropped"))
        assertEquals(DiagnosticStorageState.DEGRADED, store.status().storageState)
        directory.resolve("events.jsonl.tmp").delete()

        val restarted = FileDiagnosticsStore(directory, clock)
        restarted.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "after-restart"))
        assertEquals(1, restarted.status().eventCount)
        val event = kotlinx.serialization.json.Json.parseToJsonElement(
            directory.resolve("events.jsonl").readLines().single(),
        ).jsonObject
        assertEquals(2, event.getValue("sequence").jsonPrimitive.content.toInt())
    }

    @Test
    fun `record defers storage work and queue rejection is sticky until a successful clear`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val pending = mutableListOf<() -> Unit>()
        var paused = false
        val executor = DiagnosticsRecordExecutor { action: () -> Unit ->
            if (paused) {
                pending += action
                true
            } else {
                action()
                true
            }
        }
        val store = FileDiagnosticsStore(directory, clock, recordExecutor = executor)
        store.setEnabled(true)
        paused = true

        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "deferred"))
        assertEquals(1, pending.size)
        assertFalse(directory.resolve("events.jsonl").exists())

        paused = false
        pending.forEach { it() }
        pending.clear()
        assertEquals(1, store.status().eventCount)

        val rejecting = FileDiagnosticsStore(
            temporaryDirectory(), clock,
            recordExecutor = DiagnosticsRecordExecutor { false },
        )
        rejecting.setEnabled(true)
        rejecting.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "rejected"))
        assertEquals(DiagnosticStorageState.DEGRADED, rejecting.status().storageState)
    }

    @Test
    fun `real bounded executor saturation rejects records without blocking management status`() {
        val workerStarted = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val pool = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(1))
        val executor = DiagnosticsRecordExecutor { action ->
            try {
                pool.execute(action)
                true
            } catch (_: RejectedExecutionException) {
                false
            }
        }
        val store = FileDiagnosticsStore(temporaryDirectory(), FakeClock(Instant.parse("2026-12-25T00:00:00Z")), recordExecutor = executor)
        store.setEnabled(true)
        try {
            pool.execute {
                workerStarted.countDown()
                try {
                    releaseWorker.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            assertTrue(workerStarted.await(1, TimeUnit.SECONDS))
            pool.execute { } // The single worker is latched and its one-element queue is now full.

            val recordStarted = System.nanoTime()
            store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "saturated"))
            val recordMillis = (System.nanoTime() - recordStarted) / 1_000_000L
            assertTrue("record blocked for ${recordMillis}ms", recordMillis < 1_000)

            val statusStarted = System.nanoTime()
            val saturated = store.status()
            val statusMillis = (System.nanoTime() - statusStarted) / 1_000_000L
            assertTrue("full-queue status waited for a drain: ${statusMillis}ms", statusMillis < 1_000)
            assertEquals(DiagnosticStorageState.DEGRADED, saturated.storageState)
            assertEquals("Diagnostic record queue is unavailable; records may be incomplete", saturated.storageError)

            releaseWorker.countDown()
            val drained = CountDownLatch(1)
            pool.execute { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))
            val later = store.status()
            assertEquals("a successful later queue drain erased earlier queue loss", DiagnosticStorageState.DEGRADED, later.storageState)
        } finally {
            releaseWorker.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `failed clear returns and retains a static degraded status without discarding readable events`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "retained-after-failed-clear"))
        assertEquals(1, store.status().eventCount)
        directory.resolve("events.jsonl.tmp").mkdir()

        val result = runCatching { store.clear() }
        assertTrue("clear persistence failure must not escape the management API: ${result.exceptionOrNull()}", result.isSuccess)
        val failed = result.getOrThrow()
        assertTrue(failed.enabled)
        assertEquals(1, failed.eventCount)
        assertEquals(DiagnosticStorageState.DEGRADED, failed.storageState)
        assertEquals("Diagnostic events could not be cleared; records may be incomplete", failed.storageError)
        assertFalse(failed.storageError.orEmpty().contains("events.jsonl.tmp"))

        val subsequent = store.status()
        assertEquals(DiagnosticStorageState.DEGRADED, subsequent.storageState)
        assertEquals("Diagnostic events could not be cleared; records may be incomplete", subsequent.storageError)
        assertEquals(1, subsequent.eventCount)
    }

    @Test
    fun `successful clear resets the dropped record warning without changing the recording switch`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        directory.resolve("events.jsonl.tmp").mkdir()
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.OPERATION, "dropped"))
        assertEquals(DiagnosticStorageState.DEGRADED, store.status().storageState)
        directory.resolve("events.jsonl.tmp").delete()

        val cleared = store.clear()
        assertTrue(cleared.enabled)
        assertEquals(DiagnosticStorageState.OK, cleared.storageState)
        assertNull(cleared.storageError)
        assertEquals(0, cleared.eventCount)
    }

    @Test
    fun `clear removes retained events but preserves the enabled recording window`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.CANDIDATE, "nearby"))

        val cleared = store.clear()
        assertTrue(cleared.enabled)
        assertEquals("2026-12-26T00:00:00Z", cleared.recordingUntil)
        assertEquals(0, cleared.eventCount)
        assertEquals(0, cleared.retainedBytes)
        assertNull(cleared.oldestEventAt)
        assertNull(cleared.newestEventAt)
        assertEquals(cleared, FileDiagnosticsStore(directory, clock).status())
    }

    @Test
    fun `byte retention evicts oldest whole JSONL events and defaults to 10 MiB`() {
        assertEquals(10 * 1024 * 1024, FileDiagnosticsStore.DEFAULT_MAX_RETAINED_BYTES)
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock, maxRetainedBytes = 1_400)
        store.setEnabled(true)
        repeat(3) { index ->
            clock.advanceTo(Instant.parse("2026-12-25T00:00:0${index}Z"))
            store.record(DiagnosticObservation(
                DiagnosticLevel.INFO,
                DiagnosticCategory.GATT,
                "event-$index",
                details = JsonObject(mapOf("valueHex" to JsonPrimitive("AB".repeat(150)))),
            ))
        }

        val status = store.status()
        assertEquals(2, status.eventCount)
        assertTrue(status.retainedBytes <= 1_400)
        assertEquals("2026-12-25T00:00:01Z", status.oldestEventAt)
        assertEquals("2026-12-25T00:00:02Z", status.newestEventAt)
        val persisted = directory.resolve("events.jsonl").readLines()
        assertEquals(2, persisted.size)
        assertTrue(persisted.all { it.startsWith("{") && it.endsWith("}") })
        assertTrue(persisted.none { it.contains("event-0") })
    }

    @Test
    fun `events older than seven days are evicted as whole records at passive status and restart`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-18T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "old"))
        assertEquals(1, store.status().eventCount)

        clock.advanceTo(Instant.parse("2026-12-24T00:00:00Z"))
        store.setEnabled(true)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "retained"))
        assertEquals(2, store.status().eventCount)

        clock.advanceTo(Instant.parse("2026-12-26T00:00:00Z"))
        val status = store.status()
        assertEquals(1, status.eventCount)
        assertEquals("2026-12-24T00:00:00Z", status.oldestEventAt)
        assertEquals("2026-12-24T00:00:00Z", status.newestEventAt)
        assertEquals(status, FileDiagnosticsStore(directory, clock).status())
    }

    @Test
    fun `automatic expiry closes the nonblocking record gate and disable remains idempotent`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val executions = AtomicInteger()
        val executor = DiagnosticsRecordExecutor { action ->
            executions.incrementAndGet()
            action()
            true
        }
        val store = FileDiagnosticsStore(directory, clock, recordExecutor = executor)
        store.setEnabled(true)
        clock.advanceTo(Instant.parse("2026-12-26T00:00:00Z"))
        assertFalse(store.status().enabled)
        executions.set(0)

        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "after-expiry"))

        assertEquals("expired recording still enqueued work", 0, executions.get())
        store.setEnabled(false)
        val managementFlushCount = executions.get()
        assertEquals("idempotent disable should perform only its management barrier", 1, managementFlushCount)
        store.record(DiagnosticObservation(DiagnosticLevel.INFO, DiagnosticCategory.SCAN, "after-idempotent-disable"))
        assertEquals(managementFlushCount, executions.get())
    }

    @Test
    fun `recording expires after 24 hours without deleting existing events and survives restart`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)
        store.setEnabled(true)
        store.record(DiagnosticObservation(
            level = DiagnosticLevel.INFO,
            category = DiagnosticCategory.OPERATION,
            event = "completed",
            operationId = "operation-1",
            elapsedMillis = 42,
            details = JsonObject(mapOf("outcome" to JsonPrimitive("discovered"))),
        ))

        val recorded = store.status()
        assertEquals(1, recorded.eventCount)
        assertTrue(recorded.retainedBytes > 0)
        assertEquals("2026-12-25T00:00:00Z", recorded.oldestEventAt)
        assertEquals("2026-12-25T00:00:00Z", recorded.newestEventAt)
        assertEquals(recorded, FileDiagnosticsStore(directory, clock).status())

        clock.advanceTo(Instant.parse("2026-12-26T00:00:00Z"))
        val expired = store.status()
        assertFalse(expired.enabled)
        assertNull(expired.enabledAt)
        assertNull(expired.recordingUntil)
        assertEquals(1, expired.eventCount)
        store.record(DiagnosticObservation(DiagnosticLevel.ERROR, DiagnosticCategory.SCAN, "mustNotBeRecorded"))
        assertEquals(1, store.status().eventCount)
    }

    @Test
    fun `explicit enable persists a 24 hour recording window across restart and disable preserves it`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val store = FileDiagnosticsStore(directory, clock)

        val enabled = store.setEnabled(true)
        assertTrue(enabled.enabled)
        assertEquals("2026-12-25T00:00:00Z", enabled.enabledAt)
        assertEquals("2026-12-26T00:00:00Z", enabled.recordingUntil)

        val restarted = FileDiagnosticsStore(directory, clock)
        assertEquals(enabled, restarted.status())
        val disabled = restarted.setEnabled(false)
        assertFalse(disabled.enabled)
        assertNull(disabled.enabledAt)
        assertNull(disabled.recordingUntil)
        assertEquals(enabled.copy(enabled = false, enabledAt = null, recordingUntil = null), disabled)
    }

    @Test
    fun `enabled recording schedules automatic stop and restart schedules only the remaining window`() {
        val directory = temporaryDirectory()
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val schedules = mutableListOf<Pair<Long, () -> Unit>>()
        val scheduler = DiagnosticsAutoStopScheduler { delayMillis, action -> schedules += delayMillis to action }
        val store = FileDiagnosticsStore(directory, clock, autoStopScheduler = scheduler)
        store.setEnabled(true)
        assertEquals(listOf(24 * 60 * 60 * 1000L), schedules.map { it.first })

        clock.advanceTo(Instant.parse("2026-12-25T01:00:00Z"))
        FileDiagnosticsStore(directory, clock, autoStopScheduler = scheduler)
        assertEquals(23 * 60 * 60 * 1000L, schedules.last().first)

        clock.advanceTo(Instant.parse("2026-12-26T00:00:00Z"))
        schedules.last().second.invoke()
        val stopped = store.status()
        assertFalse(stopped.enabled)
        assertNull(stopped.recordingUntil)
    }

    @Test
    fun `corrupt state and events fail closed and degraded without exposing parser details`() {
        val clock = FakeClock(Instant.parse("2026-12-25T00:00:00Z"))
        val corruptState = temporaryDirectory()
        corruptState.resolve("diagnostics-state.json").writeText("{sensitive-state-parse-detail")
        val corruptEvents = temporaryDirectory()
        val original = FileDiagnosticsStore(corruptEvents, clock)
        original.setEnabled(true)
        corruptEvents.resolve("events.jsonl").writeText("sensitive-event-parse-detail\n")

        val constructed = listOf(corruptState, corruptEvents).map { directory ->
            runCatching { FileDiagnosticsStore(directory, clock) }
        }
        assertTrue("Both corrupted stores must open without blocking app composition: $constructed", constructed.all { it.isSuccess })
        val statuses = constructed.map { it.getOrThrow().status() }
        assertTrue(statuses.all { !it.enabled })
        assertTrue(statuses.all { it.storageState == DiagnosticStorageState.DEGRADED })
        assertTrue(statuses.all { it.storageError != null })
        assertTrue(statuses.none { it.storageError.orEmpty().contains("sensitive") })
        assertTrue(statuses.none { it.storageError.orEmpty().contains("parse") })
    }

    @Test
    fun `new and upgraded stores are default off with an empty passive status`() {
        val store = FileDiagnosticsStore(temporaryDirectory(), FakeClock(Instant.parse("2026-12-25T00:00:00Z")))

        assertEquals(
            DiagnosticsStatus(
                enabled = false,
                enabledAt = null,
                recordingUntil = null,
                storageState = DiagnosticStorageState.OK,
                eventCount = 0,
                retainedBytes = 0,
                oldestEventAt = null,
                newestEventAt = null,
                storageError = null,
            ),
            store.status(),
        )
    }
}
