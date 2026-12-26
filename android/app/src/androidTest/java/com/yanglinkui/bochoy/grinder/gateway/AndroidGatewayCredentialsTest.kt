package com.yanglinkui.bochoy.grinder.gateway

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticCategory
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticLevel
import com.yanglinkui.bochoy.grinder.core.ble.DiagnosticObservation
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidGatewayCredentialsTest {
    @Test
    fun tokenPersistsEncryptedAndRotationImmediatelyRevokesTheOldValue() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val namespace = "instrumentation-credentials"
        context.getSharedPreferences(namespace, 0).edit().clear().commit()
        val first = AndroidGatewayCredentials(context, namespace)
        val original = first.currentToken()
        assertTrue(original.length >= 43)
        assertTrue(first.matches(original))
        assertTrue(original == AndroidGatewayCredentials(context, namespace).currentToken())
        val persisted = context.getSharedPreferences(namespace, 0).all.values.joinToString(" ")
        assertFalse(persisted.contains(original))

        val rotated = first.rotate()
        assertTrue(original != rotated)
        assertFalse(first.matches(original))
        assertTrue(AndroidGatewayCredentials(context, namespace).matches(rotated))
        val redactionValues = first.redactionValues()
        assertTrue(redactionValues.contains(original))
        assertTrue(redactionValues.contains(rotated))
        assertFalse(context.getSharedPreferences(namespace, 0).all.values.joinToString(" ").contains(rotated))
    }

    @Test
    fun productionCompositionExportExcludesCurrentAndRotatedCredentialCanaries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val application = context.applicationContext as GatewayApplication
        val diagnostics = application.diagnostics
        diagnostics.setEnabled(false)
        diagnostics.clear()
        val original = application.credentials.currentToken()
        var rotated: String? = null
        try {
            diagnostics.setEnabled(true)
            diagnostics.record(DiagnosticObservation(
                level = DiagnosticLevel.INFO,
                category = DiagnosticCategory.OPERATION,
                event = "production composition before rotation $original",
                operationId = "production-composition-export",
                details = buildJsonObject {
                    put("message", "original=$original")
                },
            ))
            rotated = application.credentials.rotate()
            diagnostics.record(DiagnosticObservation(
                level = DiagnosticLevel.INFO,
                category = DiagnosticCategory.OPERATION,
                event = "production composition after rotation $rotated",
                operationId = "production-composition-export",
                details = buildJsonObject {
                    put("message", "rotated=$rotated")
                },
            ))

            val entries = linkedMapOf<String, String>()
            ZipInputStream(ByteArrayInputStream(diagnostics.exportZip())).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                }
            }
            assertEquals(setOf("manifest.json", "summary.txt", "events.jsonl"), entries.keys)
            assertEquals(2, diagnostics.status().eventCount)
            entries.forEach { (name, text) ->
                assertFalse("original credential appeared in $name", text.contains(original))
                assertFalse("rotated credential appeared in $name", text.contains(rotated!!))
            }
        } finally {
            diagnostics.setEnabled(false)
            diagnostics.clear()
        }
    }
}
